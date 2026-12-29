package us.tractat.kuilt.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.EmptyRoster
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.FabricStanding
import us.tractat.kuilt.core.fabric.LinkTime
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.fabricMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP

/** `runTest` in which kuilt's links read the virtual time too. On the machine's clock no link would ever be seen to stall ([LinkTime]). */
@OptIn(CoreInternalApi::class)
internal fun nearbyTest(body: suspend TestScope.() -> Unit): TestResult {
    val scheduler = TestCoroutineScheduler()
    return runTest(StandardTestDispatcher(scheduler) + LinkTime(scheduler.timeSource), timeout = TEST_WEDGE_BACKSTOP) { body() }
}

/** A scope for one seam. It ends with the test, and has a [Job] of its own, so that a seam that closes does not end the others. */
internal fun TestScope.seamScope(): CoroutineScope =
    CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))

/** [frame] as payload [number] of a connection. */
internal fun numbered(number: Int, frame: ByteArray): ByteArray =
    byteArrayOf((number ushr 24).toByte(), (number ushr 16).toByte(), (number ushr 8).toByte(), number.toByte()) + frame

/** A radio on which nothing happens. */
internal open class SilentNearbyApi : NearbyApi {
    override fun availability(): FabricAvailability = FabricAvailability.Available
    override suspend fun startAdvertising(displayName: String, serviceId: String) {}
    override suspend fun stopAdvertising() {}
    override suspend fun startDiscovery(serviceId: String) {}
    override suspend fun stopDiscovery() {}
    override suspend fun requestConnection(displayName: String, endpointId: String) {}
    override suspend fun acceptConnection(endpointId: String) {}
    override suspend fun disconnect(endpointId: String) {}
    override suspend fun sendBytesPayload(endpointId: String, bytes: ByteArray) {}

    override val endpointFound: Flow<EndpointFound> = emptyFlow()
    override val connectionInitiated: Flow<ConnectionInitiated> = emptyFlow()
    override val connectionResult: Flow<ConnectionResult> = emptyFlow()
    override val payloadReceived: Flow<PayloadReceived> = emptyFlow()
    override val payloadLost: Flow<PayloadLost> = emptyFlow()
    override val endpointDisconnected: Flow<EndpointDisconnected> = emptyFlow()
}

/**
 * The phone at the far end, which runs kuilt's mesh as a real one does. The phone under test knows it as [endpoint].
 *
 * @param toUs puts a payload of its on the radio of the phone under test.
 * @param hangUp what its hanging up does there.
 */
internal class FarPhone(
    val endpoint: String,
    val id: PeerId,
    private val scope: CoroutineScope,
    private val toUs: suspend (ByteArray) -> Unit,
    private val hangUp: suspend () -> Unit = {},
) {
    private val link = NearbyConnection(
        endpoint,
        object : SilentNearbyApi() {
            override suspend fun sendBytesPayload(endpointId: String, bytes: ByteArray) {
                said += bytes
                if (!isHeld) toUs(bytes)
            }

            override suspend fun disconnect(endpointId: String) = hangUp()
        },
    )

    val mesh: Mesh = fabricMesh(
        selfId = id,
        fabric = MutableStateFlow(FabricStanding(setOf(TransportRole.Data), FabricAvailability.Available, Claim.Yes)),
        whenEmpty = EmptyRoster.WaitsThenEnds(CloseReason.RemoteRequested),
        dispatcher = scope.coroutineContext.minusKey(Job),
    )

    /** Every payload that it has said, those that were held back too. */
    val said: MutableList<ByteArray> = mutableListOf()

    /** While this is true, it takes nothing off its link, as when its app is frozen. */
    var isDeaf: Boolean = false

    /** While this is true, what it says goes no further than [said], and the test says it for it. */
    var isHeld: Boolean = false

    /** Greet the phone under test. Whether that works is for the test to see on that phone. */
    fun greet() {
        scope.launch {
            try {
                mesh.addLink(link)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
    }

    /** The phone under test has sent it [payload]. */
    fun hears(payload: ByteArray) {
        if (!isDeaf) link.received(payload)
    }

    /** The phone under test has hung up. */
    fun isHungUpOn() {
        link.gone()
        link.ended()
    }

    /** Send [texts] to the phone under test, in order, as fast as it takes them. */
    fun say(vararg texts: String) {
        scope.launch { texts.forEach { mesh.broadcast(it.encodeToByteArray()) } }
    }
}

/** A radio on which one seam is, with the phones that it can reach. It holds what a payload waits in as the one for Play services does. */
internal class LinkedNearbyApi : SilentNearbyApi() {
    val payloads = RadioEvents<PayloadReceived>("payload") { it.bytes.size }
    val disconnects = RadioEvents<EndpointDisconnected>("disconnected")
    val losses = RadioEvents<PayloadLost>("lost")
    override val payloadReceived: Flow<PayloadReceived> = payloads.events
    override val payloadLost: Flow<PayloadLost> = losses.events
    override val endpointDisconnected: Flow<EndpointDisconnected> = disconnects.events

    val phones = mutableMapOf<String, FarPhone>()

    /** Every payload that this phone has sent. */
    val sent = mutableListOf<ByteArray>()
    val disconnected = mutableListOf<String>()

    /** Which payload the radio takes and then loses, counted from the next one. It says so at once, as it may. */
    var losesNth: Int? = null

    /** Whether it says so. Nearby promises no such word. */
    var ownsUpToLosses: Boolean = true

    /** When set, hanging up takes until the test opens it. */
    var hangUpGate: CompletableDeferred<Unit>? = null

    override suspend fun sendBytesPayload(endpointId: String, bytes: ByteArray) {
        sent += bytes
        val isLost = losesNth == 0
        losesNth = losesNth?.minus(1)
        if (!isLost) phones[endpointId]?.hears(bytes) else if (ownsUpToLosses) losses.tell(PayloadLost(endpointId, "failure"))
    }

    override suspend fun disconnect(endpointId: String) {
        hangUpGate?.await()
        disconnected += endpointId
        phones[endpointId]?.isHungUpOn()
    }
}

/** One [NearbySeam] on a [LinkedNearbyApi], without a loom. */
internal class SeamRig(
    private val test: TestScope,
    selfId: PeerId,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    advertiserRetired: Job = Job().apply { complete() },
) {
    val api = LinkedNearbyApi()
    val scope: CoroutineScope = test.seamScope()
    val seam = NearbySeam(selfId, api, scope, policy = policy, advertiserRetired = advertiserRetired)
    lateinit var phone: FarPhone
        private set

    /** The phones that have hung up on this one. */
    val hungUpOnUs = mutableListOf<String>()

    /** Have the phone [id] at [endpoint] greet this seam. It throws what the seam does if there is no link. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun meet(endpoint: String, id: PeerId) {
        phone = FarPhone(
            endpoint,
            id,
            test.backgroundScope,
            toUs = { api.payloads.tell(PayloadReceived(endpoint, it)) },
            hangUp = {
                hungUpOnUs += endpoint
                api.disconnects.tell(EndpointDisconnected(endpoint))
            },
        )
        api.phones[endpoint] = phone
        val link = seam.connecting(endpoint)
        phone.greet()
        seam.open(link)
        test.testScheduler.runCurrent()
    }
}
