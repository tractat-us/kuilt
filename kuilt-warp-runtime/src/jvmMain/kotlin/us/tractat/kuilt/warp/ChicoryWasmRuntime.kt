package us.tractat.kuilt.warp

import com.dylibso.chicory.runtime.ChicoryInterruptedException
import com.dylibso.chicory.runtime.ExportFunction
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.Memory
import com.dylibso.chicory.wasm.ChicoryException
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.UnlinkableException
import com.dylibso.chicory.wasm.WasmModule
import com.dylibso.chicory.wasm.types.MemoryLimits
import com.dylibso.chicory.wasm.types.TableLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.Callable
import java.util.concurrent.TimeoutException

/**
 * JVM implementation of [WasmRuntime] backed by the Chicory pure-JVM interpreter.
 *
 * [load] parses and instantiates the module once; the returned [Op] drives every invocation
 * over shared linear memory via the warp ABI:
 * - `warp_alloc(len: i32) -> i32`   — guest returns a writable pointer for `len` bytes.
 * - `warp_run(ptr: i32, len: i32) -> i64` — guest processes `memory[ptr..ptr+len)` and
 *   returns a packed pointer/length: `(resPtr.toLong() shl 32) or (resLen.toLong() and 0xFFFF_FFFF)`.
 *
 * **Sandbox guards.**
 *
 * *Load-time (Task 3):*
 * - *Import rejection* — no [withImportValues] is provided; any declared import causes
 *   Chicory's [Instance.builder] to throw [UnlinkableException], caught and rethrown as
 *   [WasmLoadException].
 * - *Memory ceiling* — the uniform declared-memory contract (see [WasmRuntime]): the declared
 *   initial and max page counts are checked against [WasmSandboxConfig.maxMemoryPages] before
 *   build, and a module declaring memory with **no explicit max** is rejected outright —
 *   matching the native and browser runtimes, which cannot clamp a compiled module's limits.
 *   No runtime clamp is applied: every loaded module carries a bounded declared max that
 *   Chicory itself enforces at `memory.grow` time. (The previous clamp was not just
 *   redundant — it *widened* a module's declared max up to the cap, silently granting more
 *   memory than the kernel declared.)
 * - *Table limit* — the module's tables are checked against [MAX_TABLE_ENTRIES], and Chicory enforces
 *   the declared max at `table.grow` time.
 * - *Load-phase execution bound* — instantiation itself is guest execution: a module's
 *   `(start)` function runs inside `Instance.builder(...).build()`. The build therefore runs on
 *   the same timed guest executor as every invocation, bounded by
 *   [WasmSandboxConfig.executionTimeout]; a CPU-bomb `(start)` is interrupted and surfaces as a
 *   terminal [WasmLoadException] naming the exceeded budget, never a hung `load()`.
 * - *Load-failure containment* — what the module makes the parser or the build throw is a
 *   [WasmLoadException]: Chicory's own [ChicoryException], any other [Exception] it lets out of a
 *   `(start)` function or a malformed section, and the three kinds of [Error] a module can cause
 *   (see [isCausedByModule]). So are a module that exports no memory and a missing
 *   `warp_alloc`/`warp_run` ABI export. A failure the module caused and that escaped `load` raw would
 *   bypass the executor's terminal-error handling and trigger an anti-entropy retry storm on a
 *   verified-but-broken kernel (a remotely-triggerable DoS).
 * - *What stays retryable* — a failure of this host rather than of the module, in `load` and in an
 *   invocation alike. It keeps its own type, because a [WasmException] would fail a good task on
 *   every peer for good:
 *     - [java.util.concurrent.RejectedExecutionException]: the guest never ran, because the runtime was
 *       closed first or other guest calls kept the worker busy for too long;
 *     - [ChicoryInterruptedException]: [close] interrupted the guest while it ran;
 *     - [InterruptedException]: the calling thread was interrupted while it waited for the guest.
 *
 *   A guest cannot bring any of these about. One that outlasts its budget is interrupted too, but
 *   what reaches the caller then is the [TimeoutException], and that is final.
 *
 * *Run-time (Task 4) — the CPU-bomb defense:*
 * - Every guest interaction (alloc, memory write, `warp_run`, result read) runs on a dedicated
 *   single-thread executor owned by this runtime. A malicious kernel that loops forever in
 *   *any* guest function is bounded by [WasmSandboxConfig.executionTimeout]: on timeout the task
 *   is cancelled with `interrupt = true`, which sets the worker thread's interrupt flag.
 * - **Interpreter-only — never call `withMachineFactory`.** Chicory's interpreter
 *   ([com.dylibso.chicory.runtime.InterpreterMachine], the default machine factory) checks
 *   `Thread.isInterrupted()` at every function-call entry and every backward branch, throwing
 *   [com.dylibso.chicory.runtime.ChicoryInterruptedException]. The AOT machine factory emits
 *   bytecode *without* these checks, which would silently defeat the timeout — so we rely on the
 *   default interpreter and must not opt into AOT. Since unbounded CPU in wasm requires a loop or
 *   recursion (straight-line code over a finite code section always terminates), and those are
 *   exactly the checked sites, the interrupt fully bounds the threat.
 * - Any [ChicoryException] from a guest call (trap, `unreachable`, OOB memory, bad packed result)
 *   except [close]'s interrupt, any other [Exception], and an [Error] the guest caused (see
 *   [isCausedByModule]) surfaces as [WasmExecutionException], preserving the cause.
 * - **Guest objects have no cap, so running out of memory is not always contained.** One allocation
 *   too large for the heap fails that call as above. A guest that fills the heap with many small
 *   arrays instead can leave `invoke` running far past its budget, and other threads of the process
 *   die of [OutOfMemoryError]. No catch here can prevent that; it needs a cap on what a guest may
 *   allocate (#3036).
 *
 * **Deterministic testing via [TimedGuestRunner]:**
 * The [timedRunner] seam replaces the real [GuestWorker] so tests can drive timeout/success
 * behaviour without real wall-clock waits. Production callers omit it (or pass `null`) to get the
 * real worker-backed runner; tests inject a fake. See [ChicoryWasmRuntimeTimingTest] for the
 * false-timeout regression proof. ([GuestWorker]'s own post-timeout drain is pinned deterministically
 * by [GuestWorkerDrainTest], which fakes the worker one level lower.)
 *
 * Construct once and reuse across loads/invokes; call [close] to release the executor thread.
 *
 * @param config Sandbox configuration (memory cap, execution timeout). Must be valid per
 *   [WasmSandboxConfig] constraints.
 * @param timedRunner Override for the timed guest invocation strategy. Pass `null` (default) for
 *   the real wall-clock runner backed by [guestWorker]. Inject a fake for deterministic tests.
 */
