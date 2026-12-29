@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The rules of [RosterGate] on one thread. `RosterGateConcurrencyTest` has the race. */
class RosterGateTest {
    private val me = PeerId("me")
    private val ann = PeerId("ann")
    private val bob = PeerId("bob")
    private val ends = EmptyRoster.Ends(CloseReason.RemoteRequested)

    @Test
    fun aLateUpdateBringsNobodyBack() {
        val roster = RosterGate(me, EmptyRoster.SaysNothing, setOf(ann))
        assertTrue(roster.tear(CloseReason.Normal))
        assertEquals(RosterUpdate.REFUSED, roster.update { it + bob })
        assertEquals(setOf(me), roster.peers.value)
        assertEquals(SeamState.Torn(CloseReason.Normal), roster.state.value)
    }

    @Test
    fun aSeamThatIsAloneCanBeTornAndStaysSo() {
        // The torn roster is the one it had. Only the state tells them apart, and an update must see that.
        val roster = RosterGate(me, EmptyRoster.SaysNothing)
        assertTrue(roster.tear(CloseReason.Normal))
        assertEquals(RosterUpdate.REFUSED, roster.update { setOf(ann) })
        assertEquals(setOf(me), roster.peers.value)
    }

    @Test
    fun onlyTheFirstTearCounts() {
        val roster = RosterGate(me, EmptyRoster.SaysNothing)
        assertTrue(roster.tear(CloseReason.Normal))
        assertFalse(roster.tear(CloseReason.Unreachable))
        assertEquals(SeamState.Torn(CloseReason.Normal), roster.state.value)
    }

    @Test
    fun ownIdIsAlwaysThereAndNeverAmongTheOthers() {
        val roster = RosterGate(me, EmptyRoster.Waits, setOf(me))
        assertIs<SeamState.Weaving>(roster.state.value, "a seam is no company for itself")
        roster.update { setOf(me, ann) }
        roster.update { others -> others.also { assertEquals(setOf(ann), it) } }
        roster.update { emptySet() }
        assertEquals(setOf(me), roster.peers.value)
    }

    @Test
    fun anEmptyRosterSaysNothingOfAHub() {
        val roster = RosterGate(me, EmptyRoster.SaysNothing)
        assertIs<SeamState.Woven>(roster.state.value)
        roster.update { setOf(ann) }
        assertEquals(RosterUpdate.TAKEN, roster.update { emptySet() })
        assertIs<SeamState.Woven>(roster.state.value)
    }

    @Test
    fun aSeamThatWaitsDoesSoEachTimeItIsAlone() {
        val roster = RosterGate(me, EmptyRoster.Waits)
        val seen = mutableListOf(roster.state.value)
        listOf(setOf(ann), setOf(ann, bob), emptySet(), setOf(bob)).forEach { now ->
            assertEquals(RosterUpdate.TAKEN, roster.update { now })
            seen += roster.state.value
        }
        assertEquals(
            listOf(SeamState.Weaving, SeamState.Woven, SeamState.Woven, SeamState.Weaving, SeamState.Woven),
            seen,
        )
    }

    @Test
    fun aSeamThatEndsDoesSoWithItsLastPeerAndTellsOneCaller() {
        val roster = RosterGate(me, ends, setOf(ann, bob))
        assertEquals(RosterUpdate.TAKEN, roster.update { it - ann })
        assertEquals(RosterUpdate.ENDED, roster.update { it - bob })
        assertEquals(RosterUpdate.REFUSED, roster.update { it - bob })
        assertEquals(SeamState.Torn(CloseReason.RemoteRequested), roster.state.value)
        assertFalse(roster.tear(CloseReason.Normal))
    }

    /** The roster can be emptied without an end, by a mesh whose app has frames left to read. The session was not over, and is not waiting. */
    @Test
    fun aSeamThatWaitsAndThenEndsWaitsOnlyForItsFirstPeer() {
        val waitsThenEnds = EmptyRoster.WaitsThenEnds(CloseReason.Unreachable)
        val roster = RosterGate(me, waitsThenEnds)
        val seen = mutableListOf(roster.state.value)
        roster.update { emptySet() }
        seen += roster.state.value
        listOf(setOf(ann), setOf(ann, bob)).forEach { now ->
            roster.update { now }
            seen += roster.state.value
        }
        assertEquals(RosterUpdate.TAKEN, roster.update(EmptyRoster.SaysNothing) { emptySet() })
        seen += roster.state.value
        roster.update { setOf(ann) }
        assertEquals(RosterUpdate.ENDED, roster.update { emptySet() })
        seen += roster.state.value
        assertEquals(
            listOf(SeamState.Weaving, SeamState.Weaving, SeamState.Woven, SeamState.Woven, SeamState.Woven, SeamState.Torn(CloseReason.Unreachable)),
            seen,
        )
        assertIs<SeamState.Woven>(RosterGate(me, waitsThenEnds, setOf(ann)).state.value, "it starts with somebody there")
    }

    @Test
    fun aSeamThatNobodyHasJoinedIsNotOver() {
        val roster = RosterGate(me, ends)
        assertEquals(RosterUpdate.TAKEN, roster.update { emptySet() })
        assertIs<SeamState.Woven>(roster.state.value)
    }

    @Test
    fun whoeverIsToldOfTheEndFindsTheRosterEmpty() = runTest {
        val roster = RosterGate(me, ends, setOf(ann))
        val atTheEnd = mutableListOf<Set<PeerId>>()
        // Unconfined, so it runs inside the write itself.
        val watcher = launch(UnconfinedTestDispatcher(testScheduler)) {
            roster.state.collect { if (it is SeamState.Torn) atTheEnd += roster.peers.value }
        }
        roster.update { emptySet() }
        assertEquals(listOf(setOf(me)), atTheEnd)
        watcher.cancel()
    }

    @Test
    fun aViewRepeatsNothingWhenOnlyTheOtherOneMoved() = runTest {
        val roster = RosterGate(me, EmptyRoster.SaysNothing)
        val rosters = mutableListOf<Set<PeerId>>()
        val states = mutableListOf<SeamState>()
        val watchers = listOf(
            launch(UnconfinedTestDispatcher(testScheduler)) { roster.peers.collect { rosters += it } },
            launch(UnconfinedTestDispatcher(testScheduler)) { roster.state.collect { states += it } },
        )
        roster.update { setOf(ann) }
        roster.update { emptySet() }
        roster.tear(CloseReason.Normal)
        assertEquals(listOf(setOf(me), setOf(me, ann), setOf(me)), rosters)
        assertEquals(listOf(SeamState.Woven, SeamState.Torn(CloseReason.Normal)), states)
        watchers.forEach { it.cancel() }
    }
}
