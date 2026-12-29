@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.VersionRoom.Companion.NEVER_STOPS
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Three members, one of them too old for something that one of the others writes, over links that
 * lose, delay and reorder, with members that join late (#4572).
 *
 * What the older one must hold at the end is told without asking its [Quilter]: every entry of an
 * author up to the first that it cannot read. There is one excuse. The author had collected some
 * deltas before the older one joined, and then none of its whole states came through while they
 * could still be read. A delta that was lost or late is no excuse.
 */
open class OlderMemberRandomTest {

    /** The last five are sessions that fail if an unreadable whole state always stops its author, or never does. */
    protected open val seeds: List<Int> = (1..12) + listOf(16, 18, 46, 52, 56)

    private val envelope = QuiltCodec(Entries.Serializer())

    /** The network between one member and the room. Frames overtake each other. */
    private class RoughSeam(private val delegate: Seam, private val random: Random, private val weather: Weather) : Seam by delegate {
        override val incoming: Flow<Swatch> = channelFlow {
            delegate.incoming.collect { frame ->
                if (random.nextDouble() < weather.loss) {
                    weather.lost++
                } else {
                    val late = if (weather.longestDelay == 0L) 0L else random.nextLong(weather.longestDelay)
                    launch {
                        delay(late)
                        send(frame)
                    }
                }
            }
        }
    }

    private class Weather {
        var loss = 0.0
        var longestDelay = 0L
        var lost = 0
    }

    private class Outcome(val seed: Int, val faults: List<String>, val statesPerRound: Double, val lost: Int, val joinedLate: Boolean, val stopped: Boolean)

    private suspend fun TestScope.session(seed: Int): Outcome {
        val random = Random(seed)
        val weather = Weather()
        val readStatesOf = mutableSetOf<ReplicaId>()
        val older = Entries.build(reads = { frame -> frame.also { readableStateIn(it)?.let(readStatesOf::add) } })
        val room = VersionRoom(this, older, needingBuild()) { RoughSeam(it, Random(random.nextInt()), weather) }
        room.openWithFirst()
        val steps = 60
        val olderComes = if (random.nextBoolean()) 0 else random.nextInt(steps / 2)
        val secondComes = if (random.nextBoolean()) 0 else random.nextInt(steps / 2)
        val newThing = random.nextInt(steps)
        val collectedBefore = mutableMapOf<VersionRoom<Entries>.Member, Long>()
        fun VersionRoom<Entries>.Member.write(note: String) = quilter.mutate { it.plus(quilter.replica, note) }

        repeat(steps) { step ->
            if (step == secondComes) room.admitSecond()
            if (step == olderComes) {
                room.newer.forEach { collectedBefore[it] = it.collected() }
                room.admitOlder()
            }
            testScheduler.runCurrent() // so that nobody writes before it knows who is there: such a write is no delta
            if (random.nextInt(4) == 0) {
                weather.loss = listOf(0.0, 0.3, 1.0).random(random)
                weather.longestDelay = listOf(0L, 100L, 20_000L).random(random)
            }
            if (step == newThing) room.newer.first().write("$NEW thing")
            repeat(random.nextInt(4)) {
                val writers = if (step >= olderComes) room.all else room.newer
                writers.random(random).write("plain $step $it")
            }
            testScheduler.advanceTimeBy(random.nextLong(60_000))
            testScheduler.runCurrent()
        }
        weather.loss = 0.0
        weather.longestDelay = 0L
        room.rounds(QUIET)
        val faults = room.problems().filter { NEVER_STOPS in it } + room.newer.flatMap { room.lacks(it, hadCollected = (collectedBefore[it] ?: 0L) > 0L && it.quilter.replica !in readStatesOf) } +
            listOf("the newer ones disagree").filter { room.newer.map { it.state }.toSet().size > 1 } +
            listOf("the older one's writes are lost").filter { room.lostOfOlder() }
        room.close()
        return Outcome(
            seed,
            faults,
            room.newer.sumOf { it.sentKinds.count { kind -> kind in VersionRoom.WHOLE_STATES } } / (steps / 2.0 + 3 * QUIET),
            weather.lost,
            joinedLate = olderComes > 0 && collectedBefore.values.any { it > 0 },
            stopped = room.newer.first().state.notes.values.any { it.startsWith(NEW) },
        )
    }

    /** Whose whole state [frame] is, if this build can read it. */
    private fun readableStateIn(frame: ByteArray): ReplicaId? = when (val message = envelope.decode(frame)) {
        is QuiltMessage.FullState -> message.sender.takeIf { message.needs == 0 }
        is QuiltMessage.StateReply -> message.sender.takeIf { message.needs == 0 }
        else -> null
    }

    /** The last of this member's deltas that it no longer keeps. */
    private fun VersionRoom<Entries>.Member.collected(): Long =
        (quilter.pendingDeltasForTest.keys.minOrNull() ?: state.next(quilter.replica).seq) - 1

    /** The first that the older member lacks of [author]'s, if it has no excuse for it. Each write is one delta, so a dot has its delta's number. */
    private fun VersionRoom<Entries>.lacks(author: VersionRoom<Entries>.Member, hadCollected: Boolean): List<String> {
        val written = author.state.notes.filterKeys { it.replica == author.quilter.replica }
        val firstLacking = written.keys.filter { it !in older.state.notes }.minByOrNull(Dot::seq) ?: return emptyList()
        val somethingNew = author.state.notes.values.any { it.startsWith(NEW) }
        val excused = written.getValue(firstLacking).startsWith(NEW) || (somethingNew && hadCollected)
        return if (excused) emptyList() else listOf("lacks ${author.name}'s $firstLacking of ${written.size}")
    }

    private fun VersionRoom<Entries>.lostOfOlder(): Boolean =
        older.state.notes.keys.filter { it.replica == older.quilter.replica }.any { dot -> newer.any { dot !in it.state.notes } }

    @Test
    fun theOlderMemberHoldsEveryDeltaItCanReadWhateverTheNetworkDoes() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcomes = seeds.map { session(it) }

        assertAll(
            { assertEquals(emptyList(), outcomes.filter { it.faults.isNotEmpty() }.map { "seed ${it.seed}: ${it.faults}" }) },
            { assertEquals(emptyList(), outcomes.filter { it.statesPerRound > MOST_STATES }.map { "seed ${it.seed}: ${it.statesPerRound} whole states a round" }) },
            { assertTrue(outcomes.count { it.lost > 20 } > seeds.size / 2, "rig: frames are lost") },
            { assertTrue(outcomes.count { it.joinedLate } > seeds.size / 5, "rig: some join when deltas are gone") },
            { assertTrue(outcomes.all { it.stopped }, "rig: something new is written") },
        )
    }

    /** A build whose states with a [NEW] note need a newer reader, and say so. Most frames hold none, and pass as they are. */
    private fun needingBuild() = Entries.build(
        sends = { frame -> listOf(if (NEW in frame.decodeToString()) needing(frame, KNOWN_NEEDS + 1) else frame) },
        reads = { frame -> if (NEW in frame.decodeToString()) needing(frame, 0) else frame },
    )

    private fun needing(frame: ByteArray, needs: Int): ByteArray =
        envelope.encode(envelope.decode(frame).withState(change = { it }, needs = { needs }))

    private companion object {
        const val NEW = "new:"
        const val QUIET = 20

        /** In a session as a whole. One a round is what a busy room costs ([Quilter] asks when a digest shows it). */
        const val MOST_STATES = 2.0
    }
}
