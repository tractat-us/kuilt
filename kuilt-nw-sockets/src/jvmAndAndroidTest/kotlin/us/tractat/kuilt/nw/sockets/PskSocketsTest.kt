package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: one test uses a link from several threads at once, over real sockets
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import us.tractat.kuilt.nw.NwPskMaterial
import us.tractat.kuilt.test.assertAll
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * [PskSockets] against itself over real loopback sockets. This says nothing about Network.framework;
 * the JVM's `PskAppleInteropTest` does. [onLoopback] also fails any test here that leaves a socket open.
 */
class PskSocketsTest {
    private val key = keyFor("swatch-oyster-42")

    /** The refusal tests pair with this: the same rig, and the same keys on both sides, connects. */
    private suspend fun Loopback.assertConnects(host: Host, sockets: PskSockets = sockets(key)) {
        val dialled = sockets.dial(host.address)
        val accepted = host.accepted.receive()
        dialled.send("ping".encodeToByteArray())
        assertEquals("ping", accepted.receiveExactly(4).decodeToString())
        dialled.close()
        accepted.close()
    }

    // ── carrying bytes ───────────────────────────────────────────────────────

    /** On several threads, since sending and receiving share one TLS session. */
    @Test
    fun largePayloadsCrossBothWaysAtOnce() = onLoopback {
        val host = host(sockets(key))
        val dialled = sockets(key).dial(host.address)
        val accepted = host.accepted.receive()
        val up = Random(1).nextBytes(3_000_000)
        val down = Random(2).nextBytes(3_000_001)

        withContext(Dispatchers.Default) {
            launch { dialled.send(up) }
            launch { accepted.send(down) }
            val (gotUp, gotDown) = awaitAll(
                async { accepted.receiveExactly(up.size) },
                async { dialled.receiveExactly(down.size) },
            )
            assertAll(
                { assertContentEquals(up, gotUp) },
                { assertContentEquals(down, gotDown) },
            )
        }
        dialled.close()
        accepted.close()
        host.stop()
    }

    /** BouncyCastle zeroes the key array it is given, so a shared one would break the second handshake. */
    @Test
    fun oneKeyServesManyLinks() = onLoopback {
        val host = host(sockets(key))
        val dialler = sockets(key)
        repeat(3) { assertConnects(host, dialler) }
        host.stop()
    }

    @Test
    fun acceptedLinksOutliveTheServeCall() = onLoopback {
        val host = host(sockets(key))
        val dialled = sockets(key).dial(host.address)
        val accepted = host.accepted.receive()
        host.stop()

        accepted.send("still here".encodeToByteArray())
        assertEquals("still here", dialled.receiveExactly(10).decodeToString())
        dialled.close()
        accepted.close()
    }

    @Test
    fun aHandlerThatThrowsEndsServingAndItsLinkIsClosed() = onLoopback {
        val server = boundServer()
        val address = server.localAddress as InetSocketAddress
        coroutineScope {
            val dialling = async { sockets(key).dial(address) }
            val failure = assertFailsWith<IllegalStateException> {
                sockets(key).serve(server, onAccepted = { error("no room") }, onRefused = {})
            }
            assertEquals("no room", failure.message)
            assertFailsWith<PskSocketException> { dialling.await().receive() }
        }
        assertFalse(server.isOpen)
    }

    // ── refusing ─────────────────────────────────────────────────────────────

    private suspend fun Loopback.assertRefused(intruder: NwPskMaterial, alert: String) {
        val host = host(sockets(key))
        val atDialler = assertFailsWith<PskSocketException> { sockets(intruder).dial(host.address) }
        val atHost = host.refused.receive()
        val said = (atDialler.allMessages() + atHost.allMessages()).lowercase()
        val secrets = listOf(key, intruder).flatMap { listOf(it.psk.toHexString(), it.psk.contentToString(), it.identity.decodeToString()) }
        assertAll(
            { assertTrue("the peer refused it: $alert" in atDialler.message.orEmpty(), atDialler.allMessages()) },
            { assertTrue("refused here: $alert" in atHost.message.orEmpty(), atHost.allMessages()) },
            { assertTrue(host.accepted.tryReceive().isFailure, "a refused peer must not become a link") },
            { assertTrue(secrets.none { it in said }, "a failure printed key material: $said") },
        )
        assertConnects(host)
        host.stop()
    }

    @Test
    fun aWrongKeyUnderTheRightIdentityIsRefusedOnBothSides() = onLoopback {
        assertRefused(NwPskMaterial(psk = keyFor("another room").psk, identity = key.identity), "bad_record_mac")
    }

