package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * When a composite says [SeamState.Woven]: once a broadcast reaches whoever is there (#4518). A peer that a ply lists
 * already is reached only after it has answered a hello.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeWovenTest {
    @Test
    fun whoeverIsAloneIsWovenAtOnce(): TestResult = test {
        val rig = Rig(this, ply(A)).open()
        assertEquals(listOf(SeamState.Weaving, SeamState.Woven), rig.states)
    }

    @Test
    fun aBroadcastMadeAtWovenReachesAPeerThatWasThereAlready(): TestResult = test {
        val rig = Rig(this, ply(A, FAR)).open()
        val before = rig.states.toList()
        var peers = emptySet<PeerId>()
        backgroundScope.launch {
            rig.seam.state.collect {
                if (it != SeamState.Woven) return@collect
                peers = rig.seam.peers.value
                rig.seam.broadcast(frame(1))
            }
        }
        rig.seams[0].greet(FAR, FAR)
        runCurrent()
        assertAll(
            { assertEquals(listOf<SeamState>(SeamState.Weaving), before, "nobody can hear yet") },
            { assertEquals(setOf(rig.seam.selfId, FAR), peers) },
            { assertEquals(1, rig.seams[0].directed.count { PlyFrame.decode(it.second) is PlyFrame.Data }) },
        )
    }

    /** Whoever is told of `Woven` in the very step that brings it finds the peer in `peers`. */
    @Test
    fun peersNamesWhoeverIsThereBeforeWovenIsSaid(): TestResult = test {
        val rig = Rig(this, ply(A, FAR), dispatcher = AtOnce).open()
        val seen = mutableListOf<Set<PeerId>>()
        val watching = launch(AtOnce) { rig.seam.state.collect { if (it == SeamState.Woven) seen += rig.seam.peers.value } }
        rig.seams[0].greet(FAR, FAR)
        runCurrent()
        watching.cancel()
        assertEquals(listOf(setOf(rig.seam.selfId, FAR)), seen)
    }

    /** Whoever comes later is in `peers` once it has answered, and `Woven` does not wait for it. */
    @Test
    fun aHostStaysWovenWhenSomebodyComes(): TestResult = test {
        val rig = Rig(this, ply(A)).open()
        rig.seams[0].addPeer(FAR)
        runCurrent()
        val listed = rig.seam.peers.value
        rig.seams[0].greet(FAR, FAR)
        runCurrent()
        assertAll(
            { assertEquals(listOf(SeamState.Weaving, SeamState.Woven), rig.states) },
            { assertEquals(setOf(rig.seam.selfId), listed) },
            { assertEquals(setOf(rig.seam.selfId, FAR), rig.seam.peers.value) },
        )
    }

    /** The composite is told of the ply's state before its roster. */
    @Test
    fun aPlyThatComesUpWithAPeerIsNotTakenForAnEmptyOne(): TestResult = test {
        val rig = Rig(this, ply(A, state = SeamState.Weaving)).open()
        rig.seams[0].weave()
        rig.seams[0].addPeer(FAR)
        runCurrent()
        val before = rig.states.toList()
        rig.seams[0].greet(FAR, FAR)
        runCurrent()
        assertAll(
            { assertEquals(listOf<SeamState>(SeamState.Weaving), before) },
            { assertEquals(listOf(SeamState.Weaving, SeamState.Woven), rig.states) },
        )
    }

    /** The ply's `peers` names somebody, and the composite has not been given that yet. */
    @Test
    fun aRosterThatIsDeliveredLateIsStillLookedAt(): TestResult = test {
        val ply = ply(A, state = SeamState.Weaving)
        val rig = Rig(this, ply, slowRoster = true).open()
        rig.seams[0].weave()
        rig.seams[0].addPeer(FAR)
        runCurrent()
        assertEquals(listOf<SeamState>(SeamState.Weaving), rig.states)
    }

    /** One ply is up and empty, and the other lists somebody who has not answered. */
    @Test
    fun everyPlyHasToBeEmpty(): TestResult = test {
        val rig = Rig(this, ply(A), ply(B, FAR)).open()
        val before = rig.states.toList()
        rig.seams[1].greet(FAR, FAR)
        runCurrent()
        assertAll(
            { assertEquals(listOf<SeamState>(SeamState.Weaving), before) },
            { assertEquals(listOf(SeamState.Weaving, SeamState.Woven), rig.states) },
        )
    }

    @Test
    fun aPeerThatLeavesWithoutAWordIsNotWaitedFor(): TestResult = test {
        val rig = Rig(this, ply(A, FAR)).open()
        rig.seams[0].removePeer(FAR)
        runCurrent()
        assertEquals(listOf(SeamState.Weaving, SeamState.Woven), rig.states)
    }

    @Test
    fun aPlyThatIsDetachedIsNotWaitedFor(): TestResult = test {
        val rig = Rig(this, ply(A), ply(B, FAR)).open()
        rig.plies.value = rig.plies.value.take(1)
        runCurrent()
        assertEquals(listOf(SeamState.Weaving, SeamState.Woven), rig.states)
    }

    private class Rig(private val test: TestScope, vararg given: Pair<PlyId, FakeSeam>, slowRoster: Boolean = false, private val dispatcher: CoroutineDispatcher? = null) {
        val seams = given.map { it.second }
        val plies = MutableStateFlow(given.map { (id, ply) -> id to OneSeamLoom(if (slowRoster) SlowRoster(ply) else ply) as Loom })
        val states = mutableListOf<SeamState>()
        lateinit var seam: Seam

        suspend fun open() = apply {
            seam = CompositeLoom(plies, dispatcher ?: StandardTestDispatcher(test.testScheduler)).host(Pattern("us"))
            test.backgroundScope.launch { seam.state.collect { states += it } }
            test.runCurrent()
        }
    }

    /**
     * Whoever is woken runs there and then, inside the step that woke it. An unconfined one waits for the end of that step if
     * the step is unconfined too, and so sees less.
     */
    private object AtOnce : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }

    /** Each change of `peers` takes a second to reach whoever collects it. */
    private class SlowRoster(ply: Seam) : Seam by ply {
        override val peers: StateFlow<Roster> = object : StateFlow<Roster> by ply.peers {
            override suspend fun collect(collector: FlowCollector<Set<PeerId>>): Nothing = ply.peers.collect {
                delay(1.seconds)
                collector.emit(it)
            }
        }
    }

    private class OneSeamLoom(private val seam: Seam) : Loom {
        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
    }

    private fun ply(id: PlyId, listed: PeerId? = null, state: SeamState = SeamState.Woven) =
        PeerId("us-${id.value}").let { id to FakeSeam(it, setOfNotNull(it, listed), state) }

    private companion object {
        val FAR = PeerId("far")
    }
}
