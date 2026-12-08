package us.tractat.kuilt.nw

import com.sun.jna.Callback
import com.sun.jna.Pointer

/**
 * One `libkuilt.dylib` runtime handle, and the only way to reach it: every native call on [handle] goes
 * through [call], and [release] destroys the runtime exactly once (#4192).
 *
 * It owns the three things whose lifetime is the runtime's, so none of them can outlive or underlive it:
 *  - **the handle.** After [release], [call] never dereferences it, so a call that comes late is a refusal
 *    rather than a use-after-free. A call already in flight when [release] runs is not raced either: the
 *    destroy is deferred until the last one returns, so [release] never blocks and never waits on a
 *    native call that only the destroy would end.
 *  - **the callbacks.** JNA holds a callback weakly and frees its trampoline once the callback is
 *    collected, while the dylib may call it until `nw_runtime_destroy` returns. [install] holds each one
 *    strongly from before the dylib sees it until the destroy has returned, and drops them after.
 *  - **the destroy.** `nw_runtime_destroy` runs once, on whichever of [release] and the last in-flight
 *    [call] finds the runtime released and idle. A second destroy is a use-after-free per the bridge ABI.
 *
 * It holds no reference to the bridge, which is what lets the bridge's `Cleaner` hold this object, and so
 * the callbacks, without rooting the bridge it is waiting to see collected. The callbacks it holds must
 * keep to the same rule: a callback that captured the bridge would root it from here.
 */
internal class NwNativeRuntime(private val lib: NwNativeLib, private val handle: Pointer) {
    private val lock = Any()

    /** Native calls on [handle] that have not yet returned. Guarded by [lock]. */
    private var inFlight = 0

    /** Set once by [release]; no [call] starts after it. Guarded by [lock]. */
    private var released = false

    /** Every installed callback, strongly, until the destroy has returned. Guarded by [lock]. */
    private var callbacks: List<Callback> = emptyList()

    /**
     * Run [op] against the live handle, or return [ifReleased] without touching it once [release] has run.
     * Never holds [lock] across the native call.
     */
    fun <T> call(ifReleased: () -> T, op: NwNativeLib.(Pointer) -> T): T {
        val entered = synchronized(lock) { if (released) false else true.also { inFlight++ } }
        if (!entered) return ifReleased()
        try {
            return lib.op(handle)
        } finally {
            val destroyNow = synchronized(lock) { --inFlight == 0 && released }
            if (destroyNow) destroy()
        }
    }

    /** Hold [callback] until the runtime is destroyed, then hand it to the dylib with [register]. */
    fun <C : Callback> install(callback: C, register: NwNativeLib.(Pointer, C) -> Unit) {
        call(ifReleased = { error("nw bridge: cannot install a callback on a released runtime") }) { handle ->
            synchronized(lock) { callbacks = callbacks + callback }
            register(handle, callback)
        }
    }

    /**
     * Destroy the runtime now, or as soon as the native calls in flight have returned. Idempotent, never
     * blocks on a call in flight, and safe from inside one of the runtime's own callbacks.
     */
    fun release() {
        val destroyNow = synchronized(lock) {
            if (released) false else {
                released = true
                inFlight == 0
            }
        }
        if (destroyNow) destroy()
    }

    /** Reached exactly once: [released] admits no new [call], so only one caller sees the count reach zero. */
    private fun destroy() {
        lib.nw_runtime_destroy(handle)
        // On return no callback of this runtime is running or will run, so the trampolines may go.
        synchronized(lock) { callbacks = emptyList() }
    }
}
