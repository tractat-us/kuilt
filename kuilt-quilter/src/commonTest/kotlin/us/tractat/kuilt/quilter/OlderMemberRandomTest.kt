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
 * lose, delay and reorder, with members that join late, and that leave and come back (#4572).
 *
 * What the older one must hold at the end is told without asking its [Quilter]: every entry of an
 * author up to the first that it cannot read. There is one excuse. The two were apart, because one of
 * them had not joined yet or was away, and when they met the author had collected deltas that the
 * older one lacked. After that, none of its whole states came through while they could still be read.
 * An author collects such a delta once it has not heard the older one for [QuilterConfig.evictionAfter]
 * and finds it gone. A delta that was lost or late is no excuse, and nor is an absence in which
 * nothing was missed.
 */
abstract class OlderMemberSessions {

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

    private class Outcome(
        val seed: Int,
        val faults: List<String>,
        val statesPerRound: Double,
        val deltasPerWrite: Double,
        val lost: Int,
        val joinedLate: Boolean,
        val longAbsences: Int,
        val stopped: Boolean,
    )

    /** The older member and one author: since when they are apart, and whether the older one missed something for good. */
    private class Contact(var apartSince: Long?, var haveMet: Boolean = false, var missed: Boolean = false)

    private suspend fun TestScope.session(seed: Int): Outcome {
        val random = Random(seed)
        val weather = Weather()
        val contacts = mutableMapOf<ReplicaId, Contact>()
        var tooNew = 0
        val older = Entries.build(reads = { frame ->
            wholeStateIn(frame)?.let { (author, needs) ->
                if (needs == 0) contacts[author]?.missed = false else tooNew++
            }
            frame
        })
        val room = VersionRoom(this, older, needingBuild(), comesAndGoes = true) { RoughSeam(it, Random(random.nextInt()), weather) }
        room.openWithFirst()
        val steps = 60
        val olderComes = if (random.nextBoolean()) 0 else random.nextInt(steps / 2)
        val secondComes = if (random.nextBoolean()) 0 else random.nextInt(steps / 2)
        val newThing = random.nextInt(if (random.nextBoolean()) steps else 10)
        val quiet = random.nextBoolean() // then one burst can weigh more than all the rest
        val writesAlone = random.nextBoolean()
        var writes = 0
        var longAbsences = 0
        var absent: VersionRoom<Entries>.Member? = null
        var returns = 0L
        var olderIsHere = false
        var since = 0L

        fun VersionRoom<Entries>.Member.write(note: String) {
            if (this in room.newer) writes++
            quilter.mutate { it.plus(quilter.replica, note) }
            testScheduler.runCurrent() // or several writes would go out as one delta
        }
        fun part(author: VersionRoom<Entries>.Member) {
            contacts.getOrPut(author.quilter.replica) { Contact(null) }.apply { apartSince = apartSince ?: testScheduler.currentTime }
        }
        fun meet(author: VersionRoom<Entries>.Member) {
            val contact = contacts.getOrPut(author.quilter.replica) { Contact(null) }
            val long = contact.apartSince?.let { testScheduler.currentTime - it >= FORGOTTEN } == true
            contact.apartSince = null
            if (author.collected() > (if (contact.haveMet) room.heldOf(author) else 0)) contact.missed = true
            if (long && contact.haveMet) longAbsences++
            contact.haveMet = true
        }
        fun comesBack() {
            val back = absent ?: return
            absent = null
            back.away = false
            if (olderIsHere) (if (back in room.newer) listOf(back) else room.newer).forEach { meet(it) }
            testScheduler.runCurrent()
        }

        repeat(steps) { step ->
            olderIsHere = step > olderComes
            if (step == secondComes) {
                room.admitSecond()
                if (olderIsHere && absent != room.older) meet(room.newer.last())
            }
            if (step == olderComes) {
                comesBack()
                room.newer.forEach { meet(it) }
                room.admitOlder()
            }
            testScheduler.runCurrent() // so that nobody writes before it knows who is there: such a write is no delta
            if (random.nextInt(6) == 0) {
                weather.loss = listOf(0.0, 0.1, 0.3, 1.0).random(random)
                weather.longestDelay = listOf(0L, 100L, 20_000L).random(random)
            }
            val here = if (step >= olderComes) room.all else room.newer
            if (absent != null && testScheduler.currentTime >= returns) comesBack()
            if (absent == null && here.size > 1 && random.nextInt(12) == 0) {
                val leaver = here.random(random)
                absent = leaver
                returns = testScheduler.currentTime + random.nextLong(LONGEST_ABSENCE)
                leaver.away = true
                (if (leaver in room.newer) listOf(leaver) else room.newer).forEach { part(it) }
                testScheduler.runCurrent()
            }
            if (step == newThing) {
                room.newer.first().write("$NEW thing")
                since = testScheduler.currentTime
            }
            val writers = here.filter { writesAlone || it != absent }
            repeat(random.nextInt(if (quiet) 2 else 4)) { writers.random(random).write("plain $step $it") }
            if (random.nextInt(if (quiet) 40 else 15) == 0) writers.random(random).let { busy -> repeat(if (quiet) 90 else 40) { busy.write("burst $step $it") } }
            testScheduler.advanceTimeBy(random.nextLong(60_000))
            testScheduler.runCurrent()
        }
        comesBack()
        weather.loss = 0.0
        weather.longestDelay = 0L
        room.rounds(QUIET)
        val faults = room.problems().filter { NEVER_STOPS in it } +
            room.newer.flatMap { room.lacks(it, missedSome = contacts[it.quilter.replica]?.missed == true) } +
            listOf("the newer ones disagree").filter { room.newer.map { it.state }.toSet().size > 1 } +
            listOf("the older one's writes are lost").filter { room.lostOfOlder() }
        room.close()
        val sent = room.newer.flatMap { it.sentKinds }
        return Outcome(
            seed,
            faults,
            statesPerRound = (tooNew - room.older.sentKinds.count { it in VersionRoom.WHOLE_STATES }) * 60_000.0 / (testScheduler.currentTime - since),
            deltasPerWrite = sent.count { it == "delta" } / writes.toDouble(),
            weather.lost,
            joinedLate = olderComes > 0,
            longAbsences,
            stopped = room.newer.first().state.notes.values.any { it.startsWith(NEW) },
        )
    }

    /** How many of [author]'s entries the older member holds without a gap. */
    private fun VersionRoom<Entries>.heldOf(author: VersionRoom<Entries>.Member): Long =
        generateSequence(1L) { it + 1 }.first { Dot(author.quilter.replica, it) !in older.state.notes } - 1

    /** Whose whole state [frame] is, and what a reader has to know. */
    private fun wholeStateIn(frame: ByteArray): Pair<ReplicaId, Int>? = when (val message = envelope.decode(frame)) {
        is QuiltMessage.FullState -> message.sender to message.needs
        is QuiltMessage.StateReply -> message.sender to message.needs
        else -> null
    }

    /** The last of this member's deltas that it no longer keeps. */
    private fun VersionRoom<Entries>.Member.collected(): Long =
        (quilter.pendingDeltasForTest.keys.minOrNull() ?: state.next(quilter.replica).seq) - 1

    /** The first that the older member lacks of [author]'s, if it has no excuse for it. Each write is one delta, so a dot has its delta's number. */
    private fun VersionRoom<Entries>.lacks(author: VersionRoom<Entries>.Member, missedSome: Boolean): List<String> {
        val written = author.state.notes.filterKeys { it.replica == author.quilter.replica }
        val firstLacking = written.keys.filter { it !in older.state.notes }.minByOrNull(Dot::seq) ?: return emptyList()
        val somethingNew = author.state.notes.values.any { it.startsWith(NEW) }
        val excused = written.getValue(firstLacking).startsWith(NEW) || (somethingNew && missedSome)
        return if (excused) emptyList() else listOf("lacks ${author.name}'s $firstLacking of ${written.size}")
    }

    private fun VersionRoom<Entries>.lostOfOlder(): Boolean =
        older.state.notes.keys.filter { it.replica == older.quilter.replica }.any { dot -> newer.any { dot !in it.state.notes } }

    /** One session for each of [seeds]. A slow CI runner does four a second, so keep to about thirty in one test. */
    protected fun holdsInSessions(seeds: List<Int>) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcomes = seeds.map { session(it) }

        assertAll(
            { assertEquals(emptyList(), outcomes.filter { it.faults.isNotEmpty() }.map { "seed ${it.seed}: ${it.faults}" }) },
            { assertEquals(emptyList(), outcomes.filter { it.statesPerRound > MOST_STATES }.map { "seed ${it.seed}: ${it.statesPerRound} unreadable states a round" }) },
            { assertEquals(emptyList(), outcomes.filter { it.deltasPerWrite > MOST_DELTAS }.map { "seed ${it.seed}: ${it.deltasPerWrite} deltas a write" }) },
            { assertTrue(outcomes.count { it.lost > 20 } > seeds.size / 2, "rig: frames are lost") },
            { assertTrue(outcomes.count { it.joinedLate } > seeds.size / 5, "rig: some join when deltas are gone") },
            { assertTrue(outcomes.sumOf { it.longAbsences } > seeds.size / 3, "rig: some are away for long") },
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

        /** [QuilterConfig.evictionAfter], in milliseconds. */
        val FORGOTTEN = QuilterConfig().evictionAfter.inWholeMilliseconds
        const val LONGEST_ABSENCE = 900_000L

        /**
         * Those that the older member gets and cannot read, but for one for each whole state of its own,
         * which draws one in answer. One a round is what a busy room costs ([Quilter] asks when a digest
         * shows it). A burst over a slow link costs more, once: until the first one comes, each delta
         * behind a gap asks for one.
         */
        const val MOST_STATES = 1.0

        /** New ones and replays. Three of ten frames can be lost for a long time, and a replay is lost as easily. */
        const val MOST_DELTAS = 7.0
    }
}

class OlderMemberRandomTest : OlderMemberSessions() {

    /** Some of these fail if an unreadable whole state always stops its author or never does, and if replays have no pause. */
    @Test
    fun theOlderMemberHoldsEveryDeltaItCanReadWhateverTheNetworkDoes() = holdsInSessions((1..8).toList())

    /** They fail if an evicted author's place is forgotten (34, 36, 43), or if a sender ignores [QuiltMessage.Resend.deltasOnly] (119, 138). */
    @Test
    fun soItDoesInTheSessionsThatOnceFailed() = holdsInSessions(listOf(34, 36, 43, 119, 138))
}
