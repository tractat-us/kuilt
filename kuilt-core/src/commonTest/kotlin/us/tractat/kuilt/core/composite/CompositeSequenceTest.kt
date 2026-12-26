package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a composite owes a peer that is sent broadcasts and `sendTo`s, over two plies that do not keep pace (#4518). */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeSequenceTest {
    @Test
    fun aFirstFrameThatIsOvertakenIsStillHeard(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A, B))
        val transit = CompletableDeferred<Unit>()
        rig.ply(A).inTransit = transit
        rig.host.sendTo(x.id, frame(1))
        rig.host.broadcast(frame(2))
        runCurrent()
        transit.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, 2), x.heard)
    }

    @Test
    fun aSendToThatManyBroadcastsOvertakeIsStillHeard(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A, B))
        rig.host.broadcast(frame(1))
        val transit = CompletableDeferred<Unit>()
        rig.ply(A).inTransit = transit
        rig.host.sendTo(x.id, frame(2))
        for (n in 3..30) rig.host.broadcast(frame(n))
        runCurrent()
        transit.complete(Unit)
        runCurrent()
        assertEquals((1..30).toList(), x.heard)
    }

    /** One path dies with a frame in flight. The other works, and is what a second path is for. */
    @Test
    fun aSendToOnAPlyThatDiesReachesItsPeerOnTheOther(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A, B))
        rig.host.broadcast(frame(1))
        runCurrent()
        rig.ply(A).inTransit = NEVER
        rig.host.sendTo(x.id, frame(2))
        rig.plies.value = listOf(B)
        runCurrent()
        rig.host.broadcast(frame(3))
        runCurrent()
        assertEquals(listOf(1, 2, 3), x.heard)
    }

    @Test
    fun aSendToOnePeerDoesNotHoldUpBroadcastsToTheOthers(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A))
        val y = rig.join(listOf(A))
        rig.host.broadcast(frame(1))
        rig.host.sendTo(x.id, frame(2))
        rig.host.broadcast(frame(3))
        runCurrent()
        assertAll({ assertEquals(listOf(1, 2, 3), x.heard) }, { assertEquals(listOf(1, 3), y.heard) })
    }

    @Test
    fun aCancelledBroadcastDoesNotHoldUpTheNext(): TestResult = test {
        val rig = rig()
        val x = rig.join(listOf(A))
        rig.host.broadcast(frame(1))
        rig.ply(A).beforeSend = { NEVER.await() }
        val cancelled = launch { rig.host.broadcast(frame(2)) }
        runCurrent()
        cancelled.cancel()
        runCurrent()
        rig.ply(A).beforeSend = {}
        rig.host.broadcast(frame(3))
        runCurrent()
        assertEquals(listOf(1, 3), x.heard)
    }

    /** The first path is slow and the second is attached while a frame is on its way. */
    @Test
    fun aFrameSentBeforeTheSecondPlyWasAttachedIsStillHeard(): TestResult = test {
        val rig = rig(start = listOf(A))
        val x = rig.join(listOf(A, B))
        val transit = CompletableDeferred<Unit>()
        rig.ply(A).inTransit = transit
        rig.host.broadcast(frame(1))
        rig.plies.value = listOf(A, B)
        runCurrent()
        rig.host.broadcast(frame(2))
        runCurrent()
        transit.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, 2), x.heard)
    }

    /** A slow radio is 30 frames behind when Wi-Fi comes up. With a limit of 16 frames the 30 were lost. */
    @Test
    fun aFastPathThatJoinsASlowOneLosesNothing(): TestResult = test {
        val rig = rig(start = listOf(A))
        val x = rig.join(listOf(A, B))
        val transit = CompletableDeferred<Unit>()
        rig.ply(A).inTransit = transit
        for (n in 1..30) rig.host.broadcast(frame(n))
        rig.plies.value = listOf(A, B)
        runCurrent()
        for (n in 31..120) rig.host.broadcast(frame(n))
        runCurrent()
        transit.complete(Unit)
        runCurrent()
        assertEquals((1..120).toList(), x.heard)
    }

    /** What that costs: if the slow path never delivers, everything waits until its link ends. */
    @Test
    fun whatAStalledPathOwesHoldsBackTheRestUntilItsLinkEnds(): TestResult = test {
        val rig = rig(start = listOf(A))
        val x = rig.join(listOf(A, B))
        rig.ply(A).inTransit = NEVER
        rig.host.broadcast(frame(1))
        rig.plies.value = listOf(A, B)
        runCurrent()
        for (n in 2..120) rig.host.broadcast(frame(n))
        runCurrent()
        val whileItStalls = x.heard.toList()
        rig.plies.value = listOf(B)
        runCurrent()
        assertAll({ assertEquals(emptyList(), whileItStalls) }, { assertEquals((2..120).toList(), x.heard) })
    }

    /**
     * The peer is on B, and has not said who it is there. Broadcasts used to go on B all the same, and a `sendTo` could
     * not, so 17 of them overtook it and it was lost.
     */
    @Test
    fun aSendToBeforeAPathHasGreetedIsNotOvertaken(): TestResult = test {
        val rig = rig()
        val greeting = CompletableDeferred<Unit>()
        val transit = CompletableDeferred<Unit>()
        rig.ply(B).beforeControl = { greeting.await() }
        val x = rig.join(listOf(A, B))
        rig.ply(A).inTransit = transit
        rig.host.sendTo(x.id, frame(1))
        for (n in 2..30) rig.host.broadcast(frame(n))
        runCurrent()
        val onB = rig.ply(B).taken.toList()
        greeting.complete(Unit)
        runCurrent()
        for (n in 31..40) rig.host.broadcast(frame(n))
        runCurrent()
        transit.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), onB, "nothing goes on a path that has not greeted") },
            { assertEquals((31..40).toList(), rig.ply(B).taken) },
            { assertEquals((1..40).toList(), x.heard) },
        )
    }

    /** A device that keeps its id in a room says hello again after its app restarts. */
    @Test
    fun aPeerThatReturnsUnderItsOldIdIsHeardAtOnce(): TestResult = test {
        val rig = rig()
        val id = PeerId("phone")
        val first = rig.join(listOf(A), id)
        repeat(5) { first.seam.broadcast(frame(it)) }
        runCurrent()
        first.seam.close()
        runCurrent()
        rig.heardByHost.clear()
        val second = rig.join(listOf(A), id)
        second.seam.broadcast(frame(9))
        rig.host.sendTo(id, frame(3))
        runCurrent()
        assertAll({ assertEquals(listOf(9), rig.heardByHost) }, { assertEquals(listOf(3), second.heard) })
    }

    /** The device has restarted on another ply, and its old link has not ended yet. Which one lives is not known. */
    @Test
    fun aSendToGoesToEveryRunOfAnId(): TestResult = test {
        val rig = rig()
        val id = PeerId("phone")
        val old = rig.join(listOf(A), id)
        rig.host.sendTo(id, frame(1))
        val new = rig.join(listOf(B), id)
        rig.host.sendTo(id, frame(2))
        rig.host.broadcast(frame(3))
        runCurrent()
        assertAll({ assertEquals(listOf(1, 2, 3), old.heard) }, { assertEquals(listOf(2, 3), new.heard) })
    }
}
