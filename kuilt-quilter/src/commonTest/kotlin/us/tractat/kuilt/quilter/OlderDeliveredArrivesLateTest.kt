@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.MovableTree
import us.tractat.kuilt.crdt.MovableTree.Companion.ROOT_ID
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.FakeSeam
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A mesh can deliver a run of a peer's frames after later ones, when both ends dial again at one moment. */
class OlderDeliveredArrivesLateTest {
    private val trees = MovableTree.serializer(String.serializer())
    private val codec = QuiltCodec(trees)

    /**
     * Cy moves X under Y, and that move is late. Ann moves Y twice, and Cy has both. So Cy's newest word tells Ann of a move
     * that she lacks and that sorts before hers. An older word of Cy, which does not know of it, comes just before the move.
     */
    @Test
    fun `an older word of a peer that comes late does not open a clean-up`() = runTest {
        val loom = InMemoryLoom()
        val ann = quilter(loom.host(Pattern("room")), "ann")
        val link = HeldLink(loom.join(InMemoryTag("cy")))
        val cy = quilter(link, "cy")
        MovableTreeGcCoordinator(ann.state, ann.cutFrontier, ann.deliveredLocal, ann::apply, backgroundScope)
        fun pass() = testScheduler.advanceTimeBy(1.seconds)
        fun Quilter<MovableTree<String>>.add(value: String, parent: String): String {
            lateinit var id: String
            mutate { tree -> tree.addNode(replica, parent = parent, value = value).also { id = it.nodeId }.patch }
            return id
        }
        fun Quilter<MovableTree<String>>.move(node: String, to: String) = mutate { it.move(replica, node = node, newParent = to).second }
        pass()
        val x = ann.add("X", ROOT_ID)
        val y = ann.add("Y", x)
        pass()
        link.holds = true
        ann.move(y, ROOT_ID)
        pass()
        cy.move(x, y)
        pass()
        ann.move(y, ROOT_ID)
        ann.move(y, ROOT_ID)
        pass()
        assertEquals(y, cy.state.value.parentOf(x), "rig: Cy sees X under Y")

        link.holds = false
        val newest = link.held.indexOfLast { codec.decode(it) is QuiltMessage.Delivered }
        val order = listOf(link.held[newest]) + link.held.filterIndexed { n, _ -> n != newest }
        for (frame in order) {
            link.inner.broadcast(frame)
            testScheduler.runCurrent()
        }
        testScheduler.advanceTimeBy(60.seconds)

        assertEquals(ann.state.value, cy.state.value, "one state")
        assertTrue(ann.state.value.moveLogSize < 6, "rig: and it was cleaned up")
        assertEquals(y, ann.state.value.parentOf(x), "X stays under Y")
    }

    /** Cy told of a move and died before it was out. It is back at once under a new replica id, and was never evicted. */
    @Test
    fun `a peer that starts again with less does not hold the clean-up up`() = runTest { startsAgain(ReplicaId("cy-2"), cleanedUp = true) }

    /** Under its old id it may be the same run, whose move may still come. The move was its own, so this ends once it writes again, or is evicted. */
    @Test
    fun `a peer that starts again with less under its old replica id is still waited for`() = runTest { startsAgain(ReplicaId("cy"), cleanedUp = false) }

    private suspend fun TestScope.startsAgain(again: ReplicaId, cleanedUp: Boolean) {
        val ann = quilter(FakeSeam(selfId = PeerId("ann"), initialPeers = setOf(PeerId("ann"), CY)).also { seam = it }, "ann")
        MovableTreeGcCoordinator(ann.state, ann.cutFrontier, ann.deliveredLocal, ann::apply, backgroundScope)
        testScheduler.runCurrent()
        lateinit var x: String
        ann.mutate { tree -> tree.addNode(ann.replica, parent = ROOT_ID, value = "X").also { x = it.nodeId }.patch }
        repeat(3) { ann.mutate { it.move(ann.replica, node = x, newParent = ROOT_ID).second } }
        testScheduler.runCurrent()
        suspend fun says(by: ReplicaId, vararg row: Pair<ReplicaId, Long>) {
            seam.deliver(CY, codec.encode(QuiltMessage.Delivered(by, VersionVector.of(mapOf(*row)))))
            testScheduler.runCurrent()
        }
        says(ReplicaId("cy"), ann.replica to 4L, ReplicaId("cy") to 1L)
        assertEquals(4, ann.state.value.moveLogSize, "rig: Ann waits for the move of Cy")
        says(again, ann.replica to 4L)
        assertEquals(if (cleanedUp) 2 else 4, ann.state.value.moveLogSize)
    }

    private lateinit var seam: FakeSeam

    private fun TestScope.quilter(seam: Seam, name: String) = Quilter(
        seam = seam,
        initial = MovableTree.empty(),
        valueSerializer = trees,
        scope = backgroundScope,
        replica = ReplicaId(name),
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(1),
    )

    private companion object {
        val CY = PeerId("cy")
    }

    private class HeldLink(val inner: Seam) : Seam by inner {
        var holds = false
        val held = mutableListOf<ByteArray>()
        override suspend fun broadcast(payload: ByteArray) { if (holds) held += payload else inner.broadcast(payload) }
        override suspend fun sendTo(peer: PeerId, payload: ByteArray) { if (holds) held += payload else inner.sendTo(peer, payload) }
    }
}
