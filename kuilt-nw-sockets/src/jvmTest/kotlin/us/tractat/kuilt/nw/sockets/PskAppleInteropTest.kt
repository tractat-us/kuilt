package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import us.tractat.kuilt.nw.NwPskMaterial
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [PskSockets] against Apple's real Network.framework: `RealNwApi`, the binding an iPhone runs, inside
 * `libkuilt.dylib`, over loopback. Each side proves only that the other accepts it, which two copies of
 * [PskSockets] agreeing with each other cannot show.
 *
 * Loopback on one Mac: this says nothing about a phone, a real network, or Bonjour. Skipped off macOS,
 * so CI runs it only in the nightly Apple workflow.
 */
class PskAppleInteropTest {
    private val key = keyFor("swatch-oyster-42")

    /** Large enough to cross many TLS records and many reads. */
    private val up = Random(1).nextBytes(400_000)
    private val down = Random(2).nextBytes(400_001)

    private suspend fun exchange(link: PskSocketLink, apple: Apple) = coroutineScope {
        val connection = apple.opened.receive()
        launch { link.send(up) }
        launch { apple.send(connection, down) }
        val atLink = async { link.receiveExactly(down.size) }
        val atApple = async { apple.receiveExactly(up.size) }
        assertContentEquals(down, atLink.await())
        assertContentEquals(up, atApple.await())
        connection
    }

    @Test
    fun weDialNetworkFramework() = onLoopback {
        Apple(key, dials = false).use { apple ->
            val link = sockets(key).dial(apple.listen())
            exchange(link, apple)
            link.close()
            apple.closed.receive()
        }
    }

    @Test
    fun networkFrameworkDialsUs() = onLoopback {
        val host = host(sockets(key))
        Apple(key, dials = true).use { apple ->
            apple.dial(host.address)
            val link = host.accepted.receive()
            exchange(link, apple)
            link.close()
            apple.closed.receive()
        }
        host.stop()
    }

    /** What the layer above sees when an iPhone drops a link: an end, not a failure. */
    @Test
    fun networkFrameworkHangingUpEndsTheLinkCleanly() = onLoopback {
        Apple(key, dials = false).use { apple ->
            val link = sockets(key).dial(apple.listen())
            val connection = exchange(link, apple)
            apple.hangUp(connection)
            assertNull(link.receive())
        }
    }

    @Test
    fun networkFrameworkRefusesOurWrongKey() = onLoopback {
        val intruder = NwPskMaterial(psk = keyFor("another room").psk, identity = key.identity)
        Apple(key, dials = false).use { apple ->
            val address = apple.listen()
            val failure = assertFailsWith<PskSocketException> { sockets(intruder).dial(address) }
            assertAll(
                { assertTrue("the peer refused it" in failure.message.orEmpty(), failure.allMessages()) },
                { assertTrue(apple.opened.tryReceive().isFailure) },
            )
            sockets(key).dial(address).close() // the same listener takes the right key
        }
    }

    @Test
    fun weRefuseNetworkFrameworksWrongKey() = onLoopback {
        val host = host(sockets(key))
        Apple(NwPskMaterial(psk = keyFor("another room").psk, identity = key.identity), dials = true).use { apple ->
            apple.dial(host.address)
            val refusal = host.refused.receive()
            assertAll(
                { assertEquals("handshake failed, refused here: bad_record_mac", refusal.message) },
                { assertTrue(host.accepted.tryReceive().isFailure) },
            )
        }
        host.stop()
    }
}
