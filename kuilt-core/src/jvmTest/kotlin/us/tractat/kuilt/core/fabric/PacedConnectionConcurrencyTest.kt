package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real OS-thread stress harness: PacedConnection's callers, writer, reader and clock share state across threads.
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.runConcurrencyStress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** [PacedConnection] with many callers on many threads, some of which give up, and with a close in the middle. */
class PacedConnectionConcurrencyTest {
    /** A frame is its caller, its number and its length, and then the caller's number over and over. */
    private fun frame(caller: Int, number: Int, size: Int) = ByteArray(HEADER + size) { caller.toByte() }.also {
        it.writeInt(caller, 0)
        it.writeInt(number, 4)
        it.writeInt(size, 8)
    }

    private fun isWhole(frame: ByteArray): Boolean =
        frame.size == HEADER + frame.readInt(8) && (HEADER until frame.size).all { frame[it] == frame.readInt(0).toByte() }

    private fun links(losses: MutableCollection<LinkLoss>): List<PacedConnection> =
        connectionPair().toList().map { raw -> PacedConnection(raw, Dispatchers.Default, 5.minutes) { losses += it } }

    private suspend fun open(links: List<PacedConnection>) = coroutineScope {
        links.forEach { launch { it.greet(byteArrayOf(1)); it.open() } }
    }

    @Test
    fun everyFrameArrivesOnceAndWholeWhileCallersGiveUp() = runConcurrencyStress { stage ->
        repeat(ROUNDS) { round ->
            stage.at("round $round")
            val losses = ConcurrentLinkedQueue<LinkLoss>()
            val links = links(losses)
            open(links)
            val returned = links.map { ConcurrentHashMap.newKeySet<Pair<Int, Int>>() }
            val got = links.map { ConcurrentLinkedQueue<ByteArray>() }
            coroutineScope {
                // Each reads until the far goodbye, which goes behind whatever a caller left behind.
                links.zip(got).forEach { (link, frames) ->
                    launch(Dispatchers.Default) { link.incoming.first { frames += it; it.readInt(0) == GOODBYE } }
                }
                links.forEachIndexed { side, link ->
                    launch(Dispatchers.Default) {
                        coroutineScope {
                            repeat(CALLERS) { caller -> launch { callAndGiveUpAtTimes(link, caller, round * 100 + side * 10 + caller, returned[side]) } }
                        }
                        link.send(frame(GOODBYE, 0, 0))
                    }
                }
            }
            links.forEach { it.close() }
            got.forEachIndexed { side, received ->
                val names = received.map { it.readInt(0) to it.readInt(4) }
                assertAll(
                    { assertTrue(received.all(::isWhole), "whole") },
                    { assertEquals(names.size, names.toSet().size, "once") },
                    { assertEquals(emptySet(), returned[1 - side] - names.toSet(), "every send that returned") },
                    { assertTrue(names.groupBy { it.first }.values.all { own -> own == own.sortedBy { it.second } }, "in order") },
                )
            }
            assertEquals(emptyList(), losses.toList())
        }
    }

    private suspend fun callAndGiveUpAtTimes(link: PacedConnection, caller: Int, seed: Int, returned: MutableSet<Pair<Int, Int>>) = coroutineScope {
        val random = Random(seed)
        repeat(FRAMES) { number ->
            val bytes = frame(caller, number, random.nextInt(if (number % 5 == 0) 150_000 else 100))
            val send = launch {
                link.send(bytes)
                returned += caller to number
            }
            if (random.nextInt(3) == 0) {
                repeat(random.nextInt(4)) { yield() }
                send.cancel()
            }
            send.join()
        }
    }

    /** Nobody is left waiting, and a send ends as sent or with the link's own failure. */
    @Test
    fun aCloseInTheMiddleEndsEverybody() = runConcurrencyStress { stage ->
        repeat(ROUNDS * 5) { round ->
            stage.at("round $round")
            val links = links(ConcurrentLinkedQueue())
            open(links)
            val failures = ConcurrentLinkedQueue<Throwable>()
            coroutineScope {
                links.forEach { link ->
                    launch(Dispatchers.Default) { runCatchingCancellable { link.incoming.collect {} } }
                    repeat(CALLERS) { caller ->
                        launch(Dispatchers.Default) {
                            repeat(FRAMES) { number ->
                                runCatchingCancellable { link.send(frame(caller, number, 70_000)) }.onFailure { failures += it }
                            }
                        }
                    }
                }
                launch(Dispatchers.Default) {
                    repeat(round % 50) { yield() }
                    if (round % 2 == 0) links[round / 2 % 2].close() else links[round / 2 % 2].abort()
                }
            }
            links.forEach { it.abort() }
            assertEquals(emptyList(), failures.filter { it !is PacedLinkException }, "round $round")
        }
    }

    private companion object {
        const val HEADER = 12
        const val GOODBYE = 99
        const val ROUNDS = 40
        const val CALLERS = 4
        const val FRAMES = 25
    }
}
