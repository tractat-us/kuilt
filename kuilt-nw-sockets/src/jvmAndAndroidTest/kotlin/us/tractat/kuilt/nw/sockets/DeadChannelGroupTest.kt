package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: one test shuts the group down on one thread while another listens on it
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.nw.NwListenerState
import us.tractat.kuilt.test.assertAll
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.channels.AsynchronousChannelGroup
import java.nio.channels.AsynchronousServerSocketChannel
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val FAILED = NwListenerState.Failed(domain = 0, code = 0)

/**
 * What becomes of sockets whose channel group is shut down under them. Java then throws an unchecked exception from
 * the call that starts an operation, or accepts the operation and never finishes it. Either must look like any other
 * closed socket. [onLoopback]'s own group, which outlives the test, plays the other side.
 */
class DeadChannelGroupTest {
    private val key = keyFor("swatch-oyster-42")

    /** Runs [body] with a group of its own to kill, and a scope for its victims. No exception may escape from there. */
    private suspend fun Loopback.withDoomedGroup(body: suspend CoroutineScope.(AsynchronousChannelGroup) -> Unit) {
        val doomed = AsynchronousChannelGroup.withFixedThreadPool(1, daemons)
        val escaped = ConcurrentLinkedQueue<Throwable>()
        val context = scope.coroutineContext + SupervisorJob(scope.coroutineContext.job)
        val owner = CoroutineScope(context + CoroutineExceptionHandler { _, failure -> escaped += failure })
        try {
            owner.body(doomed)
        } finally {
            owner.coroutineContext.job.cancelAndJoin()
            doomed.shutdownNow()
        }
        assertEquals(emptyList(), escaped.toList(), "nobody caught these")
    }

    /** Closes everything in the group and waits for its threads, after which starting any operation throws. */
    private fun AsynchronousChannelGroup.die() {
        shutdownNow()
        assertTrue(awaitTermination(10, TimeUnit.SECONDS))
    }

    private fun CoroutineScope.socketsIn(group: AsynchronousChannelGroup) = PskSockets(key, group, SecureRandom(), scope = this)

    private fun listenerIn(group: AsynchronousChannelGroup, scope: CoroutineScope) =
        SocketNwApi(scope.socketsIn(group), InMemoryNetwork(), InetAddress.getLoopbackAddress(), scope)

    private suspend fun SocketNwApi.howItEnds(): Pair<NwListenerState, String?> {
        withTimeoutOrNull(5.seconds) { listenerState.first { it != NwListenerState.Starting && it != NwListenerState.Ready } }
        return listenerState.value to advertisedName.value
    }

    // ── a listener ───────────────────────────────────────────────────────────

    @Test
    fun aPortThatDiesBeforeItsFirstAcceptIsAFailedListener() = onLoopback {
        withDoomedGroup { doomed ->
            val api = listenerIn(doomed, scope = this)
            api.startListening("host", SERVICE_TYPE) // what it launched runs only once this thread suspends
            assertEquals(NwListenerState.Starting, api.listenerState.value)
            doomed.die()
            assertEquals(FAILED to null, api.howItEnds())
            api.close()
        }
    }

    @Test
    fun listeningOnADeadGroupIsAFailedListener() = onLoopback {
        withDoomedGroup { doomed ->
            val api = listenerIn(doomed, scope = this)
            doomed.die()
            api.startListening("host", SERVICE_TYPE)
            assertEquals(FAILED to null, api.howItEnds())
            api.close()
        }
    }

    /** Many moments, since Java answers an accept differently at each, and at about one in a hundred of them not at all. */
    @Test
    fun aGroupThatDiesAtAnyMomentIsAFailedListener() = onLoopback {
        withContext(Dispatchers.Default) {
            repeat(1_000) { round ->
                withDoomedGroup { doomed ->
                    val api = listenerIn(doomed, scope = this + Dispatchers.Default)
                    val pause = Random(round).nextLong(300_000)
                    val killing = launch(Dispatchers.Default) {
                        LockSupport.parkNanos(pause)
                        doomed.shutdownNow()
                    }
                    api.startListening("host", SERVICE_TYPE)
                    assertEquals(FAILED to null, api.howItEnds(), "round $round")
                    killing.join()
                    api.close()
                }
            }
        }
    }

    /** `shutdown` leaves the port open, yet every connection it takes from then on is dropped. That is a dead port. */
    @Test
    fun servingEndsOnceItsGroupTakesNoMoreConnections() = onLoopback {
        withDoomedGroup { doomed ->
            val host = Host(serverIn(doomed), socketsIn(doomed), scope = this)
            doomed.shutdown()
            val guest = rawConnection(host.address)
            assertNotNull(withTimeoutOrNull(5.seconds) { host.serving.join() }, "still serving a port that takes nobody")
            assertFalse(host.serving.isCancelled)
            guest.close()
        }
    }

    /** Closing the last socket of such a group finishes it, and Java then throws from that very close. */
    @Test
    fun stoppingOnAGroupThatIsShuttingDownThrowsNothing() = onLoopback {
        repeat(20) {
            withDoomedGroup { doomed ->
                val host = Host(serverIn(doomed), socketsIn(doomed), scope = this)
                doomed.shutdown()
                host.stop()
            }
        }
    }

    // ── links ────────────────────────────────────────────────────────────────

    @Test
    fun diallingFromADeadGroupFailsLikeAnyOtherDial() = onLoopback {
        withDoomedGroup { doomed ->
            doomed.die()
            assertFailsWith<PskSocketException> { socketsIn(doomed).dial(InetSocketAddress(InetAddress.getLoopbackAddress(), 9)) }
        }
    }

    @Test
    fun aLinkWhoseGroupDiedIsABrokenLink() = onLoopback {
        val host = host(sockets(key))
        withDoomedGroup { doomed ->
            val link = socketsIn(doomed).dial(host.address)
            doomed.die()
            val sending = assertFailsWith<PskSocketException> { link.send(byteArrayOf(1)) }
            assertAll(
                { assertTrue("channel group" in sending.message.orEmpty(), sending.allMessages()) },
                { assertFalse(link.isOpen) },
            )
            assertFailsWith<PskSocketException> { link.receive() }
            link.close()
        }
        host.accepted.receive().close()
        host.stop()
    }

    // ── cancelling ───────────────────────────────────────────────────────────

    /** The dead group's failure must not replace the cancellation of whoever was going to wait. */
    @Test
    fun acceptingOnADeadGroupWhenAlreadyCancelledIsCancelled() = onLoopback {
        withDoomedGroup { doomed ->
            val server = serverIn(doomed)
            doomed.die()
            val outcome = CompletableDeferred<Throwable?>()
            launch(start = CoroutineStart.UNDISPATCHED) {
                cancel()
                try {
                    server.acceptSocket()
                    outcome.complete(null)
                } catch (failure: Throwable) {
                    outcome.complete(failure)
                }
            }.join()
            assertIs<CancellationException>(outcome.await())
        }
    }

    private fun serverIn(group: AsynchronousChannelGroup): AsynchronousServerSocketChannel =
        AsynchronousServerSocketChannel.open(group).bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
}
