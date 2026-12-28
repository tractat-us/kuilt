package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real OS-thread stress harness; on a test dispatcher the senders, the writers and the demux loop never run at once, so an unguarded queue would look sound.
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.runConcurrencyStress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Each link's queue, on real threads, while the link under it keeps being replaced (#4368).
 *
 * Several senders share one peer, with too little room for them all, and new links to that peer go on winning the
 * dedup. Every message must arrive once, and each sender's in order. `NwStalledPeerTest` covers the same rules one
 * interleaving at a time.
 *
 * One known loss is kept out of the rig, by [WithoutCloseReports]. When the two ends' goodbyes cross, one end can
 * close the link while the last frames are still on their way (`NwSeam.endDrain`, #4369). That is not the queue's.
 */
class NwOutboxConcurrencyTest {

    @Test
    fun nothingIsLostRepeatedOrReorderedWhileLinksAreReplacedUnderTheSenders() = runConcurrencyStress { stage ->
        val waits = AtomicInteger()
        val moves = AtomicInteger()
        repeat(ROUNDS) { round ->
            val radio = FakeNwRadio()
            val scope = RealThreadTestScope(Dispatchers.Default)
            val a = seam(radio, "a", scope)
            val c = seam(radio, "c", scope)
            val heard = AtomicInteger()
            val arrived = scope.async(start = CoroutineStart.UNDISPATCHED) {
                val got = mutableListOf<String>()
                c.incoming.first { got += it.decodeToString().trimEnd('.'); heard.incrementAndGet() == SENDERS * EACH }
                got
            }
            radio.dialC()
            a.peers.first { it.size == 2 }
            c.peers.first { it.size == 2 }

            stage.at("round=$round") { "a=${a.formationSnapshot()} c=${c.formationSnapshot()} sent=${radio.sentFrames.size} heard=${heard.get()}" }
            coroutineScope {
                val senders = List(SENDERS) { s ->
                    async(Dispatchers.Default) {
                        repeat(EACH) { n ->
                            val text = "$s:$n".padEnd(MESSAGE_BYTES, '.').encodeToByteArray()
                            // UNDISPATCHED, so a send with room has returned already, and one still going is waiting.
                            val send = launch(start = CoroutineStart.UNDISPATCHED) {
                                if (n % 2 == 0) a.broadcast(text) else a.sendTo(c.selfId, text)
                            }
                            if (send.isActive) waits.incrementAndGet()
                            send.join()
                        }
                    }
                }
                launch(Dispatchers.Default) {
                    repeat(REPLACEMENTS) {
                        radio.dialC()
                        repeat(20) { yield() }
                    }
                }
                senders.awaitAll()
            }
            val got = arrived.await()

            val writtenOn = radio.sentFrames.filter { it.fromDeviceId == "a" && it.sizeBytes > MESSAGE_BYTES }.map { it.connectionId }.toSet()
            if (writtenOn.size > 1) moves.incrementAndGet()
            val perSender = got.groupBy({ it.substringBefore(':') }, { it.substringAfter(':').toInt() })
            assertAll(
                { assertEquals((0 until SENDERS).associate { "$it" to (0 until EACH).toList() }, perSender, "round $round") },
                { scope.assertNoneEscaped() },
            )
            a.close()
            c.close()
            scope.close()
        }
        assertAll(
            { assertTrue(moves.get() > ROUNDS / 2, "rig: a message stream crossed links in only ${moves.get()} of $ROUNDS rounds") },
            { assertTrue(waits.get() > ROUNDS, "rig: senders waited for room only ${waits.get()} times") },
        )
    }

    private suspend fun FakeNwRadio.dialC() = connect("a", NwEndpoint(id = "ep-c", serviceName = "svc-c"))

    private fun seam(radio: FakeNwRadio, name: String, scope: RealThreadTestScope) = NwSeam(
        PeerId("peer-$name"),
        WithoutCloseReports(FakeNwApi(radio, deviceId = name, serviceName = "svc-$name")),
        CoroutineScope(scope.coroutineContext + SupervisorJob(scope.job)),
        NewestLinkWins(),
        inboundSilenceProbe = Duration.ZERO,
        // No timer may end a link here: a busy machine is not a stalled peer.
        drainBound = 5.minutes,
        stallBound = 5.minutes,
        replacementBound = 15.minutes,
        maxQueuedBytes = MESSAGE_BYTES * 3,
        // Room to hold every message. A full hold gives up send order rather than stall the receive loop.
        orderingHoldCapacity = SENDERS * EACH,
    )

    /** Mints a smaller nonce for each link, so that the newest of several links to one peer always wins. */
    private class NewestLinkWins : Random() {
        private val next = AtomicInteger(Byte.MAX_VALUE.toInt())
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
            array.also { it.fill(next.getAndDecrement().toByte(), fromIndex, toIndex) }
    }

    /**
     * Says nothing when a link closes, so that a link ends only once its goodbyes have been read. The fake reports
     * a close at once, ahead of the bytes it has already delivered, and those bytes are then dropped.
     */
    private class WithoutCloseReports(api: NwApi) : NwApi by api {
        override val connectionClosed: Flow<NwConnectionClosed> = MutableSharedFlow()
        override val connectionStates: StateFlow<Map<NwConnectionId, NwConnState>> = MutableStateFlow(emptyMap())
    }

    private companion object {
        const val ROUNDS = 100
        const val SENDERS = 4
        const val EACH = 100
        const val REPLACEMENTS = 20
        const val MESSAGE_BYTES = 200
    }
}
