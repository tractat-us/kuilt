package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: one test counts places from several threads at once
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.test.assertAll
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The limit on connections that have proved nothing yet: the counting alone, then over real sockets. */
class HandshakeLimitTest {
    private val key = keyFor(ROOM_KEY)

    private fun address(last: Int): InetAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, last.toByte()))

    @Test
    fun oneAddressCannotUseEveryPlace() {
        val places = UnfinishedHandshakes(HandshakeLimit(total = 5, perAddress = 2))
        val greedy = List(10) { places.begin(address(1)) }
        assertAll(
            { assertEquals(2, greedy.count { it }) },
            { assertTrue(places.begin(address(2)), "somebody else must still get in") },
        )
    }

    @Test
    fun manyAddressesTogetherAreLimitedToo() {
        val places = UnfinishedHandshakes(HandshakeLimit(total = 5, perAddress = 2))
        assertEquals(5, (1..10).count { places.begin(address(it)) })
        places.end(address(3))
        assertAll(
            { assertTrue(places.begin(address(20)), "a place given back can be taken again") },
            { assertFalse(places.begin(address(21))) },
        )
    }

    @Test
    fun aLimitThatOneAddressCouldUseUpIsRefused() {
        assertFailsWith<IllegalArgumentException> { HandshakeLimit(total = 4, perAddress = 4) }
        HandshakeLimit(total = 4, perAddress = 3)
    }

    @Test
    fun placesAreCountedRightFromSeveralThreads() = onLoopback {
        val limit = HandshakeLimit(total = 7, perAddress = 3)
        val places = UnfinishedHandshakes(limit)
        val held = AtomicInteger()
        val most = AtomicInteger()
        val taken = AtomicInteger()
        withContext(Dispatchers.Default) {
            repeat(8) { worker ->
                launch {
                    repeat(20_000) {
                        val from = address(worker % 4)
                        if (places.begin(from)) {
                            taken.incrementAndGet()
                            most.accumulateAndGet(held.incrementAndGet(), ::maxOf)
                            held.decrementAndGet()
                            places.end(from)
                        }
                    }
                }
            }
        }
        assertAll(
            { assertTrue(taken.get() > 0) },
            { assertTrue(most.get() <= limit.total, "at most ${limit.total} at once, saw ${most.get()}") },
            { assertEquals(limit.total, (10..30).count { places.begin(address(it)) }, "every place must have come back") },
        )
    }

    @Test
    fun aConnectionOverTheLimitIsHungUpOnAndAPlaceGivenBackLetsAPeerIn() = onLoopback {
        val host = host(sockets(key, unfinishedLimit = HandshakeLimit(total = 3, perAddress = 2)))
        val silent = List(2) { rawConnection(host.address) }
        val extra = rawConnection(host.address)

        assertTrue(extra.isHungUpOn())
        assertAll(
            { assertEquals("too many unfinished handshakes", host.refused.tryReceive().getOrNull()?.message) },
            { assertTrue(silent.all { it.isOpen }) },
        )
        // Even one that holds the key: it has not had the chance to prove it.
        assertFailsWith<PskSocketException> { sockets(key).dial(host.address) }
        assertEquals("too many unfinished handshakes", host.refused.receive().message)

        silent.first().close()
        assertTrue("hung up during the handshake" in host.refused.receive().message.orEmpty())
        val dialled = sockets(key).dial(host.address)
        host.accepted.receive().close()
        dialled.close()
        (silent + extra).forEach { it.close() }
        host.stop()
    }

    /** The limit is on strangers. A room may hold many more peers than it lets in at one moment. */
    @Test
    fun finishedConnectionsTakeNoPlace() = onLoopback {
        val host = host(sockets(key, unfinishedLimit = HandshakeLimit(total = 2, perAddress = 1)))
        val links = List(6) {
            val dialled = sockets(key).dial(host.address)
            listOf(dialled, host.accepted.receive())
        }.flatten()
        assertNull(host.refused.tryReceive().getOrNull())
        links.forEach { it.close() }
        host.stop()
    }
}
