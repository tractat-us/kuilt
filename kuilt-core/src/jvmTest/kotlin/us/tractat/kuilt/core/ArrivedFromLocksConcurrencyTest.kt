@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: two locks taken in opposite orders need two real threads.
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [Seam.arrivedFrom] may be asked by anybody, also by one who runs under a lock of the seam it asks. A seam publishes its peers under its
 * lock, and a collector on an unconfined dispatcher runs right there. Meanwhile another thread asks too. Neither may wait for the other.
 *
 * The threads are daemons, so a deadlock fails the test and does not hang the run.
 */
class ArrivedFromLocksConcurrencyTest {
    private val bob = PeerId("bob")

    @Test
    fun aMeshAnswersACollectorOfItsPeers() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val hub = runBlocking { hubMesh(LinkMemory(PeerId("hub")), emptyList(), Dispatchers.Default, Random(1)) }
        val inPlace = AtomicInteger()
        val stop = AtomicBoolean()
        scope.launch(Dispatchers.Unconfined) {
            hub.peers.collect {
                hub.arrivedFrom(bob)
                inPlace.incrementAndGet()
            }
        }
        repeat(2) { thread(isDaemon = true, name = "asker-$it") { while (!stop.get()) hub.arrivedFrom(bob) } }
        val churn = thread(isDaemon = true, name = "churn") {
            runBlocking {
                repeat(ROUNDS) { round ->
                    val (near, far) = steppedConnectionPair(64 * 1024)
                    val dialled = scope.async { hubMesh(LinkMemory(bob), listOf(far), Dispatchers.Default, Random(round)) }
                    hub.addLink(near)
                    hub.peers.first { bob in it }
                    dialled.await().close()
                    hub.peers.first { bob !in it }
                }
            }
        }
        val deadlock = churn.endsOrDeadlocks()
        stop.set(true)
        scope.cancel()
        assertAll(
            { assertEquals(emptyList(), deadlock) },
            { assertTrue(inPlace.get() > ROUNDS, "rig: the collector ran ${inPlace.get()} times") },
        )
    }

    /** The lock is the one of the seam that a hub's link runs over. Each thread has got as far as it can before the other goes on. */
    @Test
    fun aHubAnswersOneWhoHoldsTheLockOfALinksOwnSeam() {
        val ofTheLink = ReentrantLock()
        val hub = RoomHubSeam("table", PeerId("hub"), RoomAuthorizer.AllowAll)
        val other = AtomicBoolean()
        val otherAsks = CountDownLatch(1)
        val link = object : OutboundSender {
            override suspend fun send(payload: ByteArray) = Unit

            override val arrived: Long
                get() {
                    if (Thread.currentThread().name == "other") {
                        other.set(true)
                        otherAsks.countDown()
                    }
                    return ofTheLink.withLock { 7 }
                }
        }
        runBlocking { hub.deliver(bob, Swatch(byteArrayOf(1), sender = bob), link, principal = null) }
        val answers = mutableListOf<Long?>()
        val collector = thread(isDaemon = true, name = "collector") {
            ofTheLink.withLock {
                thread(isDaemon = true, name = "other") { hub.arrivedFrom(bob) }
                otherAsks.await()
                answers += hub.arrivedFrom(bob)
            }
        }
        val deadlock = collector.endsOrDeadlocks()
        assertAll(
            { assertEquals(emptyList(), deadlock) },
            { assertTrue(other.get(), "rig: the other thread was asking") },
            { assertEquals(listOf<Long?>(7), answers.toList()) },
        )
    }

    /** Waits for this thread to end. What the deadlocked threads wait for, or nothing. */
    private fun Thread.endsOrDeadlocks(): List<String> {
        val beans = ManagementFactory.getThreadMXBean()
        val until = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        while (isAlive) {
            beans.findDeadlockedThreads()?.let { ids -> return beans.getThreadInfo(ids).map { "${it.threadName} waits for ${it.lockName}" } }
            if (System.nanoTime() > until) return listOf("$name has not ended, and no deadlock was found: ${stackTrace.take(10)}")
            join(50)
        }
        return emptyList()
    }

    private companion object {
        const val ROUNDS = 300
    }
}
