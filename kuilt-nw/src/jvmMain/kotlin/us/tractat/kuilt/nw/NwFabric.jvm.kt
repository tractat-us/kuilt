package us.tractat.kuilt.nw

import com.sun.jna.Pointer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.freshPeerId
import kotlin.random.Random
import kotlin.time.Duration

/**
 * Build an [NwLoom] over Apple's Network.framework from a **macOS desktop JVM**, deriving the link's
 * TLS pre-shared key from an out-of-band [roomKey] (#4189).
 *
 * The JVM twin of the Apple `appleNwLoom`, with the same name and parameters, so a desktop build and an
 * iPhone build wire the fabric with the same line and meet in one room: hand the loom to
 * `SeamRoomFactory.electLobby`, to [NwRoomHost], or to a `join`, and read [NwLoom.visiblePeers] for a
 * lobby view. Underneath, the loom drives the bundled `libkuilt.dylib` (`darwin-aarch64`) through JNA,
 * and the dylib runs the same Network.framework code the Apple targets do.
 *
 * The [roomKey] is a **bearer secret, not a label**: HKDF-SHA256 turns it into the TLS-PSK that secures
 * every link, so only a peer holding the same `roomKey` under the same [serviceType] completes the
 * handshake, whichever platform it runs on.
 *
 * **macOS only.** On any other JVM, or on a Mac without the dylib, the loom is still built: its
 * [NwLoom.availability] answers [FabricAvailability.Unavailable] with the reason, and a weave on it throws
 * [IllegalStateException] with that reason before anything listens — the same exception
 * [nwHost]/[nwJoin] throw there. Check the availability first to offer another fabric instead.
 *
 * **Close the loom to release the bridge's native runtime** (#4192). [NwLoom.close] destroys it at once,
 * or, if a native call is still in flight, as soon as that call returns. Close the seam first, since a
 * seam left open loses its links when the runtime goes. A weave still waiting for its first peer fails
 * at once with the close's [IllegalStateException]. A loom
 * dropped without [NwLoom.close] still has its runtime released, by a `Cleaner`, at some point after the
 * loom becomes unreachable. Until that release the bridge holds every callback it handed the dylib, so a
 * native callback in that window always has somewhere to land. The loom built off macOS has no runtime,
 * and closing it only ends it.
 *
 * Its peer id crosses the bridge as the name the loom advertises, which the dylib also publishes as the
 * Bonjour TXT id (#3954), so a peer browsing for it sees [selfId] on both.
 *
 * @param serviceType the Bonjour service type both advertised and browsed (e.g. `"_kuilt._tcp"`).
 * @param roomKey     the out-of-band shared secret the TLS-PSK is derived from.
 * @param selfId      this peer's stable identity; defaults to a fresh random UUID per loom (#1405).
 * @param policy      inbound delivery policy for each woven [Seam] (default [DeliveryPolicy.Reliable]). With `Overflow.FAIL`, a frame that
 *   finds the buffer full costs its peer the link, and not the session: see [NwLoom].
 * @param weaveTimeout how long [NwLoom.weave] waits for the first peer before failing
 *   (default [NwLoom.DEFAULT_WEAVE_TIMEOUT]), when it waits for one at all: see [weaveReturns].
 * @param wovenPathGrace how long a connection whose network path has vanished is given to come back
 *   before the woven seam gives up on it (default [NwLoom.DEFAULT_WOVEN_PATH_GRACE]); see the Apple
 *   `appleNwLoom` for why shortening it is not a latency knob.
 * @param weaveReturns when [NwLoom.weave] returns: once it has a peer (default), or at once, alone, with a seam
 *   that goes on advertising until it is closed ([NwWeaveReturn.AtOnce]), for a lobby a device may open first.
 * @param maxQueuedBytes how many bytes may wait to be sent to one peer. A send to a peer with more than that
 *   waiting waits for room (default [NwLoom.DEFAULT_MAX_QUEUED_BYTES], 4 MiB).
 * @param stallBound how long a peer may take none of what it is sent before the seam drops it (default
 *   [NwLoom.DEFAULT_STALL_BOUND], 10s). It may come back at once, and is kept out for a while only if it stops again soon: see *A peer that
 *   stops reading* in [NwLoom].
 * @param replacementBound how long, in all, a duplicate link to a peer may take to finish the message it is on once
 *   another link has replaced it (default [NwLoom.DEFAULT_REPLACEMENT_BOUND], 30s). See [NwLoom].
 * @throws IllegalStateException on a Mac whose `libkuilt.dylib` speaks another bridge protocol version,
 *   or refuses to open a runtime: a stale or wrong-architecture dylib on the classpath.
 * @sample us.tractat.kuilt.nw.samples.electOneLobbyOnDesktopAndPhone
 */
