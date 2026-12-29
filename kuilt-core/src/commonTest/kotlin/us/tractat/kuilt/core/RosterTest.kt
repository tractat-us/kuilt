package us.tractat.kuilt.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RosterTest {
    private val a = PeerId("a")
    private val b = PeerId("b")
    private val c = PeerId("c")

    @Test
    fun itAlwaysHasThisPeer() {
        assertEquals(setOf(a), Roster(a))
        assertEquals(setOf(a), Roster(a, setOf(a)))
        assertEquals(setOf(b), Roster(a, setOf(a, b)).others)
        assertEquals(2, Roster(a, setOf(a, b)).size)
        assertTrue(a in Roster(a) && b !in Roster(a))
    }

    @Test
    fun itEqualsAnySetWithTheSameMembersBothWaysRound() {
        val roster = Roster(a, setOf(b, c))
        for (same in listOf<Set<PeerId>>(setOf(a, b, c), linkedSetOf(c, b, a), hashSetOf(b, a, c), listOf(a, b, c).toSet(), Roster(b, setOf(a, c)), buildSet { add(c); add(a); add(b) })) {
            assertTrue(roster == same, "roster == ${same::class}")
            assertTrue(same == roster, "${same::class} == roster")
            assertEquals(roster.hashCode(), same.hashCode())
        }
        for (one in listOf<Set<PeerId>>(setOf(a), hashSetOf(a))) assertTrue(one == Roster(a) && Roster(a) == one)
        for (other in listOf<Set<PeerId>>(setOf(a, b), setOf(a, b, PeerId("d")), emptySet(), Roster(a, setOf(b)))) {
            assertNotEquals(roster, other)
            assertNotEquals(other, roster as Set<PeerId>)
        }
        assertFalse(roster.equals(listOf(a, b, c)))
    }

    @Test
    fun aFlowDropsAnEqualRosterAndKeepsTheOldSelf() {
        val first = Roster(a, setOf(b))
        val flow = MutableStateFlow(first)
        flow.value = Roster(b, setOf(a))
        assertSame(first, flow.value)
    }

    @Test
    fun aFlowOfRostersIsAFlowOfSets() {
        val peers: StateFlow<Set<PeerId>> = MutableStateFlow(Roster(a))
        assertEquals(setOf(a), peers.value)
    }

    @Test
    fun whatIsMadeFromOneIsAPlainSet() {
        val roster = Roster(a, setOf(b))
        assertEquals(setOf(b), roster - a)
        assertFalse((roster + c) is Roster)
        assertEquals(setOf("a", "b"), roster.map { it.value }.toSet())
        assertIs<Set<PeerId>>(roster)
    }

    @Test
    fun itKeepsACopy() {
        val others = mutableSetOf(b)
        val roster = Roster(a, others)
        others += c
        assertEquals(setOf(a, b), roster)
    }

    @OptIn(CoreInternalApi::class)
    @Test
    fun aRegistryThatDropsThisPeerDoesNotRepeatTheRoster() = runTest(UnconfinedTestDispatcher()) {
        val registry = MutableStateFlow(setOf(a, b))
        val seen = mutableListOf<Roster>()
        val collecting = launch { registry.asRosterOf(a).toList(seen) }
        registry.value = setOf(b)
        registry.value = setOf(b, c)
        assertEquals<List<Set<PeerId>>>(listOf(setOf(a, b), setOf(a, b, c)), seen)
        collecting.cancel()
    }
}
