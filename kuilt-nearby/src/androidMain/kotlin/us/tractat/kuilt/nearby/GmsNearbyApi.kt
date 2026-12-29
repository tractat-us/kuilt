package us.tractat.kuilt.nearby

import android.annotation.SuppressLint
import android.content.Context
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.tasks.await
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import kotlin.time.Duration
import com.google.android.gms.common.ConnectionResult as GmsConnectionResult

/**
 * Real Google Nearby Connections binding for [NearbyApi] (Android-only).
 *
 * This is the thin layer the Phase 3 spike validates the contract against: it adapts
 * the callback-based `ConnectionsClient` API onto the suspend/`Flow` [NearbyApi]
 * surface that the pure-`commonMain` adapter ([NearbyLoom]) consumes. Strategy is
 * `P2P_STAR`. The connect state machine and the `Seam` logic live in
 * `commonMain` — this class adds no protocol logic, only the SDK adaptation.
 *
 * Runtime permissions (Bluetooth / Wi-Fi / location / `NEARBY_WIFI_DEVICES`) are the
 * **consuming app's** responsibility — they're out of scope for this conformance spike.
 * Hence the class-level `@SuppressLint("MissingPermission")`.
 *
 * It also carries the fabric's **live** capability signal ([radioState], #1543): an
 * [AndroidRadioObserver] watching the Bluetooth and Wi-Fi state broadcasts, started at construction
 * and folded by [NearbySeam] into [us.tractat.kuilt.core.Seam.capability]. That observer — not
 * [availability], which answers the *static* platform-support question — is what takes a woven
 * Nearby seam off the [FabricAvailability.Unknown] floor.
 *
 * [scope] owns observation and must outlive every seam using this API. Cancelling it releases
 * the receiver, even during construction. [close] releases observation early; neither operation
 * closes seams. Close those seams before cancelling the owner scope or explicitly closing this API.
 *
 * **The scope's [Job] cannot complete normally while observation is open** — observation is a child
 * of it, and nothing ends that child but [close] or cancellation. Cancel the scope; never wait for
 * it. `coroutineScope { GmsNearbyApi(ctx, this) }` and `runBlocking { … }` never return, and
 * `runTest { GmsNearbyApi(ctx, this) }` hangs until its timeout. In tests pass `backgroundScope`.
 *
 * @param context Android context; only its application context is retained.
 * @param scope Owner of the radio observer; must contain a [Job].
 */
@SuppressLint("MissingPermission")
public class GmsNearbyApi(context: Context, scope: CoroutineScope) : NearbyApi {

    private val appContext: Context = context.applicationContext
    private val client: ConnectionsClient = Nearby.getConnectionsClient(appContext)
    private val strategy: Strategy = Strategy.P2P_STAR

    private val _endpointFound = RadioEvents<EndpointFound>("found")
    private val _connectionInitiated = RadioEvents<ConnectionInitiated>("initiated")
    private val _connectionResult = RadioEvents<ConnectionResult>("result")
    private val _payloadReceived = RadioEvents<PayloadReceived>("payload") { it.bytes.size }
    private val _payloadLost = RadioEvents<PayloadLost>("lost")
    private val _endpointDisconnected = RadioEvents<EndpointDisconnected>("disconnected")

    override val endpointFound: Flow<EndpointFound> = _endpointFound.events
    override val connectionInitiated: Flow<ConnectionInitiated> = _connectionInitiated.events
    override val connectionResult: Flow<ConnectionResult> = _connectionResult.events
    override val payloadReceived: Flow<PayloadReceived> = _payloadReceived.events
    override val payloadLost: Flow<PayloadLost> = _payloadLost.events
    override val endpointDisconnected: Flow<EndpointDisconnected> = _endpointDisconnected.events

    // The #1543 live-capability observer. Started eagerly so a seam woven immediately after
    // construction already has a verdict to fold rather than the unobserved floor; see
    // [AndroidRadioObserver] for why this watches the radio-power broadcasts rather than a
    // ConnectivityManager.NetworkCallback, and why the Play-services half is polled.
    private val radioObserver = AndroidRadioObserver(appContext)
    // A child with no coroutine body completes promptly on parent cancellation, without waiting
    // for the owner's other children or dispatching cleanup onto a possibly stopped dispatcher.
    private val observerLifetime = Job(requireNotNull(scope.coroutineContext[Job]) {
        "The radio observer scope must contain a Job"
    }).also { lifetime -> lifetime.invokeOnCompletion { radioObserver.close() } }

    init {
        try {
            radioObserver.start()
        } catch (failure: Throwable) {
            observerLifetime.complete()
            throw failure
        }
    }

    override val radioState: StateFlow<NearbyRadioState?> = radioObserver.radioState

    /**
     * Release the radio observer's broadcast receiver. Idempotent.
     *
     * The owner scope also releases it on cancellation. Close all seams using this API first.
     * This detaches the observer's child job from the owner; subsequent cancellation or close
     * cannot unregister the receiver again.
     */
    public fun close() {
        observerLifetime.complete()
    }

    private val lifecycleCallback =
        object : ConnectionLifecycleCallback() {
            override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
                _connectionInitiated.tell(ConnectionInitiated(endpointId, info.endpointName))
            }

            override fun onConnectionResult(endpointId: String, resolution: ConnectionResolution) {
                val ok = resolution.status.isSuccess
                _connectionResult.tell(
                    ConnectionResult(
                        endpointId = endpointId,
                        success = ok,
                        reason = if (ok) null else resolution.status.statusMessage,
                    ),
                )
            }