    @Test
    fun anUnknownIdentityIsRefusedOnBothSides() = onLoopback {
        assertRefused(NwPskMaterial(psk = key.psk, identity = keyFor("another room").identity), "unknown_psk_identity")
    }

    // ── peers that do not behave ─────────────────────────────────────────────

    @Test
    fun silentAndGarbledPeersDelayNobodyElse() = onLoopback {
        val host = host(sockets(key, handshakeTimeout = 20.seconds))
        val silent = List(5) { rawConnection(host.address) }
        val garbled = rawConnection(host.address).also { it.writeFully("GET / HTTP/1.1\r\n\r\n".encodeToByteArray()) }

        // Well inside the 20 s the silent ones still have.
        // The garbled one may be refused after the good one is in: each proves itself on its own.
        val refused = withTimeout(10.seconds) {
            assertConnects(host)
            host.refused.receive()
        }

        assertAll(
            { assertTrue(silent.all { it.isOpen }) },
            { assertTrue("refused here" in refused.message.orEmpty(), "the garbled one: ${refused.allMessages()}") },
            { assertNull(host.refused.tryReceive().getOrNull(), "the silent ones are still being waited for") },
        )
        assertTrue(garbled.isHungUpOn())
        host.stop()
        assertTrue(silent.all { it.isHungUpOn() }, "stopping must hang up on peers in mid-handshake")
        (silent + garbled).forEach { it.close() }
    }

    @Test
    fun aPeerThatNeverSpeaksIsHungUpOnInTime() = onLoopback {
        val host = host(sockets(key, handshakeTimeout = 300.milliseconds))
        val silent = rawConnection(host.address)
        assertTrue(silent.isHungUpOn())
        assertTrue("no TLS handshake within" in host.refused.receive().message.orEmpty())
        silent.close()
        host.stop()
    }

    @Test
    fun diallingAHostThatNeverSpeaksGivesUpInTime() = onLoopback {
        val mute = boundServer()
        val address = mute.localAddress as InetSocketAddress
        val failure = assertFailsWith<PskSocketException> { sockets(key, handshakeTimeout = 300.milliseconds).dial(address) }
        assertTrue("no TLS handshake within" in failure.message.orEmpty(), failure.allMessages())
        val fromDialler = mute.acceptSocket()
        assertTrue(fromDialler.isHungUpOn())
        fromDialler.close()
        mute.closeQuietly()
    }

    @Test
    fun diallingAPortNobodyListensOnFails() = onLoopback {
        val gone = boundServer()
        val address = gone.localAddress as InetSocketAddress
        gone.close()
        assertFailsWith<PskSocketException> { sockets(key).dial(address) }
    }

    /** Java closes the socket first and gives the reason second, and the closing must not become the reason. */
    @Test
    fun aDialThatFailsAtOnceSaysWhy() = onLoopback {
        val linkLocal = InetAddress.getByName("fe80::1").address
        val noSuchInterface = InetSocketAddress(Inet6Address.getByAddress(null, linkLocal, 9_998), 9)
        val failure = assertFailsWith<PskSocketException> { sockets(key).dial(noSuchInterface) }
        assertFalse("ClosedChannelException" in failure.allMessages(), failure.allMessages())
    }

    // ── cancelling ───────────────────────────────────────────────────────────

    @Test
    fun cancellingADialInMidHandshakeClosesItsSocket() = onLoopback {
        val mute = boundServer()
        coroutineScope {
            val dialling = launch { sockets(key).dial(mute.localAddress as InetSocketAddress) }
            val fromDialler = mute.acceptSocket()
            // The client's hello has arrived, so the dial is past connecting and waiting for an answer.
            assertTrue(fromDialler.read(ByteArray(1024)) > 0)
            assertTrue(dialling.isActive)
            dialling.cancel()
            dialling.join()
            assertTrue(fromDialler.isHungUpOn())
            fromDialler.close()
        }
        mute.closeQuietly()
    }

    /** Cancels at many moments, since a socket could be dropped between any two steps of a handshake. */
    @Test
    fun cancellingADialAtAnyMomentLeavesNoSocket() = onLoopback {
        val host = host(sockets(key))
        var cancelled = 0
        repeat(60) { step ->
            coroutineScope {
                val dialling = async(start = CoroutineStart.UNDISPATCHED) { sockets(key).dial(host.address) }
                val start = TimeSource.Monotonic.markNow()
                while (start.elapsedNow() < (step * 50).microseconds) yield()
                dialling.cancel()
                dialling.join()
                if (dialling.isCancelled) cancelled++ else dialling.await().close()
            }
        }
        assertTrue(cancelled >= 3, "only $cancelled of 60 dials were cut short, so this tested almost nothing")
        host.stop()
        while (true) (host.accepted.tryReceive().getOrNull() ?: break).close()
    }

