package us.tractat.kuilt.core.composite

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which links a frame may go on, and what is said of a ply that refuses one (#4518). */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeRefusalTest {
    /** The frame would be private, and the link could be anyone's. A broadcast is for whoever is there. */
    @Test
    fun aSendToIsNeverGivenToAPeerThatHasNotSaidWhoItIs(): TestResult = test {
        val rig = rig()
        val member = rig.join(listOf(A, B))
        val stranger = rig.joinWithoutAWord(A)

        rig.host.sendTo(member.id, frame(1))
        rig.host.broadcast(frame(2))
        runCurrent()

        fun givenTo(whom: (PeerId) -> Boolean) = rig.ply(A).sent
            .mapNotNull { (peer, frame) -> (frame as? PlyFrame.Data)?.payload?.last()?.toInt()?.takeIf { whom(peer) } }
        assertAll(
            { assertEquals(listOf(2), givenTo { it == stranger.selfId }, "the stranger") },
            { assertEquals(listOf(1, 2), givenTo { it != stranger.selfId }, "the member") },
        )
    }

    @Test
    fun aPlyThatRefusesAFrameForAPeerItListsIsReportedOnceForEachRun(): TestResult = test {
        val rig = rig()
        rig.join(listOf(A, B))
        val refusal = IllegalStateException("not today")

        rig.ply(A).beforeSend = { throw refusal }
        repeat(3) { rig.host.broadcast(frame(it)) }
        runCurrent()
        val first = rig.failures.toList()
        rig.ply(A).beforeSend = {}
        rig.host.broadcast(frame(3))
        runCurrent()
        rig.ply(A).beforeSend = { throw refusal }
        rig.host.broadcast(frame(4))
        runCurrent()

        assertAll(
            { assertEquals(listOf(A to PlyReconcileException.Phase.SEND), first.map { it.plyId to it.phase }) },
            { assertEquals<Throwable>(refusal, first.first().cause) },
            { assertEquals(2, rig.failures.size, "and again once it has taken one in between") },
        )
    }

    /** Losing a link is ordinary, and `peers` says it. */
    @Test
    fun aPlyThatLosesItsPeerInASendIsNotReported(): TestResult = test {
        val rig = rig()
        val member = rig.join(listOf(A))
        rig.ply(A).beforeSend = {
            member.seam.close()
            throw PeerNotConnected(it)
        }

        rig.host.broadcast(frame(1))
        runCurrent()

        assertAll(
            { assertTrue(member.id !in rig.host.peers.value, "the rig: the peer has gone") },
            { assertEquals(emptyList(), rig.failures) },
        )
    }

    /** Taking a frame back is the caller's doing, and not the ply's. */
    @Test
    fun aFrameThatItsCallerTakesBackIsNotReported(): TestResult = test {
        val rig = rig()
        rig.join(listOf(A))
        rig.ply(A).beforeSend = { NEVER.await() }
        val sending = backgroundScope.launch { rig.host.broadcast(frame(1)) }
        runCurrent()
        sending.cancel()
        runCurrent()
        assertEquals(emptyList(), rig.failures)
    }
}
