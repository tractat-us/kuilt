@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encoding.Decoder
import us.tractat.kuilt.crdt.BloomFilter
import us.tractat.kuilt.quilter.VersionRoom.Companion.NEVER_STOPS
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The older member joins when the newer ones have already written something that it cannot take, and
 * have collected the deltas of it (#4572). Then it never sees a delta that it cannot take, only
 * whole states, and it must not have one sent again for each later write.
 */
class LateOlderMemberTest {

    private val envelope = QuiltCodec(Entries.Serializer())

    /** What a late [older] member costs and holds. */
    private class Outcome(val writes: Int, val room: VersionRoom<Entries>, val collected: Boolean, val duringWrites: Int, val whenQuiet: Int) {
        val oldNotes get() = room.older.state.notes.values
    }

    private suspend fun TestScope.lateIn(newer: Build<Entries>, older: Build<Entries>, first: String): Outcome {
        val room = VersionRoom(this, older, newer).openWithoutOlder()
        fun VersionRoom<Entries>.Member.write(note: String) = quilter.mutate { it.plus(quilter.replica, note) }
        val writer = room.newer.first()
        writer.write(first)
        writer.write("plain, but before it came")
        room.settle()
        val collected = writer.quilter.pendingDeltasForTest.isEmpty()
        room.admitOlder()
        room.settle()
        val writes = 40 // all within one round, so no digest asks for a state
        val duringWrites = room.wholeStatesFromNewer {
            repeat(writes) {
                writer.write("small $it")
                room.settle()
            }
        }
        room.newer.last().write("from the other one")
        room.older.write("from the late one")
        room.rounds()
        val whenQuiet = room.wholeStatesFromNewer { room.rounds(60) }
        return Outcome(writes, room, collected, duringWrites, whenQuiet)
    }

    private fun assertCostsLittle(outcome: Outcome) = assertAll(
        { assertTrue(outcome.collected, "rig: no delta of it is left") },
        { assertTrue(outcome.oldNotes.none { it.startsWith(NEW) }, "none of it was taken: ${outcome.oldNotes}") },
        { assertTrue(outcome.duringWrites <= 1, "${outcome.duringWrites} whole states for ${outcome.writes} small writes") },
        { assertEquals(0, outcome.whenQuiet, "whole states in 60 quiet rounds") },
        { assertEquals(emptyMap(), outcome.room.older.quilter.pendingInboundForTest, "it keeps no delta that it can never apply") },
        { assertTrue("from the late one" in outcome.room.newer.first().state.notes.values, "the newer ones hear it") },
        { assertEquals(1, outcome.room.newer.map { it.state }.toSet().size, "and agree") },
    )

    @Test
    fun aLateMemberThatIsTooOldForAWholeStateIsNotSentItForEachWrite() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcome = lateIn(needingBuild(), older = Entries.build(), first = "$NEW thing")

        assertCostsLittle(outcome)
        assertTrue(outcome.room.older.quilter.peersAhead.value.isNotEmpty(), "and it says that it is too old")
    }

    @Test
    fun aLateMemberWhoseSerializerRefusesAWholeStateIsNotSentItForEachWrite() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcome = lateIn(Entries.build(), older = refusingBuild(), first = "$NEW thing")

        assertCostsLittle(outcome)
        assertEquals(emptySet(), outcome.room.older.quilter.peersAhead.value, "it is the app that is too old")
    }

    @Test
    fun aLateMemberThatCannotMergeAWholeStateIsNotSentItForEachWrite() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val older = Entries.build(Entries.Rules(failure = { note -> IllegalArgumentException(note).takeIf { note.startsWith(NEW) } }))

        assertCostsLittle(lateIn(Entries.build(), older, first = "$NEW thing"))
    }

    /** The same session with nothing in it that the late member cannot take. */
    @Test
    fun aLateMemberThatCanTakeItAllDoes() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcome = lateIn(needingBuild(), older = refusingBuild(), first = "plain")

        assertAll(
            { assertEquals(emptyList(), outcome.room.problems()) },
            { assertTrue(outcome.collected && outcome.duringWrites <= 1, "${outcome.duringWrites} whole states") },
        )
    }

    /** It stopped at a whole state, so a whole state that it can read has to end that. */
    @Test
    fun aLateMemberThatUpdatesTakesEverything() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val newer = needingBuild()
        var updated = false
        val older = Entries.build(reads = { if (updated) newer.reads(it) else it }, sends = { if (updated) newer.sends(it) else listOf(it) })
        val outcome = lateIn(newer, older, first = "$NEW thing")
        val before = outcome.oldNotes.any { it.startsWith(NEW) }

        updated = true
        val writer = outcome.room.newer.first().quilter
        writer.mutate { it.plus(writer.replica, "and one more") }

        assertAll(
            { assertTrue(!before, "rig: it had not got the new thing") },
            { assertEquals(emptyList(), outcome.room.problems()) },
        )
    }

    /** Two sizes of a filter cannot be merged, in either direction. Each side keeps its own. */
    @Test
    fun aRoomWithTwoSizesOfAFilterGoesOn() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        fun filters(size: Int) = Build(BloomFilter.create(size), BloomFilter.serializer())
        val room = VersionRoom(this, olderBuild = filters(100), newerBuild = filters(1_000)).open()
        repeat(3) { round ->
            room.all.forEach { member -> member.quilter.mutate { it.add("${member.name} $round") } }
            room.settle()
        }
        val problems = room.problems()
        fun VersionRoom<BloomFilter>.Member.holds(author: String) = (0..2).all { state.mightContain("$author $it") }

        assertAll(
            { assertTrue(room.newer.all { it.holds("new-1") && it.holds("new-2") }, "those of one size share") },
            { assertTrue(room.older.holds("old"), "the other keeps its own") },
            { assertTrue(problems.none { NEVER_STOPS in it }, "$problems") },
        )
    }

    /** A build whose states with a [NEW] note need a newer reader, and say so. */
    private fun needingBuild() = Entries.build(
        sends = { frame ->
            val message = envelope.decode(frame)
            listOf(envelope.encode(message.withState(change = { it }, needs = { if (isNew(it)) KNOWN_NEEDS + 1 else 0 })))
        },
        reads = { frame -> envelope.encode(envelope.decode(frame).withState(change = { it }, needs = { 0 })) },
    )

    /** A build whose app cannot read a [NEW] note. */
    private fun refusingBuild(): Build<Entries> {
        val plain = Entries.build()
        val refusing = object : KSerializer<Entries> by plain.serializer {
            override fun deserialize(decoder: Decoder): Entries = plain.serializer.deserialize(decoder).also { read ->
                if (read.notes.values.any { it.startsWith(NEW) }) throw SerializationException("a note this app does not know")
            }
        }
        return Build(plain.initial, refusing)
    }

    private fun isNew(state: ByteArray): Boolean = envelope.decodeState(state).notes.values.any { it.startsWith(NEW) }

    private companion object {
        const val NEW = "new:"
    }
}
