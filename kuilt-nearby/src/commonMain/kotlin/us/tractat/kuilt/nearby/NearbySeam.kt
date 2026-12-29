package us.tractat.kuilt.nearby

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.EmptyRoster
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FrameOverflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PumpFailure
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.AddedLink
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.FabricStanding
import us.tractat.kuilt.core.fabric.HelloAbsentException
import us.tractat.kuilt.core.fabric.HelloFormatException
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.MeshEvent
import us.tractat.kuilt.core.fabric.fabricMesh
import us.tractat.kuilt.core.pumpIn
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private val log = KotlinLogging.logger("us.tractat.kuilt.nearby.NearbySeam")

/**
 * One session over a [NearbyApi]: kuilt's shared mesh ([fabricMesh]), and what only this fabric knows.
 *
 * **The mesh does** who is there, order, large frames, slow peers, and when the session is over. `docs/architecture/link-layer.md` has its
 * rules. It never has more than one link here: a host takes one joiner, and a joiner dials one host. So the seam is `Weaving` until somebody
 * comes, and over when they leave ([EmptyRoster.WaitsThenEnds]).
 *
 * **This class does the rest:**
 *
 *  - It hands what the radio says of the endpoint to its connection ([NearbyConnection]).
 *  - It says how the device's radios are ([NearbyApi.radioState]).
 *  - It hangs up, and waits for the host's advertising to end, before [close] returns.
 *
 * @param scope where this seam's coroutines run, and the host's acceptance. The seam owns it, and cancels it as it ends.
 * @param advertiserRetired completes once this seam's advertising has stopped. Only a host has any.
 */
internal class NearbySeam private constructor(
    private val mesh: Mesh,
    private val standing: MutableStateFlow<FabricStanding>,
    override val selfId: PeerId,
    private val api: NearbyApi,
    private val scope: CoroutineScope,
    private val advertiserRetired: Job,
) : Seam by mesh {

    private constructor(
        standing: MutableStateFlow<FabricStanding>,
        selfId: PeerId,
        api: NearbyApi,
        scope: CoroutineScope,
        random: Random,
        policy: DeliveryPolicy,
        advertiserRetired: Job,
    ) : this(
        mesh = fabricMesh(
            selfId = selfId,
            fabric = standing,
            whenEmpty = EmptyRoster.WaitsThenEnds(CloseReason.RemoteRequested),
            // Without the job, or the mesh would end with [scope], before it could close its link.
            dispatcher = scope.coroutineContext.minusKey(Job),
            random = random,
            policy = policy,
            admission = NoBlankId,
            largestFrame = LARGEST_FRAME_BYTES,
            onEvent = { logEvent(selfId, it) },
        ),
        standing = standing,
        selfId = selfId,
        api = api,
        scope = scope,
        advertiserRetired = advertiserRetired,
    )

    constructor(
        selfId: PeerId,
        api: NearbyApi,
        scope: CoroutineScope,
        random: Random = Random.Default,
        policy: DeliveryPolicy = DeliveryPolicy.Reliable,
        advertiserRetired: Job = NO_ADVERTISER,
    ) : this(MutableStateFlow(api.radioState.value.standing()), selfId, api, scope, random, policy, advertiserRetired)

    /** The link of this session, from before its endpoint is accepted. A failed attempt's stays until the next one takes its place. */
    private val link = atomic<NearbyConnection?>(null)

    private val isClosing = atomic(false)

    /**
     * A connection to [endpointId] is about to be accepted or requested. Call this first: what the endpoint sends is kept from here on, and
     * its first frames can come before this end's own handshake is through (#3072).
     */
    fun connecting(endpointId: String): NearbyConnection = NearbyConnection(endpointId, api).also { link.value = it }

    /**
     * Greet the far end of [connection], once the radio has connected it. It returns with the far end in [peers].
     *
     * @throws ConnectionFailedException if there is no link. [connection] is closed then.
     */
    suspend fun open(connection: NearbyConnection) {
        val answer = try {
            mesh.addLink(connection)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            // It did say something, and this build cannot read it. The two will never meet, and a host is told by nothing else.
            if (failure is HelloFormatException && failure !is HelloAbsentException) {
                log.warn { "nearby.seam.link-not-opened endpoint=${connection.endpointId} self=${selfId.value}: $failure" }
            }
            // It says more than that the link broke. A coroutine may have wrapped the mesh's exception in a copy of it.
            val why = generateSequence<Throwable>(failure) { it.cause }.firstOrNull { it is NearbyConnectionLostException } ?: failure
            throw ConnectionFailedException(connection.endpointId, why.toString(), failure)
        }
        if (answer !is AddedLink.Live) throw ConnectionFailedException(connection.endpointId, "it did not become a peer: $answer")
        log.info { "nearby.seam.link endpoint=${connection.endpointId} self=${selfId.value}: $answer" }
    }

    /** The link to [endpointId], if this session has or had one. Every session on a radio hears of every endpoint. */
    private fun linkTo(endpointId: String): NearbyConnection? = link.value?.takeIf { it.endpointId == endpointId }

    private fun received(event: PayloadReceived) {
        val why = linkTo(event.endpointId)?.received(event.bytes) ?: return
        // The mesh hears it from the connection, and cuts it.
        log.warn { "nearby.seam.link-cut endpoint=${event.endpointId} self=${selfId.value}: $why" }
    }

    /** If the far end has hung up, whatever was on its way is lost by that, and its own last payloads still count. That is known a little later. */
    private fun payloadLost(event: PayloadLost) {
        val link = linkTo(event.endpointId) ?: return
        scope.launch {
            delay(LAST_PAYLOADS)
            link.payloadLost(event.reason)?.let { log.warn { "nearby.seam.link-cut endpoint=${event.endpointId} self=${selfId.value}: $it" } }
        }
    }

    /** The radio says so on another stream than the payloads, so the last of them are waited for a little. */
    private fun disconnected(event: EndpointDisconnected) {
        val gone = linkTo(event.endpointId) ?: return
        gone.gone()
        scope.launch {
            delay(LAST_PAYLOADS)
            gone.ended()
        }
    }

    override suspend fun broadcast(payload: ByteArray) {
        val isAlone = peers.value.size == 1
        mesh.broadcast(payload)
        if (isAlone) log.warn { "nearby.send dropped — no connected peers selfId=${selfId.value} bytes=${payload.size}" }
    }

    /**
     * Hangs up, and waits for a host's advertising to stop, before it returns, even if its caller is cancelled. A link left up would outlive
     * the session. And without the wait, `close(); host()` on one radio could have this session's stop land after the next one's start, which
     * would silence a host that believes it is up.
     */
    override suspend fun close(reason: CloseReason) {
        if (!isClosing.compareAndSet(expect = false, update = true)) return
        withContext(NonCancellable) {
            // Undispatched, so that the seam is `Torn` before anything that depends on it ends.
            val hangingUp = launch(start = CoroutineStart.UNDISPATCHED) { mesh.close(reason) }
            scope.cancel()
            hangingUp.join()
            advertiserRetired.join()
        }
    }

    /**
     * Read one of the radio's streams for the seam's life, and close the seam if it fails (#3072). Without its payloads a seam is deaf, and
     * without the others it never learns that one was lost, or that its peer has gone. So neither may go on looking `Woven`.
     */
    private fun <T> Flow<T>.pumpOrClose(stream: String, body: (T) -> Unit): Job =
        pumpIn(
            scope = scope,
            onFailure = { half, failure ->
                log.error(failure) { "nearby.seam.stream-failed stream=$stream half=$half self=${selfId.value} — closing the seam" }
                val reason = if (half == PumpFailure.UPSTREAM) NearbyEventStreamLostException(stream, failure) else failure
                // [close] cancels [scope], which this runs on, and has work to do after that. It is shielded, once it has begun.
                scope.launch(start = CoroutineStart.UNDISPATCHED) { close(CloseReason.Error(reason)) }
                PumpVerdict.STOP
            },
            name = "nearby-seam-$stream[${selfId.value}]",
            start = CoroutineStart.UNDISPATCHED,
            body = { body(it) },
        )

    // This block stays last. A coroutine that is started above a property could run before that property is there (#2462).
    //
    // All that listens to the radio is undispatched, so it is listening before this constructor returns: nothing there is told twice.
    init {
        api.payloadReceived.pumpOrClose("payload", ::received)
        api.payloadLost.pumpOrClose("lost", ::payloadLost)
        api.endpointDisconnected.pumpOrClose("disconnected", ::disconnected)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { api.radioState.collect { standing.value = it.standing() } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // The mesh ends by itself when its peer leaves. Then nothing here is needed any more.
            state.first { it is SeamState.Torn }
            scope.cancel()
        }
    }

    internal companion object {
        /** How long the last payloads of an endpoint may still come, and word that it has gone. They are on their way through this process, and not the air. */
        val LAST_PAYLOADS: Duration = 100.milliseconds

        /** What a seam with no advertising of its own waits for in [close]: nothing. */
        private val NO_ADVERTISER: Job = Job().apply { complete() }
    }
}

