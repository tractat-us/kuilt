package us.tractat.kuilt.conformance.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the guide's `RpcConnection` does for a far end that has stopped reading. Neither suite can hold a send there, so this is a test of its own. */
@OptIn(ExperimentalCoroutinesApi::class)
class RpcAbortTest {
    @Test
    fun `abort ends a send that waits for a far end that has stopped reading`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val server = RpcServer("office")
        val link = RpcConnection(server.connect())
        server.accept() // and never reads

        var failure: Throwable? = null
        val sender = launch {
            try {
                while (true) link.send(byteArrayOf(1))
            } catch (e: Throwable) {
                failure = e
            }
        }
        runCurrent()
        assertTrue(sender.isActive, "the rig has to leave a send waiting")

        link.abort()
        runCurrent()

        val thrown = failure
        sender.cancel()
        assertNotNull(thrown, "the send still waits after abort")
        assertFalse(thrown is CancellationException, "a live caller got a cancellation: $thrown")
    }

    @Test
    fun `abort ends the incoming flow of both ends`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val server = RpcServer("office")
        val near = RpcConnection(server.connect())
        val far = RpcConnection(server.accept())

        val ended = listOf(near, far).map { reading(it) }
        near.abort()
        runCurrent()

        assertTrue(ended.all { it() }, "near and far have to end without an exception: ${ended.map { it() }}")
    }

    /** Reads [link], and says whether its flow has ended in good order. */
    private fun TestScope.reading(link: Connection): () -> Boolean {
        var ended = false
        backgroundScope.launch {
            link.incoming.toList()
            ended = true
        }
        runCurrent()
        assertFalse(ended, "the rig has to be reading")
        return { ended }
    }
}
