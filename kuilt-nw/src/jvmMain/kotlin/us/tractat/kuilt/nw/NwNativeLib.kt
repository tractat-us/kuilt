package us.tractat.kuilt.nw

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.runCatchingCancellable

/**
 * JNA façade over `libkuilt.dylib` — the macOS-only Kotlin/Native shared library
 * that exposes Apple's Network.framework (`RealNwApi`) to the JVM.
 *
 * The dylib is built from the `macosArm64` target of this same module (see
 * `binaries.sharedLib` in `build.gradle.kts`) and bundled inside the JVM jar at
 * `darwin-aarch64/libkuilt.dylib`. JNA picks the right architecture automatically
 * when [Native.load] runs from inside a Mac JVM.
 *
 * **Loading is platform-gated**: [load] returns `null` on non-macOS hosts
 * (Linux/Windows) so the JVM target compiles and runs portably; the fabric
 * reports [FabricAvailability.Unavailable] there ([jvmAvailability]) and
 * [nwHost]/[nwJoin] fail fast with an actionable "macOS-only" error.
 *
 * ## JNA C-string / callback lifetime contract (read before adding methods)
 * - A `const char*` delivered to a JNA callback survives ONLY for the duration of
 *   the call. Copy strings out immediately (JNA maps them to Java `String`s, so
 *   they are already copied); never retain the byte pointer.
 * - Byte-buffer callbacks pass a raw [Pointer]; copy via
 *   `pointer.getByteArray(0, len)` inside the callback, before it returns.
 * - The JVM caller MUST hold a strong reference to every registered [Callback]
 *   object for the whole runtime lifetime, otherwise JNA may release the
 *   trampoline and the K/N side will SIGSEGV when it next fires the callback.
 *   [NwNativeRuntime] holds all seven for exactly this reason.
 */
internal interface NwNativeLib : Library {
    @Suppress("ktlint:standard:function-naming")
    fun kuilt_protocol_version(): Int

    /**
     * Builds a runtime wrapping `RealNwApi(NwPskMaterial(psk, identity))` and
     * returns its opaque handle, or `null` on invalid arguments. Pair every
     * successful create with exactly one [nw_runtime_destroy].
     */
    @Suppress("ktlint:standard:function-naming")
    fun nw_runtime_create(psk: ByteArray, pskLen: Int, identity: ByteArray, identityLen: Int): Pointer?

    /**
     * Gracefully tears the runtime down and releases the handle. Idempotent only
     * across `null`; passing the same non-null pointer twice is a use-after-free.
     *
     * Blocks until no callback of this runtime is running, so nothing a callback waits for may be held
     * across this call. Called from inside one of the runtime's callbacks, it waits only for the others.
     */
    @Suppress("ktlint:standard:function-naming")
    fun nw_runtime_destroy(handle: Pointer?)

    /**
     * Creates an in-process loopback rendezvous, returning its opaque handle. Shared by exactly one
     * host/joiner runtime pair built with [nw_runtime_create_loopback]: the host publishes its bound
     * port into it, the joiner awaits that port before dialling `127.0.0.1:port`. Pair every
     * successful create with exactly one [nw_loopback_rendezvous_destroy].
     */
    @Suppress("ktlint:standard:function-naming")
    fun nw_loopback_rendezvous_create(): Pointer?

    /**
     * Disposes a loopback rendezvous handle. Destroy the host/joiner runtimes (via
     * [nw_runtime_destroy]) BEFORE the rendezvous. Idempotent only across `null`; passing the same
     * non-null pointer twice is a use-after-free.
     */
    @Suppress("ktlint:standard:function-naming")
    fun nw_loopback_rendezvous_destroy(handle: Pointer?)

    /**
     * Builds a direct-loopback runtime wrapping `RealNwApi(NwPskMaterial(psk, identity), loopback)`
     * over the shared [rendezvous], returning its opaque handle or `null` on invalid arguments
     * (including a null [rendezvous]). [dial] selects the role: `0` = HOST (publishes its bound
     * port, never dials), non-zero = JOINER (awaits the port, then dials). This is the CI path a
     * JVM↔JVM `SeamConformanceSuite` uses to prove the TLS-PSK link through the real dylib. Pair
     * every successful create with exactly one [nw_runtime_destroy].
     */
    @Suppress("ktlint:standard:function-naming")
    fun nw_runtime_create_loopback(
        psk: ByteArray,
        pskLen: Int,
        identity: ByteArray,
        identityLen: Int,
        rendezvous: Pointer?,
        dial: Int,
    ): Pointer?

