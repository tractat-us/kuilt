package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.DerivedIdScope
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.Weft
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.openOn
import us.tractat.kuilt.core.fabric.peerMesh
import kotlin.random.Random

/**
 * A hub-spoke mesh client whose every dial says who it is: the peer id each link announces, and,
 * for a dial as a persona, the persona's statements, come from [weft] fresh on every [weave].
 *
 * [KtorMeshClientLoom] fixes its peer id when it is built, and a rendezvous can only choose another
 * id, never carry a proof or a persona's statements. This loom takes all three from the dial, so one
 * loom dials a hub as several of the device's personas, one link per persona, each under its own
 * key's [KeyedPeerId], and switching persona builds no new loom. A [DeviceProofDialer] makes the
 * dials:
 *
 * ```kotlin
 * val loom = KtorHubLinkLoom(httpClient, dispatcher, weft = { dialer.hubDialContext(url, actAs(), label) })
 * ```
 *
 * Each [weave] opens one WebSocket to the [WebSocketAdvertisement] URL, decorated by the dial's
 * [HubDialContext.dialContext], with `?peer=` set to its [HubDialContext.peerId]. A dial as a persona then
 * sends the persona's statements as the link's first frame, before the Hello, always; a dial
 * as the device sends its hello first, as [KtorMeshClientLoom] does. The two looms speak the same
 * wire to the same hub: a `MuxServerLoom`, or a hosted overlay over a `KtorConnectionSource`.
 *
 * A rendezvous that chooses an id ([Rendezvous.selfId]) is presented in place of the dial's
 * [HubDialContext.peerId], in the `?peer=` query and the Hello alike; the dial keeps its proof
 * and its first frame. The loom takes the id as given, so on a keyed hub (one admitting by [keyed]),
 * which refuses a link announcing an id under any key but the one its proof names, the chosen id
 * must be a [KeyedPeerId] under that key. A chosen id keyed under any other key than the dial's own
 * is refused before anything is sent: on one link it would show the hub the dial's proof beside
 * another key's id, tying the two together even on a hub that admits any id.
 *
 * **A keyed hub, declared by the app.** A loom cannot see a hub's admission before it dials, so the
 * app says whether its hub keys ids: [keyedHub]. When it does, the loom says its ids are keyed
 * ([capability]), and a room acting as a persona presents its derived id as a label under the
 * persona's key, which a keyed hub admits; [weft] must then dial as the persona the room acts as.
 * That has a cost, and it is why the default is off: on a mesh hub every spoke sees every other
 * spoke's id, so a spoke in neither of a persona's two rooms there sees `<key>/kp-A` and
 * `<key>/kp-B` and knows they are one persona. Off, a room presents its plain `kp-` id, which no one
 * can tie to its other rooms, and a keyed hub refuses it; a caller can still pass a [KeyedPeerId]
 * of its own to the join.
 *
 * **One id per persona per hub, declared by the app.** A room acting as a stored persona derives its
 * id per room, so over a `MuxClientLoom` each such room rides a socket of its own. An app that names
 * its hub here ([derivedIds] a [DerivedIdScope.PerHub] of the hub's URL) has every such room on that
 * hub present one id, the persona's for this hub, so one link carries them all. The hub already
 * links every room a link carries, and the roster already names the persona, so the shared id tells
 * no one more. An ephemeral persona stays per room. The loom then dials only that hub, refusing any
 * other URL before anything is sent.
 *
 * **A dial goes only where its proof is made out to.** The weft's proof names the origin and path it
 * was signed for, and [weave] refuses, before the upgrade, an advertisement whose URL is any other:
 * otherwise a hostile advertisement would be handed a fresh proof for the real hub, on that hub's own
 * unspent nonce, with the pass and the persona's statements beside it.
 *
 * **A hub's refusal is typed.** A hub proving personas closes a persona link it will not emit with
 * one of its [HubCloseCode]s, before its own Hello, and [weave] throws that as a
 * [HubLinkRefusedException] instead of a handshake that ran out of frames. It reads a hub's code only
 * on a dial as a persona, the only kind a hub sends one to. A link the hub drops for any other reason
 * fails as the handshake does. That includes a hub that cannot read a persona's graph frame: it reads
 * the graph as a malformed Hello and drops the link, but sends nothing a dialer could tell from
 * a link admitted and then dropped, and [weave] may return a seam that is torn at once. The persona's
 * key never reaches such a hub's roster. A hub on the request-only accept attests nothing for a
 * persona's proof; a hub from before personas attests the bare key at the upgrade, and only the graph
 * frame going first, ahead of the Hello, keeps the link off its roster.
 *
 * **A dial after a lost link is let in,** though the hub may not have noticed the loss yet. The new link says that this end has no
 * other, and a hub that has one mesh for all who dial it takes it in place of the dead one. A [us.tractat.kuilt.core.MuxServerLoom] writes
 * to the link it last heard you on, so there the new one takes over with its first frame. Nothing is remembered from one dial to the next.
 *
 * **Cancelling a dial** is as for [KtorMeshClientLoom]: the upgrade is [ownedWebSocketSession]'s, and
 * a dial cancelled after the upgrade closes its link before the cancellation reaches the caller.
 *
 * **HttpClient lifecycle:** the [httpClient] is not closed by this loom.
 *
 * @param httpClient the client every dial goes through, with Ktor's `WebSockets` installed.
 * @param dispatcher scheduler for each link's mesh read loop, passed to [peerMesh]; scheduling only. The greeting's time limit is on its clock.
 * @param weft supplies each dial: who the link is, and what its upgrade carries. Called once per
 *   [weave], so a reconnect proves its key afresh and may dial as someone else.
 * @param random source of each link's mesh nonce; a test passes a seeded one.
 * @param policy how much may wait for the app on each spoke seam, in frames and in bytes.
 * @param keyedHub whether the hub this loom dials admits only ids keyed under the key a link proves,
 *   as one admitting by [keyed] does. Off by default; see "A keyed hub, declared by the app" above.
 * @param derivedIds how far a persona's derived id reaches over this loom: [DerivedIdScope.PerRoom],
 *   the default, or [DerivedIdScope.PerHub] naming this loom's hub by its URL. See "One id per
 *   persona per hub" above.
 * @param limits how long this end waits for the hub, and how much it holds for it.
 * @throws IllegalArgumentException when [derivedIds] names a hub by no URL a proof could be made out to.
 * @see KtorMeshClientLoom the same spoke under one fixed peer id.
 * @sample us.tractat.kuilt.websocket.samplePersonaHubDial
 */