public fun appleNwLoom(
    serviceType: String,
    roomKey: String,
    selfId: PeerId = freshPeerId(),
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    weaveTimeout: Duration = NwLoom.DEFAULT_WEAVE_TIMEOUT,
    wovenPathGrace: Duration = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
    weaveReturns: NwWeaveReturn = NwWeaveReturn.OnFirstPeer,
    maxQueuedBytes: Int = NwLoom.DEFAULT_MAX_QUEUED_BYTES,
    stallBound: Duration = NwLoom.DEFAULT_STALL_BOUND,
    replacementBound: Duration = NwLoom.DEFAULT_REPLACEMENT_BOUND,
): NwLoom = appleNwLoom(
    lib = NwNativeLib.load(),
    opener = NwRuntimeOpener.Bonjour,
    serviceType = serviceType,
    roomKey = roomKey,
    selfId = selfId,
    policy = policy,
    weaveTimeout = weaveTimeout,
    wovenPathGrace = wovenPathGrace,
    weaveReturns = weaveReturns,
    maxQueuedBytes = maxQueuedBytes,
    stallBound = stallBound,
    replacementBound = replacementBound,
)

/**
 * The body of the public [appleNwLoom], over a given [lib] (`null` where the dylib does not load) and
 * runtime [opener]. The tests that prove the loom's [NwLoom.close] destroys its runtime build their loom
 * here, with a loopback opener, so what they prove is the wiring the public factory ships.
 */
internal fun appleNwLoom(
    lib: NwNativeLib?,
    opener: NwRuntimeOpener,
    serviceType: String,
    roomKey: String,
    selfId: PeerId,
    policy: DeliveryPolicy,
    weaveTimeout: Duration,
    wovenPathGrace: Duration,
    weaveReturns: NwWeaveReturn,
    maxQueuedBytes: Int,
    stallBound: Duration,
    replacementBound: Duration,
): NwLoom {
    val bridge = lib?.let { openBridge(it, serviceType, roomKey, opener) }
    return NwLoom(
        api = bridge ?: UnavailableBridge,
        serviceType = serviceType,
        selfId = selfId,
        policy = policy,
        random = Random.Default,
        weaveTimeout = weaveTimeout,
        wovenPathGrace = wovenPathGrace,
        weaveReturns = weaveReturns,
        maxQueuedBytes = maxQueuedBytes,
        stallBound = stallBound,
        replacementBound = replacementBound,
        // This loom is the only holder of the bridge it opened, so closing the loom destroys its runtime.
        ownedBinding = bridge ?: NwLoom.NOT_OWNED,
    )
}

/**
 * Start hosting a peer-to-peer session over Apple's local radios from a **macOS
 * desktop JVM**, encrypted with a code you share out of band.
 *
 * The JVM counterpart of the appleMain `nwHost`, and the same one line over [appleNwLoom]. Everyone who
 * wants in must be given the same `roomKey` (the session's password) ahead of time.
 *
 * - **The `roomKey` is a bearer secret, not a label** — a `null` [Pattern.roomKey]
 *   throws immediately, before any network is touched. An open, unencrypted
 *   session is not allowed on this fabric.
 * - **macOS-only** — on a non-macOS JVM (or without the dylib) this throws an
 *   [IllegalStateException] naming the macOS-only limitation; check [appleNwLoom]'s
 *   [NwLoom.availability] first if you need to branch gracefully.
 *
 * @param pattern     the session to open; its [Pattern.roomKey] is the required bearer secret.
 * @param serviceType the Bonjour service type to advertise and browse (e.g. `"_kuilt._tcp"`).
 * @throws IllegalArgumentException if [Pattern.roomKey] is `null`.
 * @throws IllegalStateException if the macOS bridge dylib cannot be loaded (non-macOS JVM).
 */
public suspend fun nwHost(pattern: Pattern, serviceType: String): Seam {
    val secret = requireNotNull(pattern.roomKey) {
        "nwHost requires a non-null Pattern.roomKey: on the Apple Network.framework fabric the " +
            "roomKey is the bearer secret the TLS pre-shared key is derived from — an open, " +
            "unencrypted session is not allowed. Set Pattern.roomKey to the code you share " +
            "out of band with joiners."
    }
    return appleNwLoom(serviceType, secret).host(pattern)
}