    /** `(endpointId: char*, serviceName: char*) -> void`. Strong-ref + copy-out contract as above. */
    fun interface EndpointFoundCallback : Callback {
        @Suppress("ktlint:standard:function-naming")
        fun invoke(endpointId: String, serviceName: String)
    }

    /**
     * `(connectionId: char*, endpointId: char*, serviceName: char*) -> void`.
     * `endpointId`/`serviceName` are empty for an inbound (host-role) connection.
     */
    fun interface ConnectionOpenedCallback : Callback {
        @Suppress("ktlint:standard:function-naming")
        fun invoke(connectionId: String, endpointId: String, serviceName: String)
    }

    /**
     * `(connectionId: char*, data: char*, len: int) -> void`. The [data] pointer
     * is valid only for the duration of the call; copy out via
     * `data.getByteArray(0, len)` immediately.
     */
    fun interface BytesReceivedCallback : Callback {
        @Suppress("ktlint:standard:function-naming")
        fun invoke(connectionId: String, data: Pointer, len: Int)
    }

    /** `(connectionId: char*, reason: char*) -> void`. Empty [reason] ⇒ graceful/`null`. */
    fun interface ConnectionClosedCallback : Callback {
        @Suppress("ktlint:standard:function-naming")
        fun invoke(connectionId: String, reason: String)
    }

    /**
     * `(connectionId: char*, reason: char*) -> void` (#1539). The drop-tolerant native close STATE signal:
     * fires once per newly-latched `Closed` marker in `RealNwApi.connectionStates` (the unified monotone map).
     * Empty [reason] ⇒ graceful/`null`, matching [ConnectionClosedCallback].
     *
     * Unlike [ConnectionClosedCallback] — the lossy per-event close stream that can DROP a `failed`/`cancelled`
     * close at the K/N `tryEmit` or JVM staging boundary and strand a zombie peer — this is sourced from the
     * transport's authoritative monotone STATE, so a close it delivers can never be dropped. The bridge latches
     * each marker into its own drop-tolerant `connectionStates` `Closed` state off THIS callback, not the
     * droppable event (Closed supersedes the connection's prior viability entry — no separate prune needed).
     */
    fun interface ConnectionClosedStateCallback : Callback {
        @Suppress("ktlint:standard:function-naming")
        fun invoke(connectionId: String, reason: String)
    }

    /**
     * `(connectionId: char*, viable: int) -> void` (#1507). [viable] is `1` when the connection's path is
     * up (`ready`, `NwConnState.Viable`) and `0` when it is lost (`ready → waiting`, `NwConnState.PathLost`).
     * Fires once per per-connection path-state change; the bridge applies each as a latest-wins delta into its
     * drop-tolerant `connectionStates` state (#1509/#1539). Closed connections are not delivered here — the
     * bridge learns "closed" from the drop-tolerant [ConnectionClosedStateCallback] (#1539).
     */
    fun interface ViabilityCallback : Callback {
        @Suppress("ktlint:standard:function-naming")
        fun invoke(connectionId: String, viable: Int)
    }

    /**
     * `(sendId: long, result: int) -> void` (#4368). Ends the [nw_send_async] that was given [sendId]: `0` once the
     * transport has taken the bytes, `<0` if it did not. Called once for each send that returned `0`, possibly
     * before it returned, and not at all for one still waiting when the runtime is destroyed.
     */
    fun interface SendCompletedCallback : Callback {
        @Suppress("ktlint:standard:function-naming")
        fun invoke(sendId: Long, result: Int)
    }

    @Suppress("ktlint:standard:function-naming")
    fun nw_set_endpoint_found_callback(handle: Pointer?, cb: EndpointFoundCallback)

    @Suppress("ktlint:standard:function-naming")
    fun nw_set_connection_opened_callback(handle: Pointer?, cb: ConnectionOpenedCallback)

    @Suppress("ktlint:standard:function-naming")
    fun nw_set_bytes_received_callback(handle: Pointer?, cb: BytesReceivedCallback)

    @Suppress("ktlint:standard:function-naming")
    fun nw_set_connection_closed_callback(handle: Pointer?, cb: ConnectionClosedCallback)

    @Suppress("ktlint:standard:function-naming")
    fun nw_set_connection_closed_state_callback(handle: Pointer?, cb: ConnectionClosedStateCallback)

    @Suppress("ktlint:standard:function-naming")
    fun nw_set_connection_viability_callback(handle: Pointer?, cb: ViabilityCallback)