    @Test
    fun cancellingAReceiveClosesTheLinkAndThePeerSeesACut() = onLoopback {
        val host = host(sockets(key))
        val dialled = sockets(key).dial(host.address)
        val accepted = host.accepted.receive()
        coroutineScope {
            val receiving = launch(start = CoroutineStart.UNDISPATCHED) { dialled.receive() }
            assertTrue(receiving.isActive)
            receiving.cancel()
        }
        assertFalse(dialled.isOpen)
        val failure = assertFailsWith<PskSocketException> { accepted.receive() }
        assertAll(
            { assertTrue("without a TLS goodbye" in failure.message.orEmpty(), failure.allMessages()) },
            { assertFalse(accepted.isOpen, "a link that failed holds no socket") },
        )
        assertFailsWith<PskSocketException> { accepted.send(byteArrayOf(1)) }
        host.stop()
    }

    // ── closing ──────────────────────────────────────────────────────────────

    @Test
    fun closingDeliversWhatWasSentAndThenEndsBothSides() = onLoopback {
        val host = host(sockets(key))
        val dialled = sockets(key).dial(host.address)
        val accepted = host.accepted.receive()
        val last = Random(3).nextBytes(200_000)
        coroutineScope {
            launch {
                dialled.send(last)
                dialled.close()
            }
            assertContentEquals(last, accepted.receiveExactly(last.size))
        }
        assertFalse(dialled.isOpen)
        assertNull(accepted.receive(), "a goodbye is an end, not a failure")
        assertFalse(accepted.isOpen)
        assertNull(dialled.receive())
        accepted.close()
        host.stop()
    }

    /** A far end that is paced sends a report for what it reads, so it still sends after our goodbye (#4784). */
    @Test
    fun aPeerThatStillSendsReadsAllOfAClosedLinkAndThenACleanEnd() = onLoopback {
        for (isReceiving in listOf(false, true)) {
            val host = host(sockets(key))
            val dialled = sockets(key).dial(host.address)
            val accepted = host.accepted.receive()
            val last = Random(4).nextBytes(200_000)
            coroutineScope {
                val receiving = if (isReceiving) async(start = CoroutineStart.UNDISPATCHED) { dialled.receive() } else null
                dialled.send(last)
                dialled.close()
                assertNull(receiving?.await())
            }
            repeat(5) {
                accepted.send(ByteArray(1_000))
                delay(20.milliseconds) // for a reset to arrive, if there is one
            }
            assertContentEquals(last, accepted.receiveExactly(last.size), "isReceiving=$isReceiving")
            assertNull(accepted.receive(), "a goodbye is an end, not a failure")
            host.stop()
        }
    }

    @Test
    fun closingEndsAReceiveInProgressWithoutAnError() = onLoopback {
        val host = host(sockets(key))
        val dialled = sockets(key).dial(host.address)
        val accepted = host.accepted.receive()
        coroutineScope {
            val receiving = async(start = CoroutineStart.UNDISPATCHED) { dialled.receive() }
            assertTrue(receiving.isActive)
            dialled.close()
            assertNull(receiving.await())
        }
        accepted.close()
        host.stop()
    }

    /** The half-open case: the peer's socket is there but nothing reads it, so the goodbye cannot get out. */
    @Test
    fun closingIsBoundedWhenThePeerHasStoppedReading() = onLoopback {
        val host = host(sockets(key))
        val dialled = sockets(key, closeTimeout = 300.milliseconds).dial(host.address)
        val accepted = host.accepted.receive()
        coroutineScope {
            val sending = async { runCatchingSocketFailure { dialled.send(ByteArray(64 * 1024 * 1024)) } }
            delay(500.milliseconds)
            assertTrue(sending.isActive, "the send must still be waiting for the peer, or this tests nothing")
            val start = TimeSource.Monotonic.markNow()
            dialled.close()
            val took = start.elapsedNow()
            val failure = sending.await()
            assertAll(
                { assertTrue(took >= 300.milliseconds, "the goodbye was waited for: $took") },
                { assertTrue(took < 10.seconds, "and then given up on: $took") },
                { assertFalse(dialled.isOpen) },
                { assertTrue(failure != null, "the send cut short must say so") },
            )
        }
        accepted.close()
        host.stop()
    }

    private suspend fun runCatchingSocketFailure(block: suspend () -> Unit): PskSocketException? = try {
        block()
        null
    } catch (failure: PskSocketException) {
        failure
    }
}