/**
 * Join a peer-to-peer session over Apple's local radios from a **macOS desktop
 * JVM**, encrypted with a code you were given out of band.
 *
 * The JVM counterpart of the appleMain `nwJoin`, and the same one line over [appleNwLoom]. You must
 * supply the same `roomKey` (the [Tag.roomKey]) the host used.
 *
 * - **The `roomKey` is a bearer secret, not a label** — a `null` [Tag.roomKey]
 *   throws immediately. You cannot join an open, unencrypted session because
 *   there is no such thing here.
 * - **macOS-only** — throws an [IllegalStateException] on a non-macOS JVM.
 *
 * @param tag         the session to join; its [Tag.roomKey] is the required bearer secret.
 * @param serviceType the Bonjour service type to browse (e.g. `"_kuilt._tcp"`).
 * @throws IllegalArgumentException if [Tag.roomKey] is `null`.
 * @throws IllegalStateException if the macOS bridge dylib cannot be loaded (non-macOS JVM).
 */
public suspend fun nwJoin(tag: Tag, serviceType: String): Seam {
    val secret = requireNotNull(tag.roomKey) {
        "nwJoin requires a non-null Tag.roomKey: on the Apple Network.framework fabric the " +
            "roomKey is the bearer secret the TLS pre-shared key is derived from — you cannot " +
            "join an open, unencrypted session. Set Tag.roomKey to the code the host shared " +
            "with you out of band."
    }
    return appleNwLoom(serviceType, secret).join(tag)
}

/**
 * How a bridge asks the dylib for its native runtime: over Bonjour for [appleNwLoom], or over a
 * `127.0.0.1` loopback rendezvous for the tests that prove the TLS-PSK link with no network.
 */
internal fun interface NwRuntimeOpener {
    /** Returns the runtime's handle, or `null` when the dylib refused the arguments. */
    fun open(lib: NwNativeLib, psk: NwPskMaterial): Pointer?

    companion object {
        /** The production runtime: advertises and browses over Bonjour. */
        val Bonjour: NwRuntimeOpener = NwRuntimeOpener { lib, psk ->
            lib.nw_runtime_create(psk.psk, psk.psk.size, psk.identity, psk.identity.size)
        }
    }
}

/**
 * Open a [BridgeNwApi] whose TLS-PSK is derived from [roomKey] under [serviceType]: the one path
 * [appleNwLoom] and the bridge's TLS-PSK tests share, so the derivation they prove is the one shipped.
 *
 * Fails fast on an ABI mismatch (a stale or wrong-arch `libkuilt.dylib` on the classpath) before any
 * pointer crosses the cdecl boundary, where a version skew is otherwise a silent use-after-free.
 */
internal fun openBridge(lib: NwNativeLib, serviceType: String, roomKey: String, opener: NwRuntimeOpener): BridgeNwApi {
    val abi = lib.kuilt_protocol_version()
    check(abi == NwNativeLib.EXPECTED_PROTOCOL_VERSION) {
        "stale or mismatched libkuilt.dylib: bridge ABI $abi != expected ${NwNativeLib.EXPECTED_PROTOCOL_VERSION}"
    }
    val handle = opener.open(lib, NwPsk.derive(roomKey, serviceType))
        ?: error("libkuilt.dylib refused to open a runtime on a macOS host — likely a stale or wrong-arch dylib")
    return BridgeNwApi(lib, handle)
}

/**
 * The binding of an [appleNwLoom] built where the bridge cannot load. It answers
 * [FabricAvailability.Unavailable], which makes [NwLoom.weave] refuse before calling any of the operations
 * below; they throw the same reason in case anything else does.
 */
private object UnavailableBridge : NwApi {
    override fun availability(): FabricAvailability = NwNativeLib.availabilityFor(loaded = false)

    override suspend fun startListening(serviceName: String, serviceType: String): Unit = unavailable()

    override suspend fun stopListening(): Unit = unavailable()

    override suspend fun startBrowsing(serviceType: String): Unit = unavailable()

    override suspend fun stopBrowsing(): Unit = unavailable()

    override suspend fun connect(endpoint: NwEndpoint): Unit = unavailable()

    override suspend fun disconnect(connectionId: NwConnectionId): Unit = unavailable()

    override suspend fun send(connectionId: NwConnectionId, bytes: ByteArray): Unit = unavailable()

    override val endpointFound: Flow<NwEndpoint> = emptyFlow()
    override val connectionOpened: Flow<NwConnectionOpened> = emptyFlow()
    override val bytesReceived: Flow<NwBytesReceived> = emptyFlow()
    override val connectionClosed: Flow<NwConnectionClosed> = emptyFlow()

    private fun unavailable(): Nothing = error(NwNativeLib.UNAVAILABLE_REASON)
}