    @Suppress("ktlint:standard:function-naming")
    fun nw_set_send_completed_callback(handle: Pointer?, cb: SendCompletedCallback)

    /** All ops return `0` on success, `<0` on error. */
    @Suppress("ktlint:standard:function-naming")
    fun nw_start_listening(handle: Pointer?, serviceName: String, serviceType: String): Int

    @Suppress("ktlint:standard:function-naming")
    fun nw_stop_listening(handle: Pointer?): Int

    @Suppress("ktlint:standard:function-naming")
    fun nw_start_browsing(handle: Pointer?, serviceType: String): Int

    @Suppress("ktlint:standard:function-naming")
    fun nw_stop_browsing(handle: Pointer?): Int

    /**
     * Dials and returns at once: the number of the dial, or `<0` if nothing was dialled. Its connection is called [CONNECTION_ID_PREFIX] and
     * the number.
     */
    @Suppress("ktlint:standard:function-naming")
    fun nw_connect(handle: Pointer?, endpointId: String): Int

    @Suppress("ktlint:standard:function-naming")
    fun nw_disconnect(handle: Pointer?, connectionId: String): Int

    /**
     * Gives the bytes to the transport and returns without waiting for it to take them; [SendCompletedCallback]
     * says when it has. The dylib also exports a `nw_send` that blocks its thread instead, for tests.
     */
    @Suppress("ktlint:standard:function-naming")
    fun nw_send_async(handle: Pointer?, connectionId: String, data: ByteArray, len: Int, sendId: Long): Int

    companion object {
        const val LIBRARY_NAME: String = "kuilt"

        /**
         * Bridge ABI version this Kotlin code expects. Must match the
         * `PROTOCOL_VERSION` compiled into `Bridge.kt` on the macOS K/N side. A
         * mismatch means a stale or wrong-arch dylib is on the classpath.
         *
         * Bumped to `2` for the `nw_set_connection_closed_state_callback` export (#1539): the bridge now
         * registers that callback at construction, so a stale dylib lacking the symbol must fail the fast
         * ABI check ([openBridge]) rather than the later JNA `UnsatisfiedLinkError`.
         *
         * Bumped to `3` for `nw_set_send_completed_callback` and `nw_send_async` (#4368), for the same reason.
         *
         * Bumped to `4` because `nw_connect` returns the number of its dial (#4572). An older dylib returns `0` for every one.
         */
        const val EXPECTED_PROTOCOL_VERSION: Int = 4

        /** The reason attached to [FabricAvailability.Unavailable] off macOS-arm64. */
        const val UNAVAILABLE_REASON: String =
            "kuilt-nw's JVM bridge is macOS-only (Apple Network.framework over a native dylib); " +
                "it loads only on a macOS-arm64 host. Use mDNS/WebSocket for cross-platform LAN " +
                "on Linux/Windows."

        /**
         * The one loaded dylib, held for the life of the process (#4364).
         *
         * JNA's own cache holds a library weakly. Without this reference, the dylib is collected once every
         * caller has dropped it, and the next load unpacks and maps a **second** copy beside the first. Both
         * register the same Objective-C classes, so calls from one land in the other and can crash the process.
         *
         * A load that throws is not remembered: `lazy` runs again on the next read.
         */
        private val library: NwNativeLib by lazy { Native.load(LIBRARY_NAME, NwNativeLib::class.java) }

        /**
         * Loads the dylib if available, else returns `null`. Idempotent: once a load succeeds, every call
         * returns that same [library]. A failed load is tried again on the next call. Returns `null` on
         * Linux/Windows (never even attempts the load).
         */
        fun load(): NwNativeLib? {
            if (!isMacOs) return null
            return runCatchingCancellable { library }.getOrNull()
        }

        /**
         * Pure availability mapping: [FabricAvailability.Available] iff the dylib
         * is [loaded], else [FabricAvailability.Unavailable]. Split out from
         * [jvmAvailability] so both branches are testable without a real dylib.
         */
        fun availabilityFor(loaded: Boolean): FabricAvailability =
            if (loaded) FabricAvailability.Available else FabricAvailability.Unavailable(UNAVAILABLE_REASON)

        /** Fabric availability on this JVM: [FabricAvailability.Available] only on macOS-arm64 with the dylib present. */
        fun jvmAvailability(): FabricAvailability = availabilityFor(load() != null)

        private val isMacOs: Boolean
            get() = System.getProperty("os.name").orEmpty().lowercase().contains("mac")
    }
}
