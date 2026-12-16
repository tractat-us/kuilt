package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the step under test is atomic between two threads, the reader's and the room's; a test dispatcher never runs both.
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.runConcurrencyStress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * An admission frame sorted at the moment the room opens reaches the room, and reaches it once (#4334).
 *
 * The reader sorts on one thread while the room opens on another. Nothing suspends inside either step, so
 * this samples the interleaving instead of forcing it, and counts the rounds in which the room opened
 * part way through the frames: a run where none did has tested nothing.
 *
 * A `*ConcurrencyTest`: excluded from the normal `jvmTest`, runs under `-Pconcurrency.stress.tests=true`.
 */
class SeamReaderConcurrencyTest {

    @Test
    fun `a room opened while admission frames land gets every one of them once`() = runConcurrencyStress(cap = 60.seconds) { stage ->
        val openedPartWay = AtomicInteger()
        val wrong = ConcurrentLinkedQueue<String>()
        repeat(ROUNDS) { round ->
            stage.at("round $round")
            val scope = CoroutineScope(Dispatchers.Default + Job())
            val wire = FakeSeam(selfId = ME, initialPeers = SENDERS.toSet() + ME)
            val reader = SeamReader(wire)
            val heldFor = AtomicInteger()
            val taken = ConcurrentLinkedQueue<String>()
            val all = CompletableDeferred<Unit>()
            reader.readFor({ heldFor.incrementAndGet() }, scope)
            val together = CyclicBarrier(2)
            val sending = scope.launch {
                together.await()
                SENDERS.forEach { wire.deliver(it, byteArrayOf(RoomFramePrefix.Admit.byte)) }
            }
            val opening = scope.launch {
                together.await()
                reader.openRoom({ if (it.sender == LAST) all.complete(Unit) else taken += it.sender?.value.orEmpty() }, scope)
            }
            sending.join()
            opening.join()
            // Sent once the room is open and the senders are done, so the room takes it after all of theirs.
            wire.deliver(LAST, byteArrayOf(0))
            all.await()
            if (heldFor.get() in 1 until SENDERS.size) openedPartWay.incrementAndGet()
            if (taken.toList() != SENDERS.map { it.value }) wrong += "round $round: $taken"
            scope.cancel()
        }

        assertAll(
            { assertEquals(emptyList(), wrong.take(5), "rounds that lost, repeated or reordered a frame (${wrong.size} of $ROUNDS)") },
            { assertTrue(openedPartWay.get() > 0, "rig: no room opened part way through the frames") },
        )
        println("rooms opened part way through the frames: $openedPartWay of $ROUNDS")
    }

    private companion object {
        const val ROUNDS = 20_000
        val ME = PeerId("me")
        val LAST = PeerId("last")
        val SENDERS = List(8) { PeerId("sender-$it") }
    }
}