public class ChicoryWasmRuntime(
    public val config: WasmSandboxConfig = WasmSandboxConfig(),
    timedRunner: TimedGuestRunner? = null,
) : WasmRuntime, AutoCloseable {

    /**
     * The single-thread worker that runs every guest call. One worker per runtime, reused across
     * invocations: the Chicory instance is single-threaded, so all guest access is confined to one
     * thread at a time. A timed-out invocation interrupts the worker; the executor clears the stale
     * interrupt before the next task, so a timeout does not poison the next invoke.
     *
     * **Why the drain grace is [WasmSandboxConfig.executionTimeout] and not a new knob.** After
     * `Future.cancel(true)`, a *conforming* worker's remaining work is one stretch of straight-line
     * guest code between two interrupt checks — the interpreter checks at every function-call entry
     * and every backward branch (see the class KDoc) — plus however long it takes to be scheduled
     * onto a CPU again. Both are strictly smaller than one whole guest invocation: a budget that
     * did not cover many inter-check intervals *plus* scheduling could never retire a real call.
     * So the guest budget is already a **strict upper bound** on a conforming drain, and it is
     * already sized for this host by the same configuration that sizes the invocations — a
     * consumer who widens the budget for a slow machine widens the grace with it, and a separate
     * constant would immediately disagree with it. A worker that exceeds it is not honouring its
     * interrupt by the runtime's own contract, which is exactly when discarding is correct. The
     * worst case it admits is one extra budget of latency on the op that timed out — bounded, and
     * the same order as the unbounded skew it removes.
     *
     * **Why the queue limit is two budgets.** That is the longest one guest call can hold the worker:
     * its budget, then the grace. So a load behind a single call gets its turn, unless that call ignored
     * its interrupt: then the worker is discarded, and the load is refused, which is retried.
     *
     * Owned unconditionally, and shut down by [close], whether or not a test injected a
     * [timedRunner] over it.
     */
    private val guestWorker = GuestWorker(
        drainGrace = config.executionTimeout,
        queueLimit = config.executionTimeout * QUEUE_LIMIT_IN_BUDGETS,
    )

    /**
     * The strategy for running a task under a timeout. Defaults to [guestWorker], the real
     * wall-clock runner; tests inject a fake for deterministic control.
     *
     * Initialized after [guestWorker] so the default can reference it.
     */
    private val timedRunner: TimedGuestRunner = timedRunner ?: guestWorker

    /**
     * Serializes the timed submit+get of every guest invocation. One worker serves all loaded
     * ops, and a [WarpNode] runs owned tasks concurrently over one shared runtime. An op that waits
     * here suspends for as long as it takes, and its [WasmSandboxConfig.executionTimeout] starts only
     * once it has its turn. On the worker's own queue it would block a thread, and be refused after
     * the queue limit.
     *
     * [load] is a plain blocking call and does not take this mutex, so an op that holds it can still
     * find the worker busy with a load. [guestWorker] keeps that wait out of the op's budget (#4649).
     *
     * **Taking turns needs the drain, and until #1802 it did not have it.** The mutex only
     * guarantees a free worker if it is held until the previous task has actually left the worker.
     * Across a *completing* predecessor it is: `Future.get` returns only once the task is done. But
     * across a *timed-out* one it was not — `Future.cancel(true)` merely sets the interrupt flag and
     * returns, so the mutex was released over a still-running runaway and the next op was charged
     * for the wait behind it, relocating the very skew this mutex removed from the completion edge
     * to the timeout edge. What makes the claim hold on both edges is [guestWorker]: on a timeout it
     * proves the worker free of that task, or discards it and spawns a fresh one, before
     * returning — so `withLock` never spans a task the caller is no longer waiting for.
     *
     * (Latency-serialized per runtime; guest calls are short by design. A future perf step could
     * give each instance its own worker thread for true parallelism — see [GuestWorker].)
     */
    private val invokeMutex = Mutex()

    override fun load(bytes: ByteArray): Op {
        val module = parseModule(bytes)
        rejectUnboundedOrOversizeMemory(module)
        rejectTablesPastTheEntryLimit(declaredTables(module))
        val instance = buildInstance(module)
        val memory = instance.memory()
            ?: throw WasmLoadException("module exports no memory")
        val allocFn = exportOrThrow(instance, "warp_alloc")
        val runFn = exportOrThrow(instance, "warp_run")
        return Op { args -> invoke(memory, allocFn, runFn, args) }
    }

    /**
     * Resolves a required ABI export, converting Chicory's raw [ChicoryException] (an
     * `InvalidException` "Unknown export…" for a missing export) into a terminal
     * [WasmLoadException]. Without this, a well-formed module that simply omits an ABI export
     * would throw a non-[WasmException] that escapes the executor's terminal-error handling and
     * triggers an anti-entropy retry storm.
     */
    private fun exportOrThrow(instance: Instance, name: String): ExportFunction =
        try {
            instance.export(name)
        } catch (e: ChicoryException) {
            throw WasmLoadException("missing ABI export $name", e)
        }

    /**
     * Shuts down the dedicated guest-execution thread. The runtime is unusable afterwards. A load or an
     * invocation still under way ends promptly, with an error that leaves its task to be retried.
     */
    override fun close() {
        guestWorker.close()
    }

    private fun parseModule(bytes: ByteArray): WasmModule =
        refusingModule("malformed WASM module") { Parser.parse(bytes) }

    /**
     * Runs [block], whose only input is the module, and converts what the module made it throw into a
     * terminal [WasmLoadException] that starts with [stage].
     *
     * The catch is wider than [ChicoryException] because Chicory also fails with the JDK's own types:
     * a section size of 2^31 sets a negative buffer position (#3035), and a `(start)` function that
     * fills past the end of memory reads a null page (#4600).
     *
     * An [Error] is converted only if [isCausedByModule] names it. Any other still propagates.
     *
     * A [ChicoryInterruptedException] is about this runtime: only the host interrupts the guest thread.
     *
     * Keep [block] to Chicory calls. Wrapped around [timedRunner] it would also catch a closed
     * runtime's [java.util.concurrent.RejectedExecutionException] and fail a good module for good.
     */
    private inline fun <T> refusingModule(stage: String, block: () -> T): T =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ChicoryInterruptedException) {
            throw e
        } catch (e: UnlinkableException) {
            throw WasmLoadException("module capability violation (imports not allowed): ${e.message}", e)
        } catch (e: Exception) {
            throw WasmLoadException("$stage: $e", e)
        } catch (e: Error) {
            if (!e.isCausedByModule()) throw e
            throw WasmLoadException("$stage: $e", e)
        }

    /**
     * Whether an [Error] that came out of a Chicory call is the module's doing, so that a retry would
     * only repeat it. Each kind was produced by a module on Chicory 1.7.5:
     *
     * - [OutOfMemoryError]: Chicory allocates what the bytes ask for before it checks them. A 15-byte
     *   module whose section name claims 2^31 - 1 bytes throws one from the parser, and
     *   `array.new_default` throws one from guest code.
     * - [StackOverflowError]: the interpreter converts one from its own calls, but not from a long
     *   chain of supertypes in the parser, nor from sweeping a long linked list of guest objects after
     *   a call.
     * - [AssertionError]: on a JVM started with `-ea`, a module can fail a Java `assert` in the parser.
     *
     * **What a final [OutOfMemoryError] costs.** A good module that runs into the shortage fails its
     * task for good, whoever used the memory up. That can be more than one task: [WarpNode] keeps a
     * loaded op, and the op keeps the guest objects it allocated even after its call failed, so every
     * good task that needs the memory fails while a hostile op is held. Capping what a guest may
     * allocate is #3036.
     *
     * Not the whole of [VirtualMachineError]: an [InternalError] is a fault of the host's JVM.
     */
    private fun Error.isCausedByModule(): Boolean =
        this is OutOfMemoryError || this is StackOverflowError || this is AssertionError

    /**
     * Enforces the uniform declared-memory contract (see [WasmRuntime]) on the module's declared
     * limits before build. A module with no memory section passes here — the missing warp-ABI
     * memory is caught after instantiation ("module exports no memory").
     *
     * Policy (checked in this order, matching the native and browser runtimes):
     * - More than one memory is rejected. The cap below reads the first, and Chicory runs a guest
     *   that grows the second past it.
     * - A declared initial exceeding [WasmSandboxConfig.maxMemoryPages] is rejected.
     * - A missing declared max — [MemoryLimits.MAX_PAGES] (65536) is Chicory's sentinel for "no
     *   max declared in the binary" — is rejected: an unbounded module could `memory.grow` to
     *   ~4 GiB (a memory-bomb DoS), and the browser runtime cannot clamp post-compile, so the
     *   only contract enforceable identically everywhere is a required bounded max.
     * - An explicit max exceeding the cap is rejected.
     *
     * No [MemoryLimits] clamp is applied to the instance: the surviving declared max is bounded
     * and Chicory enforces it at `memory.grow` time. (The previous clamp-to-cap silently
     * *widened* a declared max below the cap — a kernel that declared 1 page could grow to 16.)
     */
    private fun rejectUnboundedOrOversizeMemory(module: WasmModule) {
        val memSection = module.memorySection().orElse(null) ?: return
        if (memSection.memoryCount() == 0) return
        if (memSection.memoryCount() > 1) {
            throw WasmLoadException("module declares ${memSection.memoryCount()} memories; the sandbox cap covers one")
        }
        val limits = memSection.getMemory(0).limits()
        val initial = limits.initialPages()
        if (initial > config.maxMemoryPages) {
            throw WasmLoadException(
                "module initial memory $initial pages exceeds sandbox cap ${config.maxMemoryPages} pages",
            )
        }
        val declaredMax = limits.maximumPages()
        if (declaredMax == MemoryLimits.MAX_PAGES) {
            throw WasmLoadException(
                "module declares memory with no explicit max (unbounded growth not allowed); " +
                    "declare a max <= ${config.maxMemoryPages} pages",
            )
        }
        if (declaredMax > config.maxMemoryPages) {
            throw WasmLoadException(
                "module memory exceeds sandbox cap: declared max $declaredMax pages > ${config.maxMemoryPages} pages",
            )
        }
    }

    /**
     * Chicory's own reading of the table section. [TableLimits.LIMIT_MAX] (10,000,000) is its sentinel
     * for "no max declared", and is far past the limit if a module does declare it.
     */
    private fun declaredTables(module: WasmModule): List<DeclaredTableLimits> {
        val section = module.tableSection()
        return List(section.tableCount()) { index ->
            val limits = section.getTable(index).limits()
            DeclaredTableLimits(limits.min(), limits.max().takeUnless { it == TableLimits.LIMIT_MAX })
        }
    }

    /**
     * Instantiates the module **on the timed guest executor** — instantiation is guest
     * execution: a module's `(start)` function runs inside `build()`, so building on the
     * caller thread would let a CPU-bomb `(start)` hang `load()` outside any budget (the
     * load-phase sibling of the invoke CPU-bomb defense, #1290/#1298). A `(start)` exceeding
     * [WasmSandboxConfig.executionTimeout] interrupts the worker (the interpreter terminates
     * the runaway at the next backward branch / call entry) and `load` fails terminally with a
     * [WasmLoadException] naming the exceeded budget.
     *
     * `load` is a plain blocking call, not serialized by the (suspending) invoke mutex, so it may
     * have to queue behind another guest call. That wait is not part of the budget. It has its own
     * bound, and a load that reaches it fails with a
     * [java.util.concurrent.RejectedExecutionException], which is retried (#4649).
     */
    private fun buildInstance(module: WasmModule): Instance {
        var built: Instance? = null
        try {
            // No withMachineFactory(...): the default InterpreterMachine is required so the
            // execution-time interrupt checks fire (see class KDoc — interpreter-only).
            // No withMemoryLimits(...): the declared limits were validated above and the
            // engine enforces them natively.
            timedRunner.run(
                config.executionTimeout,
                Callable {
                    // Inside the task, so only the build's own failures are the module's fault.
                    built = refusingModule("module failed to instantiate") { Instance.builder(module).build() }
                    NO_RESULT
                },
            )
        } catch (e: TimeoutException) {
            throw WasmLoadException(
                "module instantiation exceeded ${config.executionTimeout} ((start)-section execution budget)",
                e,
            )
        }
        return checkNotNull(built) { "timed runner returned without building an instance" }
    }

    /**
     * Runs one ABI round-trip under the execution-time bound.
     *
     * The blocking work (real-executor submit + `Future.get(timeout)`) is **real wall-clock work**
     * — the guest burns real CPU on the dedicated worker thread — so it deliberately runs on
     * [Dispatchers.IO], a real blocking context, NOT the caller's (possibly virtual-time)
     * scheduler. This is the sanctioned real-threading exception to the no-production-dispatcher
     * rule: the timeout is a wall-clock CPU bound and cannot be driven by virtual time.
     * [Dispatchers.IO] only *waits*; the guest itself runs on [guestWorker], whose interrupt
     * flag is what terminates a runaway kernel.
     *
     * Tests inject a [TimedGuestRunner] fake; [Dispatchers.IO] is still used, but the fake
     * executes the callable synchronously (no blocking) so the switch is cheap and harmless.
     */
    private suspend fun invoke(
        memory: Memory,
        allocFn: ExportFunction,
        runFn: ExportFunction,
        args: ByteArray,
    ): ByteArray = withContext(Dispatchers.IO) {
        // The whole timedRunner.run() call is the critical section: only one guest call is timed
        // at a time, so the timeout measures execution, not time spent queued behind another op
        // (see invokeMutex KDoc). withLock is cancellation-cooperative.
        invokeMutex.withLock {
            try {
                timedRunner.run(config.executionTimeout, Callable { runGuest(memory, allocFn, runFn, args) })
            } catch (e: TimeoutException) {
                throw WasmExecutionException("WASM execution exceeded ${config.executionTimeout}", e)
            }
        }
    }

    private companion object {
        /** Sentinel for a timed task run for its side effect (instantiation), not for bytes. */
        val NO_RESULT: ByteArray = ByteArray(0)

        /** One budget for the call in front to run, and one for it to be stopped. */
        const val QUEUE_LIMIT_IN_BUDGETS = 2
    }

    /**
     * [runAbi] on the guest thread, with whatever the guest made it throw converted into a terminal
     * [WasmExecutionException].
     *
     * The conversion is here and not around [timedRunner], for the reason [refusingModule] gives: what
     * [timedRunner] itself throws, other than a [TimeoutException], is about this host (#4631).
     */
    private fun runGuest(memory: Memory, allocFn: ExportFunction, runFn: ExportFunction, args: ByteArray): ByteArray =
        try {
            runAbi(memory, allocFn, runFn, args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: WasmException) {
            // Already terminal — the common decoder's bounds rejection ([requireInBounds])
            // arrives as a WasmExecutionException; rethrow rather than double-wrap.
            throw e
        } catch (e: ChicoryInterruptedException) {
            // Only the host interrupts the guest thread. If it did so because the budget ran out, the
            // caller already has the TimeoutException and never sees this.
            throw e
        } catch (e: ChicoryException) {
            // A trap / unreachable / OOB / bad packed result.
            throw WasmExecutionException("WASM kernel trapped: ${e.message}", e)
        } catch (e: Exception) {
            throw WasmExecutionException("WASM kernel failed: ${e.message}", e)
        } catch (e: Error) {
            if (!e.isCausedByModule()) throw e
            throw WasmExecutionException("WASM kernel failed: $e", e)
        }

    /**
     * The ABI marshalling, executed entirely on [guestWorker]'s thread so all guest access is bounded.
     *
     * The `warp_alloc` return and the packed `warp_run` result are fully guest-controlled
     * `i32`/`i64` words, decoded exclusively through the common safe decoder ([requireInBounds] /
     * [decodeWarpResult]) as **unsigned** [Long]s — never a hand-rolled unpack, whose signed
     * [Int] narrowing is exactly the sandbox-escape class the common decoder exists to prevent
     * (see [GuestRegion]). Only after validation are the words narrowed for Chicory's
     * [Int]-addressed [Memory] API, which then re-checks natively.
     */
    private fun runAbi(
        memory: Memory,
        allocFn: ExportFunction,
        runFn: ExportFunction,
        args: ByteArray,
    ): ByteArray {
        val argPtr = allocFn.apply(args.size.toLong())[0] and 0xFFFF_FFFFL
        requireInBounds(argPtr, args.size.toLong(), memorySizeOf(memory))
        memory.write(argPtr.toInt(), args)
        val packed = runFn.apply(argPtr, args.size.toLong())[0]
        return decodeWarpResult(packed, memorySizeOf(memory)) { ptr, len ->
            memory.readBytes(ptr.toInt(), len.toInt())
        }
    }

    /**
     * The *current* linear-memory size in bytes — fetched after each guest call, which may have
     * grown memory (up to its validated declared max).
     */
    private fun memorySizeOf(memory: Memory): Long = memory.pages().toLong() * Memory.PAGE_SIZE
}
