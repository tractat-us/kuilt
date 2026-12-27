package us.tractat.kuilt.core.composite

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import us.tractat.kuilt.test.testCapability

/** What the table of links is told about a ply that ends, comes back, or comes up late (#4518). The test plays the plies. */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeGiveUpTest {
    @Test
    fun aPlyThatHasTornIsWaitedForUntilItsLastFrameIsRead(): TestResult = test {
        val rig = Rig(this).open()
        val b = rig.plies.value.last().seam
        rig.brings(rig.a, 2)
        // The composite reads this after it has seen the ply tear.
        b.bring(FAR, 1, frame(1))
        b.tear()
        rig.brings(rig.a, 3)
        assertEquals(listOf(1, 2, 3), rig.heard)
    }

    @Test
    fun aPlyThatHasTornHoldsNothingUpOnceItIsRead(): TestResult = test {
        val rig = Rig(this).open()
        rig.brings(rig.a, 2)
        val before = rig.heard.toList()
        rig.plies.value.last().seam.tear()
        runCurrent()
        assertAll({ assertEquals(emptyList(), before) }, { assertEquals(listOf(2), rig.heard) })
    }

    /** Nothing comes after it to let go of the frame, and the ply's own readers have been stopped. */
    @Test
    fun aPlyThatIsDetachedHoldsNothingUp(): TestResult = test {
        val rig = Rig(this).open()
        rig.brings(rig.a, 2)
        val before = rig.heard.toList()
        rig.plies.value = rig.plies.value.take(1)
        runCurrent()
        assertAll({ assertEquals(emptyList(), before) }, { assertEquals(listOf(2), rig.heard) })
    }

    /** That the ply before it was read to its end says nothing of the new one. */
    @Test
    fun aPlyThatIsAttachedAgainIsWaitedForAgain(): TestResult = test {
        val rig = Rig(this).open()
        rig.plies.value = rig.plies.value.take(1)
        runCurrent()
        val again = ply(B)
        rig.plies.value += again
        runCurrent()
        rig.greeted(again.seam)
        rig.brings(rig.a, 2)
        val before = rig.heard.toList()
        rig.brings(again.seam, 1)
        assertAll({ assertEquals(emptyList(), before) }, { assertEquals(listOf(1, 2), rig.heard) })
    }

    /** The first hello was lost on a ply that was not up yet, and nobody sends anything. */
    @Test
    fun aPlyThatComesUpAsksWhoIsThere(): TestResult = test {
        val rig = Rig(this)
        val late = Ply(A, FakeSeam(PeerId("us-a"), setOf(PeerId("us-a"), FAR), SeamState.Weaving))
        rig.plies.value = listOf(late)
        rig.weave()
        val before = late.seam.hellosTo(FAR).size
        late.seam.weave()
        runCurrent()
        assertAll({ assertEquals(1, before) }, { assertEquals(2, late.seam.hellosTo(FAR).size) })
    }

    private class Ply(val id: PlyId, val seam: FakeSeam)

    private inner class Rig(private val test: TestScope) {
        val plies = MutableStateFlow(listOf(ply(A), ply(B)))
        val a = plies.value.first().seam
        val heard = mutableListOf<Int>()

        suspend fun open() = apply {
            weave()
            for (ply in plies.value) greeted(ply.seam)
        }

        suspend fun weave() {
            val desired = MutableStateFlow(plies.value.map { it.id to OneSeamLoom(it.seam) })
            test.backgroundScope.launch { plies.collect { now -> desired.value = now.map { it.id to OneSeamLoom(it.seam) } } }
            val seam = CompositeLoom(desired, StandardTestDispatcher(test.testScheduler)).host(Pattern("us"))
            test.backgroundScope.launch { seam.incoming.collect { heard += it.toByteArray().single().toInt() } }
            test.runCurrent()
        }

        suspend fun greeted(ply: FakeSeam) {
            ply.greet(FAR, FAR)
            test.runCurrent()
        }

        suspend fun brings(ply: FakeSeam, n: Int) {
            ply.bring(FAR, n.toLong(), frame(n))
            test.runCurrent()
        }
    }

    private fun ply(id: PlyId) =
        PeerId("us-${id.value}").let { Ply(id, FakeSeam(it, setOf(it, FAR))) }

    private class OneSeamLoom(private val seam: Seam) : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = seam

        override fun capability(): TransportCapability = testCapability(roles = emptySet(), availability = FabricAvailability.Available)
    }

    private companion object {
        val FAR = PeerId("far")
    }
}
