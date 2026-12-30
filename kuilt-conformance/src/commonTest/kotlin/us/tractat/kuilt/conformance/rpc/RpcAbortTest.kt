package us.tractat.kuilt.conformance.rpc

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
import kotlin.test.assertTrue

/** What an abort of the guide's `RpcConnection` does to whoever reads. `ConnectionSendConformanceSuite` has what it does to a send that waits. */
@OptIn(ExperimentalCoroutinesApi::class)
class RpcAbortTest {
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