public class KtorHubLinkLoom(
    private val httpClient: HttpClient,
    private val dispatcher: CoroutineDispatcher,
    private val weft: Weft<HubDialContext>,
    private val random: Random = Random.Default,
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    private val keyedHub: Boolean = false,
    derivedIds: DerivedIdScope = DerivedIdScope.PerRoom,
    private val limits: MeshLimits = MeshLimits(),
) : Loom {
    private val derivedIdScope: DerivedIdScope = hubIdScope(derivedIds)

    /**
     * A relay and data link, available by construction, whose ids are keyed
     * ([TransportCapability.keyedPeerIds]) exactly when the app declared [keyedHub]. Then a room
     * acting as a persona over this loom, directly or through a `MuxClientLoom`, presents its derived
     * id as the label of a [KeyedPeerId] under the persona's key, the key a dial as that persona
     * proves.
     */
    override fun capability(): TransportCapability =
        webSocketCapability(
            roles = setOf(TransportRole.ServerRelay, TransportRole.Data),
            watchesPath = Claim.No("this loom takes no connectivity observer"),
            features = LinkFeatures.of { FeatureSupport.Shared },
            confirmsFlush = Claim.Yes,
        ).copy(keyedPeerIds = keyedHub, derivedIdScope = derivedIdScope)

    /**
     * Dials one hub link: [Rendezvous.Existing] with a [WebSocketAdvertisement] only.
     *
     * @throws HubLinkRefusedException when the hub closed a persona's link with one of its [HubCloseCode]s.
     * @throws UnsupportedOperationException for [Rendezvous.New].
     * @throws IllegalArgumentException if the tag is not a [WebSocketAdvertisement], the dial's proof
     *   names another origin or path than its URL, or the rendezvous chooses an id keyed under another
     *   key than the dial's own [HubDialContext.peerId] is keyed under, or the dial's id is not keyed
     *   at all, or the loom is declared per hub ([DerivedIdScope.PerHub]) and the URL is another hub.
     *   Nothing is sent then.
     * @throws us.tractat.kuilt.core.fabric.HelloAbsentException when the hub closed the link before its Hello and gave
     *   no such code, or said nothing.
     * @throws us.tractat.kuilt.core.fabric.LinkNotOpenedException when the hub said its Hello and did not let this end in.
     * @throws kotlinx.io.IOException when the link's transport cancelled the dial while the caller was
     *   still active, with that cancellation as its cause.
     */
    override suspend fun weave(rendezvous: Rendezvous): Seam =
        when (rendezvous) {
            is Rendezvous.New ->
                throw UnsupportedOperationException(
                    "KtorHubLinkLoom does not open sessions. Use join(WebSocketAdvertisement) to dial a hub.",
                )
            is Rendezvous.Existing -> {
                val advertisement = rendezvous.tag
                require(advertisement is WebSocketAdvertisement) {
                    "KtorHubLinkLoom only joins WebSocketAdvertisement, got ${advertisement::class}"
                }
                requireScopedHub(derivedIdScope, advertisement.url)
                val dial = weft()
                val chosen = rendezvous.selfId
                if (chosen != null) requireOwnKey(chosen, dial)
                val announced = chosen?.let(dial::announcing) ?: dial
                httpClient.dialHubLink(advertisement.url, announced, announced.peerId, dispatcher, random, policy, limits)
            }
        }
}