/** The mesh refuses an empty id by itself, and one that is this peer's own. */
private val NoBlankId = LinkAdmission { _, remoteId -> remoteId.value.isNotBlank() }

/**
 * What the fabric says of itself for this reading of the radios: that it carries data, and over which of them that are switched on.
 *
 * `null` is no reading: nobody watches the radios, or not yet, or no longer. Then this end does not know whether they are on and says so. It
 * never says what [NearbyApi.availability] does, which answers whether there is a Nearby runtime at all (#1712).
 */
private fun NearbyRadioState?.standing(): FabricStanding =
    if (this == null) {
        FabricStanding(NearbyLoom.NEARBY_BASE_ROLES, FabricAvailability.Unknown(NO_RADIO_OBSERVER), Claim.No(NO_RADIO_OBSERVER))
    } else {
        FabricStanding(NearbyLoom.NEARBY_BASE_ROLES + radioRoles(), toAvailability(), Claim.Yes)
    }

private const val NO_RADIO_OBSERVER = "no radio observer has reported on this binding"

/** An event names its peer as a log line may. */
private fun logEvent(selfId: PeerId, event: MeshEvent) {
    when (event) {
        is MeshEvent.Stalled -> log.warn { "nearby.seam.stalled self=${selfId.value}: $event" }
        is MeshEvent.FramesLost -> log.warn { "nearby.seam.frames-lost self=${selfId.value}: $event" }
        is MeshEvent.LinkLost ->
            if (event.why is FrameOverflow) {
                // The app chose a buffer that fails, and this is all that it hears of the frame.
                log.warn { "nearby.seam.link-lost self=${selfId.value}: $event" }
            } else {
                log.info { "nearby.seam.link-lost self=${selfId.value}: $event" }
            }
        else -> log.info { "nearby.seam.event self=${selfId.value}: $event" }
    }
}
