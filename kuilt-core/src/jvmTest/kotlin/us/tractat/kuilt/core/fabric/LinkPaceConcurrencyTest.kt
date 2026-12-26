package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real OS-thread stress harness: LinkPace's lock only matters under genuine cross-thread access.
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.runConcurrencyStress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * [LinkPace] under four threads for each end: one that writes, one that reads the link, one that counts what the app
 * takes, and one that reads the clock. Both ends flood. Each offer, report and piece is honest, so nothing may be
 * refused, the clock may not run out, and at the end nothing may be left over.
 */
class LinkPaceConcurrencyTest {
    private class End {
        val pace = LinkPace(LinkWindow.DEFAULT, LinkWindow.DEFAULT, stallBound = 5.minutes)
        val link = Channel<Any>(Channel.UNLIMITED)
        val room = Channel<Unit>(Channel.UNLIMITED)
        val wake = Channel<Unit>(Channel.CONFLATED)
    }

    @Test
    fun fourThreadsAtEachEndAgreeOnEveryPiece() = runConcurrencyStress { stage ->
        repeat(ROUNDS) { round ->
            stage.at("round $round")
            val start = TimeSource.Monotonic.markNow()
            val ends = End() to End()
            coroutineScope {
                listOf(ends, ends.second to ends.first).forEachIndexed { side, (mine, far) ->
                    val random = Random(round * 2 + side)
                    var finished = false
                    val clock = launch(Dispatchers.Default) {
                        while (true) {
                            assertTrue(mine.pace.clock(start.elapsedNow()) != StallClock.RanOut)
                            yield()
                        }
                    }
                    launch(Dispatchers.Default) {
                        var sent = 0
                        var told = 0L
                        // It ends when all of its own is out and all of the far end's is reported.
                        while (!finished) {
                            var moved = false
                            if (mine.pace.reportDueIn(start.elapsedNow()) != null) {
                                told = mine.pace.offerReport(start.elapsedNow())
                                far.link.send(told)
                                mine.pace.handedOver(start.elapsedNow())
                                moved = true
                            }
                            val size = random.nextInt(MAX_PIECE_BYTES + 1)
                            if (sent < PIECES && mine.pace.offer(size, start.elapsedNow())) {
                                far.link.send(size)
                                mine.pace.handedOver(start.elapsedNow())
                                sent++
                                moved = true
                            }
                            finished = sent == PIECES && told == PIECES.toLong()
                            if (!moved && !finished) mine.wake.receive()
                        }
                        far.link.close()
                    }
                    launch(Dispatchers.Default) {
                        for (frame in mine.link) {
                            when (frame) {
                                is Long -> assertNull(mine.pace.reportArrived(frame, start.elapsedNow()))
                                is Int -> {
                                    assertNull(mine.pace.pieceArrived(frame, start.elapsedNow()))
                                    mine.room.send(Unit)
                                }
                            }
                            mine.wake.trySend(Unit)
                        }
                        mine.room.close()
                    }
                    launch(Dispatchers.Default) {
                        for (piece in mine.room) {
                            mine.pace.pieceCounted(start.elapsedNow())
                            mine.wake.trySend(Unit)
                        }
                        clock.cancel()
                    }
                }
            }
            listOf(ends.first, ends.second).forEach { end ->
                val now = start.elapsedNow()
                val clock = end.pace.clock(now)
                val owed = end.pace.reportDueIn(now)
                val room = List(4) { end.pace.offer(MAX_PIECE_BYTES, now).also { taken -> if (taken) end.pace.handedOver(now) } }
                assertAll(
                    { assertIs<StallClock.Still>(clock) },
                    { assertNull(owed) },
                    { assertEquals(List(4) { true }, room, "the whole window is free again") },
                )
            }
        }
    }

    private companion object {
        const val ROUNDS = 200
        const val PIECES = 300
    }
}