/**
 * Refuses [chosen] when it is keyed under any key but the one [dial]'s own id is keyed under, the key
 * its proof names. A chosen id that is not keyed is left alone. Announced on the dial's link, a keyed
 * id under another key would sit beside the dial's proof, and a hub that admits any id would admit it,
 * learning that the two keys are one device.
 */
private suspend fun requireOwnKey(chosen: PeerId, dial: HubDialContext) {
    val claimed = KeyedPeerId.parseOrNull(chosen) ?: return
    val own = KeyedPeerId.parseOrNull(dial.peerId)?.key
    require(claimed.key == own) {
        "a hub dial chose ${chosen.value}, keyed under ${claimed.key.value}, but the dial is " +
            (own?.let { "keyed under ${it.value}" } ?: "keyed under no key") +
            "; a link presents an id keyed only under the key its own proof names"
    }
}

/**
 * One hub link for [dial] to [url]: the upgrade, the dial's first frame if it has one, and the mesh
 * preamble. A hub's [HubCloseCode] on the way becomes a [HubLinkRefusedException]. The link is closed
 * before any failure, cancellation included, leaves here.
 */
internal suspend fun HttpClient.dialHubLink(
    url: String,
    dial: HubDialContext,
    selfId: PeerId,
    dispatcher: CoroutineDispatcher,
    random: Random,
    policy: DeliveryPolicy,
    limits: MeshLimits,
): Seam {
    val session = ownedWebSocketSession(dial.dialContext.dialUrl(url, dial.peerId)) {
        dial.dialContext.headers.forEach { (key, value) -> header(key, value) }
    }
    return session.meshWithHub(dial.firstFrame, selfId, dispatcher, random, policy, limits)
}

/**
 * [dialHubLink] from the upgrade on: [firstFrame] if there is one, and the mesh. Ends this session if it fails.
 *
 * The time limits run on [dispatcher], since a caller's clock can be a test's virtual one, which would jump past them.
 */