            override fun onDisconnected(endpointId: String) {
                _endpointDisconnected.tell(EndpointDisconnected(endpointId))
            }
        }

    /** Not private, for a test to play the radio's part. */
    internal val payloadCallback: PayloadCallback =
        object : PayloadCallback() {
            override fun onPayloadReceived(endpointId: String, payload: Payload) {
                if (payload.type == Payload.Type.BYTES) {
                    val bytes = payload.asBytes() ?: return
                    _payloadReceived.tell(PayloadReceived(endpointId, bytes))
                }
            }

            // A payload of bytes arrives whole, so only one that does not arrive is of interest. `sendPayload` has long said that all is well.
            override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
                val reason = when (update.status) {
                    PayloadTransferUpdate.Status.FAILURE -> "failure"
                    PayloadTransferUpdate.Status.CANCELED -> "cancel"
                    else -> return
                }
                _payloadLost.tell(PayloadLost(endpointId, "$reason of payload ${update.payloadId}"))
            }
        }

    private val discoveryCallback =
        object : EndpointDiscoveryCallback() {
            override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
                _endpointFound.tell(EndpointFound(endpointId, info.endpointName))
            }

            override fun onEndpointLost(endpointId: String) {}
        }

    override fun availability(): FabricAvailability {
        val status = GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appContext)
        return if (status == GmsConnectionResult.SUCCESS) {
            FabricAvailability.Available
        } else {
            FabricAvailability.Unavailable("Google Play Services unavailable (code $status)")
        }
    }

    override suspend fun startAdvertising(displayName: String, serviceId: String) {
        val options = AdvertisingOptions.Builder().setStrategy(strategy).build()
        client.startAdvertising(displayName, serviceId, lifecycleCallback, options).await()
    }

    override suspend fun stopAdvertising() {
        client.stopAdvertising()
    }

    override suspend fun startDiscovery(serviceId: String) {
        val options = DiscoveryOptions.Builder().setStrategy(strategy).build()
        client.startDiscovery(serviceId, discoveryCallback, options).await()
    }

    override suspend fun stopDiscovery() {
        client.stopDiscovery()
    }

    override suspend fun requestConnection(displayName: String, endpointId: String) {
        client.requestConnection(displayName, endpointId, lifecycleCallback).await()
    }

    override suspend fun acceptConnection(endpointId: String) {
        client.acceptConnection(endpointId, payloadCallback).await()
    }

    override suspend fun disconnect(endpointId: String) {
        client.disconnectFromEndpoint(endpointId)
    }

    override suspend fun sendBytesPayload(endpointId: String, bytes: ByteArray) {
        client.sendPayload(endpointId, Payload.fromBytes(bytes)).await()
    }
}

/**
 * Construct a [NearbyLoom] backed by the real Google Nearby Connections SDK.
 * Android entry point for the fabric; the consuming app supplies a [Context] and
 * (per [GmsNearbyApi]) the Nearby runtime permissions.
 *
 * Follows the uniform `Loom`-construction convention (#1430): the fabric's own required
 * parameter first, then the universal knobs this fabric can genuinely honour, then its
 * remaining fabric-specific tuning. Two of the convention's universal knobs are
 * **deliberately absent** rather than accepted and ignored:
 *
 * - **`selfId`** — one [NearbyLoom] weaves both ends of a session, so identity is minted
 *   per weave and a loom-level id would collide the two seams. See [NearbyLoom].
 * - **`weaveTimeout`** — nothing here bounds a rendezvous; [handshakeTimeout] bounds a
 *   single connection instead. See [NearbyLoom.DEFAULT_HANDSHAKE_TIMEOUT].
 *
 * The radio observer starts eagerly and is released when [scope] is cancelled. The scope must
 * outlive every seam woven by this loom: close the seams before cancelling it. Cancellation
 * releases observation only; it does not close seams or stop their connections.
 *
 * **The scope's [Job] cannot complete normally while observation is open** — see [GmsNearbyApi].
 * Cancel it; never wait for it. `coroutineScope { nearbyLoom(ctx, this) }` and
 * `runBlocking { … }` never return, and `runTest { nearbyLoom(ctx, this) }` hangs until its
 * timeout. In tests pass `backgroundScope`.
 *
 * @param context           Android [Context]; only its `applicationContext` is retained.
 * @param scope             Radio observer owner; must contain a [Job] and outlive all woven seams.
 * @param serviceId         Names the app. Must match on both devices. Nearby gets it with `.mesh` behind it, which keeps kuilt 0.7 away.
 * @param policy            Delivery policy for every woven seam's inbound buffer. With
 *                          [us.tractat.kuilt.core.Overflow.FAIL], a frame that finds the buffer full ends
 *                          the session, and the log has a warning.
 * @param handshakeTimeout  Ceiling on one connection's handshake — not a weave timeout. kuilt's greeting, which comes last, has 10 s of its own
 *                          as well, so a longer ceiling is only for the radio's part.
 */
public fun nearbyLoom(
    context: Context,
    scope: CoroutineScope,
    serviceId: String = NearbyLoom.DEFAULT_SERVICE_ID,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    handshakeTimeout: Duration = NearbyLoom.DEFAULT_HANDSHAKE_TIMEOUT,
): NearbyLoom = NearbyLoom(
    api = GmsNearbyApi(context, scope),
    serviceId = serviceId,
    policy = policy,
    handshakeTimeout = handshakeTimeout,
)
