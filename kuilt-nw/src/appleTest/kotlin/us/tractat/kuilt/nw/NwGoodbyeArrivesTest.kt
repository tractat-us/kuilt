package us.tractat.kuilt.nw

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real Network.framework sockets on loopback, which no virtual clock can drive
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.test.assertAll
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a leaver sends before [us.tractat.kuilt.core.Seam.flush] and `close` arrives, also when the far end is slow to read it (#4908).
 *
 * The far end reports what it has read. A report that meets a closed connection is answered with a TCP reset, and with that the
 * far end's kernel throws away what it still holds. So here the reader takes one chunk off its socket each [A_CHUNK], and it has
 * most of the frames still to read when a leaver that didn't wait would have gone.
 */
class NwGoodbyeArrivesTest {
    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
        const val FRAMES = 200
        const val FRAME_BYTES = 1024
        val A_CHUNK = 200.milliseconds
        val CEILING = 20.seconds
        val FAIL_FAST = LoopbackWeaveFailFast("NwGoodbyeArrivesTest")
    }

    private class ReadsSlowly(private val api: NwApi) : NwApi by api {
        override val bytesReceived: Flow<NwBytesReceived> get() = api.bytesReceived.onEach { delay(A_CHUNK) }
    }

    private val apis = mutableListOf<RealNwApi>()

    @AfterTest
    fun tearDown() = runBlocking {
        apis.forEach {
            it.stopListening()
            it.stopBrowsing()
            it.cancelPathMonitor()
        }
    }

    @Test
    fun whatWasSentBeforeAFlushArrivesAfterTheLeaverHasGone() = runBlocking(Dispatchers.Default) {
        val rendezvous = NwLoopbackRendezvous()
        val psk = NwPsk.derive("room", SERVICE_TYPE)
        val (reader, leaver) = listOf(false, true).map { dial -> RealNwApi(psk, NwLoopbackConfig(dial, rendezvous)).also { apis += it } }
        val (hosts, joins) = loopbackLoomPair(FAIL_FAST, SERVICE_TYPE, ReadsSlowly(reader), leaver, Dispatchers.Default)
        val hosting = async { hosts.host(Pattern("host")) }
        val joiner = joins.join(InMemoryTag(sessionName = "host", peerKey = "leaver"))
        val host = hosting.await()
        val heard = mutableListOf<Int>()
        val reading = async { withTimeoutOrNull(CEILING) { host.incoming.take(FRAMES).onEach { heard += it.payload[0].toUByte().toInt() }.toList() } }

        repeat(FRAMES) { joiner.broadcast(ByteArray(FRAME_BYTES).apply { this[0] = it.toByte() }) }
        val flushed = joiner.flush(CEILING)
        joiner.close()
        reading.await()
        host.close()

        assertAll(
            { assertEquals(List(FRAMES) { it }, heard, "every frame, in order") },
            { assertEquals(FlushOutcome.Drained, flushed) },
        )
    }
}
