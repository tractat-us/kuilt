package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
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
}
