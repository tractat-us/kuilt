package us.tractat.kuilt.warp

import com.dylibso.chicory.runtime.ChicoryInterruptedException
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.warp.test.WasmKernelFixtures
import java.util.concurrent.RejectedExecutionException
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What [ChicoryWasmRuntime.load] makes final and what it leaves to be retried (#4600).
 *
 * A [WasmException] fails the task on every peer for good, and anything else is retried. So a
 * failure the module caused has to be a [WasmLoadException], whatever Chicory threw, and a failure
 * this process caused must not be one.
 *
 * Each `(start)` body here makes Chicory 1.7.5 throw something that is not its own `ChicoryException`.
 * Some use proposals the other engines do not parse, so they cannot be in the shared conformance suite.
 */
class ChicoryLoadContainmentTest {

    /** Asserting the cause proves the body really threw it: a missing ABI export is also a load failure. */
    @Test
    fun everythingAStartFunctionThrowsIsALoadFailure() {
        val bodies = listOf<Pair<KClass<out Throwable>, ByteArray>>(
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
        ChicoryWasmRuntime().use { runtime ->
            val checks = bodies.map { (thrown, body) ->
                {
                    val failure = assertFailsWith<WasmLoadException>("$thrown") { runtime.load(moduleStarting(body)) }
                    assertEquals<KClass<*>?>(thrown, failure.cause?.let { it::class })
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

    /**
     * Closing the runtime interrupts the guest thread, which can be inside a good module's `(start)`.
     * The runner sets the interrupt before the build rather than racing a real `close`. It reads the
     * flag back with [Thread.interrupted], so the test's own thread is left clean.
     */
    @Test
    fun anInterruptedStartFunctionDoesNotFailTheModuleForGood() {
        val interrupting = TimedGuestRunner { _, task ->
            Thread.currentThread().interrupt()
            try {
                task.call()
            } finally {
                Thread.interrupted()
            }
        }
        ChicoryWasmRuntime(timedRunner = interrupting).use { runtime ->
            assertFailsWith<ChicoryInterruptedException> { runtime.load(WasmKernelFixtures.START_CPU_BOMB) }
        }
    }

    /**
     * A module whose only function has [body] and is its `(start)`. It declares what the bodies
     * need: two array types, a table, a memory of 1 to 2 pages, a tag, and one passive element and
     * data segment. It exports nothing.
     */
    private fun moduleStarting(body: ByteArray): ByteArray {
        val function = wasm(0x00) + body + wasm(0x0b)
        val code = wasm(0x01, function.size) + function
        check(code.size < 0x80) { "sizes are written as one LEB128 byte" }
        return wasm(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00) +
            // types: func()->(), array (mut i32), array (mut i8), func(i32)->()
            wasm(0x01, 0x0e, 0x04, 0x60, 0x00, 0x00, 0x5e, 0x7f, 0x01, 0x5e, 0x78, 0x01, 0x60, 0x01, 0x7f, 0x00) +
            wasm(0x03, 0x02, 0x01, 0x00) + // one function of type 0
            wasm(0x04, 0x05, 0x01, 0x70, 0x01, 0x01, 0x10) + // funcref table 1 16
            wasm(0x05, 0x04, 0x01, 0x01, 0x01, 0x02) + // memory 1 2
            wasm(0x0d, 0x03, 0x01, 0x00, 0x03) + // tag of type 3
            wasm(0x08, 0x01, 0x00) + // start: function 0
            wasm(0x09, 0x05, 0x01, 0x01, 0x00, 0x01, 0x00) + // passive element segment
            wasm(0x0c, 0x01, 0x01) + // data count
            wasm(0x0a, code.size) + code +
            wasm(0x0b, 0x05, 0x01, 0x01, 0x02, 0x41, 0x42) // passive data segment
    }

    private fun wasm(vararg ints: Int): ByteArray = ByteArray(ints.size) { ints[it].toByte() }
}
