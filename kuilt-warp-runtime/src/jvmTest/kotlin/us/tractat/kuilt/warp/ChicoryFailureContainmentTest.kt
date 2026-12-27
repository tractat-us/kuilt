package us.tractat.kuilt.warp

import com.dylibso.chicory.runtime.ChicoryInterruptedException
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.warp.test.WasmKernelFixtures
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * Which failures [ChicoryWasmRuntime] makes final and which it leaves to be retried (#4600).
 *
 * A [WasmException] fails the task on every peer for good, and anything else is retried. So a
 * failure the module caused has to be a [WasmException], whatever Chicory threw, and a failure
 * this process caused must not be one.
 *
 * Each module here makes Chicory 1.7.5 throw something that is not its own `ChicoryException`. Some
 * use proposals the other engines do not parse, so they cannot be in the shared conformance suite.
 */
class ChicoryFailureContainmentTest {

    /** Guest code, and what Chicory throws when it runs. */
    private val failingBodies = listOf<Pair<KClass<out Throwable>, ByteArray>>(
        // throw 0
        com.dylibso.chicory.runtime.WasmException::class to wasm(0x41, 0x00, 0x08, 0x00),
        // memory.fill(1, 0, 2^31 - 1)
        NullPointerException::class to
            wasm(0x41, 0x01, 0x41, 0x00, 0x41, 0xff, 0xff, 0xff, 0xff, 0x07, 0xfc, 0x0b, 0x00),
        // array.new_default(-1)
        NegativeArraySizeException::class to wasm(0x41, 0x7f, 0xfb, 0x07, 0x01, 0x1a),
        // table.copy(2^31 - 1, 0, 1)
        ArrayIndexOutOfBoundsException::class to
            wasm(0x41, 0xff, 0xff, 0xff, 0xff, 0x07, 0x41, 0x00, 0x41, 0x01, 0xfc, 0x0e, 0x00, 0x00),
        // v128.load, which the interpreter does not implement
        RuntimeException::class to wasm(0x41, 0x00, 0xfd, 0x00, 0x00, 0x00, 0x1a),
        // array.new_default(2^31 - 1): past the JVM's array limit, so it fails without allocating
        OutOfMemoryError::class to wasm(0x41, 0xff, 0xff, 0xff, 0xff, 0x07, 0xfb, 0x07, 0x01, 0x1a),
    )

    /** Asserting the cause proves the body really threw it: a missing ABI export is also a load failure. */
    @Test
    fun everythingAStartFunctionThrowsIsALoadFailure() {
        ChicoryWasmRuntime().use { runtime ->
            val checks = failingBodies.map { (thrown, body) ->
                {
                    val failure = assertFailsWith<WasmLoadException>("$thrown") {
                        runtime.load(kernel(body, atStart = true))
                    }
                    assertEquals<KClass<*>?>(thrown, failure.cause?.let { it::class })
                }
            }
            assertAll(*checks.toTypedArray())
        }
    }

    /** The run-time half: the same code called by `warp_run` would fail the same way on every retry. */
    @Test
    fun everythingAKernelThrowsFailsTheInvocation() = runTest {
        ChicoryWasmRuntime().use { runtime ->
            failingBodies.forEach { (thrown, body) ->
                val op = runtime.load(kernel(body, atStart = false))
                val failure = assertFailsWith<WasmExecutionException>("$thrown") { op.invoke(ByteArray(0)) }
                assertEquals<KClass<*>>(thrown, failure.rootCause()::class)
            }
        }
    }

    /**
     * A guest that outlasts its budget is stopped by the same interrupt that closing the runtime sends,
     * and Chicory reports both with the same exception. Only the closed runtime may be retried: if the
     * overrun could be too, a peer would get a whole budget of CPU for every retry.
     *
     * The loop is stopped between two instructions. The wait is stopped while the thread is blocked.
     * The budget also bounds the two loads that must succeed, so it is not cut to the bone.
     */
    @Test
    fun aGuestOverItsTimeBudgetFailsForGood() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val overruns = mapOf(
            "endless loop" to kernel(wasm(0x03, 0x40, 0x0c, 0x00, 0x0b), atStart = false),
            // memory.atomic.wait32(address 0, expected 0, timeout -1), drop
            "endless wait" to
                kernel(wasm(0x41, 0x00, 0x41, 0x00, 0x42, 0x7f, 0xfe, 0x01, 0x02, 0x00, 0x1a), atStart = false),
        )
        ChicoryWasmRuntime(WasmSandboxConfig(executionTimeout = 1.seconds)).use { runtime ->
            overruns.forEach { (what, bytes) ->
                val op = runtime.load(bytes)
                val failure = assertFailsWith<WasmExecutionException>(what) { op.invoke(ByteArray(0)) }
                assertIs<TimeoutException>(failure.rootCause(), what)
            }
            val atStart = assertFailsWith<WasmLoadException> { runtime.load(WasmKernelFixtures.START_CPU_BOMB) }
            assertIs<TimeoutException>(atStart.cause)
        }
    }

    /**
     * Chicory catches a stack overflow inside the interpreter's own calls, and only there. After every
     * top-level call it sweeps guest objects by recursing through their fields, so a long linked list
     * overflows the stack once the guest code is already done.
     */
    @Test
    fun aGuestListTooDeepToSweepIsALoadFailure() {
        ChicoryWasmRuntime(ampleTime).use { runtime ->
            val failure = assertFailsWith<WasmLoadException> { runtime.load(deepListModule(builtByStart = true)) }
            assertIs<StackOverflowError>(failure.cause)
        }
    }

    /** The same list built by `warp_run`: the module loads, and the sweep after the call overflows. */
    @Test
    fun aGuestListTooDeepToSweepFailsTheInvocation() = runTest {
        ChicoryWasmRuntime(ampleTime).use { runtime ->
            val op = runtime.load(deepListModule(builtByStart = false))
            val failure = assertFailsWith<WasmExecutionException> { op.invoke(ByteArray(0)) }
            assertIs<StackOverflowError>(failure.rootCause())
        }
    }

    /**
     * Checking that one type is a subtype of another recurses once per supertype between them. The
     * parser does it on the thread that called `load`, so the test gives that thread a small stack.
     */
    @Test
    fun aSupertypeChainTooLongToCheckIsALoadFailure() {
        ChicoryWasmRuntime().use { runtime ->
            val outcome = CompletableFuture<Unit>()
            val load = Runnable {
                try {
                    runtime.load(supertypeChainModule(length = 30_000))
                    outcome.complete(Unit)
                } catch (e: Throwable) {
                    outcome.completeExceptionally(e)
                }
            }
            Thread(null, load, "small-stack-load", SMALL_STACK_BYTES).start()
            val failure = assertFailsWith<ExecutionException> { outcome.get() }.cause
            assertIs<StackOverflowError>(assertIs<WasmLoadException>(failure).cause)
        }
    }

    /**
     * On a JVM started with `-ea`, as Gradle starts this one, a module can fail a Java `assert` in
     * Chicory. Each of these is accepted, or refused with an ordinary exception, without the flag.
     */
    @Test
    fun aModuleThatFailsAnAssertInChicoryIsALoadFailure() {
        val header = wasm(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00)
        val modules = mapOf(
            "two module names in the name section" to header +
                wasm(0x00, 0x0d, 0x04) + "name".encodeToByteArray() +
                wasm(0x00, 0x02, 0x01, 0x61, 0x00, 0x02, 0x01, 0x62),
            "a table whose reserved byte is not zero" to header +
                wasm(0x04, 0x09, 0x01, 0x40, 0x01, 0x70, 0x00, 0x01, 0xd0, 0x70, 0x0b),
        )
        ChicoryWasmRuntime().use { runtime ->
            val checks = modules.map { (what, bytes) ->
                {
                    val failure = assertFailsWith<WasmLoadException>(what) { runtime.load(bytes) }
                    assertIs<AssertionError>(failure.cause, what)
                    Unit
                }
            }
            assertAll(*checks.toTypedArray())
        }
    }

    /** The closed runtime is at fault, not the module, so another attempt may still succeed. */
    @Test
    fun aClosedRuntimeDoesNotFailTheModuleForGood() {
        val runtime = ChicoryWasmRuntime()
        runtime.close()
        assertFailsWith<RejectedExecutionException> { runtime.load(WasmKernelFixtures.REVERSE) }
    }

    /** An op outlives its runtime, because a node keeps the ops it loaded. */
    @Test
    fun invokingOnAClosedRuntimeDoesNotFailTheTaskForGood() = runTest {
        val runtime = ChicoryWasmRuntime()
        val op = runtime.load(WasmKernelFixtures.REVERSE)
        runtime.close()
        assertFailsWith<RejectedExecutionException> { op.invoke(ByteArray(0)) }
    }

    /** Closing the runtime interrupts the guest thread, which can be inside a good module's `(start)`. */
    @Test
    fun anInterruptedStartFunctionDoesNotFailTheModuleForGood() {
        ChicoryWasmRuntime(timedRunner = interruptingRunner(fromCall = 1)).use { runtime ->
            assertFailsWith<ChicoryInterruptedException> { runtime.load(WasmKernelFixtures.START_CPU_BOMB) }
        }
    }

    /** The same interrupt in the middle of `warp_run`. Call 1 is the load, which has to succeed. */
    @Test
    fun anInterruptedInvocationDoesNotFailTheTaskForGood() = runTest {
        ChicoryWasmRuntime(timedRunner = interruptingRunner(fromCall = 2)).use { runtime ->
            val op = runtime.load(WasmKernelFixtures.REVERSE)
            assertFailsWith<ChicoryInterruptedException> { op.invoke(byteArrayOf(1, 2, 3, 4)) }
        }
    }

    /**
     * Interrupting the thread that called `load` must stop the guest it was waiting for. Left running,
     * that guest holds the only worker, and the next load, of a good module, runs out of budget.
     *
     * The interrupt is set before the call, so the wait inside `load` ends as soon as it starts.
     */
    @Test
    fun anInterruptedLoadDoesNotFailTheNextModuleForGood() {
        ChicoryWasmRuntime(WasmSandboxConfig(executionTimeout = 3.seconds)).use { runtime ->
            Thread.currentThread().interrupt()
            try {
                assertFailsWith<InterruptedException> { runtime.load(WasmKernelFixtures.START_CPU_BOMB) }
            } finally {
                Thread.interrupted()
            }
            runtime.load(WasmKernelFixtures.REVERSE)
        }
    }

    /**
     * Runs the task on the calling thread, already interrupted from call number [fromCall] on, rather
     * than racing a real `close`. It reads the flag back with [Thread.interrupted], so the thread is
     * left clean.
     */
    private fun interruptingRunner(fromCall: Int): TimedGuestRunner {
        val calls = AtomicInteger()
        return TimedGuestRunner { _, task ->
            if (calls.incrementAndGet() >= fromCall) Thread.currentThread().interrupt()
            try {
                task.call()
            } finally {
                Thread.interrupted()
            }
        }
    }

    /**
     * The warp ABI, plus a function that runs [body]: as the module's `(start)` if [atStart], and
     * otherwise called by `warp_run`. The module declares what the bodies need: two array types, a
     * table, a shared memory of 1 to 2 pages, a tag, and one passive element and data segment.
     */
    private fun kernel(body: ByteArray, atStart: Boolean): ByteArray {
        val run = if (atStart) wasm(0x42, 0x00) else wasm(0x10, 0x02, 0x42, 0x00)
        val code = wasm(0x03) + listOf(wasm(0x41, 0x00), run, body)
            .map { wasm(0x00) + it + wasm(0x0b) }
            .fold(ByteArray(0)) { section, function -> section + wasm(function.size) + function }
        check(code.size < 0x80) { "sizes are written as one LEB128 byte" }
        return wasm(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00) +
            // types: func()->(), array (mut i32), array (mut i8), func(i32)->()
            wasm(0x01, 0x19, 0x06, 0x60, 0x00, 0x00, 0x5e, 0x7f, 0x01, 0x5e, 0x78, 0x01, 0x60, 0x01, 0x7f, 0x00) +
            // and the ABI's (i32)->i32, (i32, i32)->i64
            wasm(0x60, 0x01, 0x7f, 0x01, 0x7f, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e) +
            wasm(0x03, 0x04, 0x03, 0x04, 0x05, 0x00) + // warp_alloc, warp_run, the body
            wasm(0x04, 0x05, 0x01, 0x70, 0x01, 0x01, 0x10) + // funcref table 1 16
            wasm(0x05, 0x04, 0x01, 0x03, 0x01, 0x02) + // memory 1 2 shared
            wasm(0x0d, 0x03, 0x01, 0x00, 0x03) + // tag of type 3
            abiExports +
            (if (atStart) wasm(0x08, 0x01, 0x02) else ByteArray(0)) +
            wasm(0x09, 0x05, 0x01, 0x01, 0x00, 0x01, 0x00) + // passive element segment
            wasm(0x0c, 0x01, 0x01) + // data count
            wasm(0x0a, code.size) + code +
            wasm(0x0b, 0x05, 0x01, 0x01, 0x02, 0x41, 0x42) // passive data segment
    }

    /**
     * The warp ABI, plus a loop that links 200,000 structs into one list held by a global. The loop is
     * in the `(start)` function if [builtByStart], and otherwise in `warp_run`.
     */
    private fun deepListModule(builtByStart: Boolean): ByteArray {
        // i32 counter = 200,000; loop: global = struct.new(global); repeat while --counter != 0
        fun buildList(counter: Int) = wasm(0x41, 0xc0, 0x9a, 0x0c, 0x21, counter, 0x03, 0x40) +
            wasm(0x23, 0x00, 0xfb, 0x00, 0x03, 0x24, 0x00) +
            wasm(0x20, counter, 0x41, 0x01, 0x6b, 0x22, counter, 0x0d, 0x00, 0x0b)

        fun function(vararg parts: ByteArray): ByteArray {
            val body = parts.reduce(ByteArray::plus) + wasm(0x0b)
            return wasm(body.size) + body
        }

        val oneI32Local = wasm(0x01, 0x01, 0x7f)
        val returnZero = wasm(0x42, 0x00)
        val code = wasm(0x03) + function(wasm(0x00, 0x41, 0x00)) + if (builtByStart) {
            function(oneI32Local, returnZero) + function(oneI32Local, buildList(counter = 0))
        } else {
            function(oneI32Local, buildList(counter = 2), returnZero) + function(oneI32Local)
        }
        return wasm(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00) +
            // types: (i32)->i32, (i32, i32)->i64, ()->(), struct (mut (ref null 3))
            wasm(0x01, 0x14, 0x04, 0x60, 0x01, 0x7f, 0x01, 0x7f, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e) +
            wasm(0x60, 0x00, 0x00, 0x5f, 0x01, 0x63, 0x03, 0x01) +
            wasm(0x03, 0x04, 0x03, 0x00, 0x01, 0x02) + // warp_alloc, warp_run, the start function
            wasm(0x05, 0x04, 0x01, 0x01, 0x01, 0x01) + // memory 1 1
            wasm(0x06, 0x07, 0x01, 0x63, 0x03, 0x01, 0xd0, 0x03, 0x0b) + // mut (ref null 3) = ref.null 3
            abiExports +
            (if (builtByStart) wasm(0x08, 0x01, 0x02) else ByteArray(0)) +
            wasm(0x0a, code.size) + code
    }

    /**
     * [length] function types, each a subtype of the one before, and a global of the first type that
     * is initialised with a null of the last, so the two have to be compared.
     */
    private fun supertypeChainModule(length: Int): ByteArray {
        val types = ByteArrayOutputStream().apply {
            write(unsignedLeb(length))
            write(wasm(0x50, 0x00, 0x60, 0x00, 0x00)) // sub, no supertype, func()->()
            for (supertype in 0 until length - 1) {
                write(wasm(0x50, 0x01) + unsignedLeb(supertype) + wasm(0x60, 0x00, 0x00))
            }
        }.toByteArray()
        val last = unsignedLeb(length - 1)
        check(last.last() < 0x40) { "a heap type is signed, and this index would read as negative" }
        val globals = wasm(0x01, 0x63, 0x00, 0x00, 0xd0) + last + wasm(0x0b)
        return wasm(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00) +
            wasm(0x01) + unsignedLeb(types.size) + types +
            wasm(0x06) + unsignedLeb(globals.size) + globals
    }

    private fun unsignedLeb(value: Int): ByteArray {
        val groups = generateSequence(value) { (it ushr 7).takeIf { rest -> rest != 0 } }.map { it and 0x7f }.toList()
        return ByteArray(groups.size) { i -> (if (i < groups.lastIndex) groups[i] or 0x80 else groups[i]).toByte() }
    }

    /** Coroutines copy an exception that crosses a dispatcher and make the original its cause. */
    private fun Throwable.rootCause(): Throwable = generateSequence(this) { it.cause }.last()

    private fun wasm(vararg ints: Int): ByteArray = ByteArray(ints.size) { ints[it].toByte() }

    /** The export section of the warp ABI: memory 0, function 0 as `warp_alloc`, function 1 as `warp_run`. */
    private val abiExports: ByteArray
        get() = wasm(0x07, 0x22, 0x03) +
            wasm(0x06) + "memory".encodeToByteArray() + wasm(0x02, 0x00) +
            wasm(0x0a) + "warp_alloc".encodeToByteArray() + wasm(0x00, 0x00) +
            wasm(0x08) + "warp_run".encodeToByteArray() + wasm(0x00, 0x01)

    private companion object {
        /**
         * For a guest whose own failure is under test. Building the 200,000-item list took about a second
         * on a CI runner, and the default budget of 1 s turned that into a timeout.
         */
        val ampleTime = WasmSandboxConfig(executionTimeout = TEST_WEDGE_BACKSTOP)

        /** Far below what 30,000 nested calls need, and enough for everything else a parse does. */
        const val SMALL_STACK_BYTES = 256L * 1024
    }
}