@OptIn(CoreInternalApi::class)
internal suspend fun DefaultWebSocketSession.meshWithHub(
    firstFrame: ByteArray?,
    selfId: PeerId,
    dispatcher: CoroutineDispatcher,
    random: Random,
    policy: DeliveryPolicy,
    limits: MeshLimits,
): Seam {
    val connection = SaysWhyItEnded(this, WebSocketConnection(this))
    try {
        if (firstFrame != null) connection.send(firstFrame)
        return connection.openOn(dispatcher) {
            peerMesh(selfId, connections = listOf(connection), dispatcher = dispatcher, random = random, policy = policy, limits = limits)
        }
    } catch (failure: Throwable) {
        // Shielded so the link closes when `failure` is this caller's own cancellation. The mesh cuts
        // the link on its own failures already, and a close after that is a no-op.
        withContext(NonCancellable) {
            try {
                connection.close()
            } catch (_: Throwable) {
                // Best-effort: a link refusing to close must not replace the failure being reported.
            }
        }
        currentCoroutineContext().ensureActive()
        throw dialFailure(failure, withContext(dispatcher) { closeReason.settledCode() }, sentGraph = firstFrame != null)
    }
}

/**
 * [link], whose [incoming] does not end before [session] knows why, if it ends before anything came.
 *
 * A greeting cuts the link as soon as it hears the end. Ktor ends `incoming` first and settles the hub's code a
 * moment later, after its writer has got to it, and a session that is cancelled in between says 1000 in the code's
 * place. The hub's refusal would be lost, and the app would dial again where it should back off.
 */
private class SaysWhyItEnded(private val session: DefaultWebSocketSession, private val link: Connection) : Connection by link {
    override val incoming: Flow<ByteArray> = flow {
        var heard = false
        link.incoming.collect { heard = true; emit(it) }
        if (!heard) session.closeReason.settledCode()
    }
}

/**
 * The code a link's [closeReason][io.ktor.websocket.DefaultWebSocketSession.closeReason] settled on,
 * or `null` when it settled on none within [CLOSE_BOUND]. A hub's close frame settles the reason
 * before the dial's own close could, since Ktor queues its answer first. A cut could come before it,
 * which is what [SaysWhyItEnded] is for. The wait is bounded: a link that failed some other way may
 * never read a close.
 */
internal suspend fun Deferred<CloseReason?>.settledCode(): Short? {
    // `join`, not `await`: OkHttp fails the reason with the socket's own exception when the socket
    // fails, and `await` would throw that in place of the dial's failure. Only this caller's own
    // cancellation leaves the wait, which is right.
    withTimeoutOrNull(CLOSE_BOUND) { join() }
    return takeIf { it.isCompleted && !it.isCancelled }?.await()?.code
}

/**
 * What a hub dial that failed with [failure] throws: the hub's refusal when the link closed with
 * [code] naming one ([hubRefusalOf]), and [failure] otherwise.
 *
 * A [CancellationException] here is a callee's, minted while the caller is still active (the caller
 * has already checked; OkHttp, for one, closes a session's outgoing channel with one). Rethrown as it
 * is, it would cancel the caller instead of failing it, so it leaves as an [IOException] with it as
 * the cause.
 */
internal fun dialFailure(failure: Throwable, code: Short?, sentGraph: Boolean): Throwable =
    hubRefusalOf(code, sentGraph)?.let(::HubLinkRefusedException)
        ?: (failure as? CancellationException)?.let { IOException("the hub link failed: its transport cancelled the dial", it) }
        ?: failure

/**
 * The refusal a link's close code [code] names, or `null` when it names none. Only a dial that sent a
 * persona's graph frame reads one: a hub closes with its own [HubCloseCode]s only a link whose proof
 * claimed a persona, so on a dial as the device a 4403 is someone else's code. On a persona dial it is
 * one of the hub's codes, or 1009, which only the graph frame comes near.
 */
internal fun hubRefusalOf(code: Short?, sentGraph: Boolean): HubCloseCode? =
    when {
        !sentGraph || code == null -> null
        code == CloseReason.Codes.TOO_BIG.code -> HubCloseCode.GraphTooLarge
        else -> HubCloseCode.fromCode(code)
    }
