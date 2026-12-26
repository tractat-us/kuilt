package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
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
    /** The link could be anyone's, and nobody may be listening. */
    @Test
    fun nothingIsGivenToAPeerThatHasNotSaidWhoItIs(): TestResult = test {
        val rig = rig()
        val member = rig.join(listOf(A, B))
        val stranger = rig.joinWithoutAWord(A)

        rig.host.sendTo(member.id, frame(1))
        rig.host.broadcast(frame(2))
        runCurrent()

        fun givenTo(whom: (PeerId) -> Boolean) = rig.ply(A).sent
            .mapNotNull { (peer, frame) -> (frame as? PlyFrame.Data)?.payload?.last()?.toInt()?.takeIf { whom(peer) } }
        assertAll(
            { assertEquals(emptyList(), givenTo { it == stranger.selfId }, "the stranger") },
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

    /** Nobody sends anything, and the peer it was for says nothing. */
    @Test
    fun aHelloThatWasRefusedIsGivenAgainWhenThePlysPeersChange(): TestResult = test {
        val rig = rig()
        rig.ply(A).beforeControl = { throw IllegalStateException("not today") }
        val first = rig.joinWithoutAWord(A).selfId
        rig.ply(A).beforeControl = {}
        fun given() = rig.ply(A).sent.count { (peer, _) -> peer == first }
        val before = given()
        rig.joinWithoutAWord(A)
        assertAll({ assertEquals(0, before) }, { assertEquals(1, given()) })
    }

    /** The peer's own hello is all that comes, and it comes while the ply is still refusing ours (#4557). */
    @Test
    fun aPeerThatSaysHelloDuringARefusedSendIsAnswered(): TestResult = test {
        val rig = rig()
        val refused = rig.refuseTheNextHello()
        val member = rig.joinUnseen(listOf(A))
        val before = rig.host.peers.value
        refused.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(setOf(rig.host.selfId), before, "the rig: our hello is not through") },
            { assertTrue(member.id in rig.host.peers.value) },
            { assertTrue(rig.host.selfId in member.seam.peers.value) },
        )
    }

    /** As above, and nothing comes but a change of the ply's peers. */
    @Test
    fun aHelloIsGivenAgainWhenThePlysPeersChangeDuringItsRefusal(): TestResult = test {
        val rig = rig()
        val refused = rig.refuseTheNextHello()
        val first = rig.joinWithoutAWord(A).selfId
        rig.joinWithoutAWord(A)
        fun given() = rig.ply(A).sent.count { (peer, _) -> peer == first }
        val before = given()
        refused.complete(Unit)
        runCurrent()
        assertAll({ assertEquals(0, before) }, { assertEquals(1, given()) })
    }

    /** Ply A holds the next hello until the result is completed, and then refuses it. It takes every later one. */
    private fun CompositeRig.refuseTheNextHello(): CompletableDeferred<Unit> {
        val refused = CompletableDeferred<Unit>()
        ply(A).beforeControl = {
            ply(A).beforeControl = {}
            refused.await()
            throw IllegalStateException("not today")
        }
        return refused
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
