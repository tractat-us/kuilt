@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.LiveAdmission
import us.tractat.kuilt.session.LeaveReason
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Random histories of a room, heard two ways, as in `docs/superpowers/formal/host-statements`: over a network
 * that repeats, reorders and withholds what the host said, and over the one the host really has. The judge is
 * held to two things that share no code with it:
 *
 * - [PlainMember], which remembers everything and works out what to believe from the start each time;
 * - the host's own history, by the model's properties of the same names.
 */
class HostStatementWalkTest {
    @Test
    fun designSafeWhateverIsRepeatedReorderedOrWithheld() = runTest {
        val reached = Reached()
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val walk = Walk("seed $seed", reached)
            repeat(STEPS) {
                when (random.nextInt(20)) {
                    0, 1, 2 -> walk.host.somethingHappens(random)
                    3 -> if (random.nextInt(4) == 0) walk.host.restart()
                    4 -> walk.sayHello()
                    5, 6 -> walk.host.answerTo(walk.helloCount)?.let { walk.answers += it }
                    7, 8 -> if (walk.answers.isNotEmpty()) walk.take(walk.answers.random(random))
                    else -> if (walk.host.said.isNotEmpty()) walk.take(walk.host.said.random(random))
                }
            }
        }
        reached.assertAll()
    }

    @Test
    fun designAtRestAMemberBelievesWhatItsHostHolds() = runTest {
        val reached = Reached()
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val walk = Walk("seed $seed", reached)
            val link = Link(walk)
            repeat(STEPS) {
                when (random.nextInt(20)) {
                    0, 1, 2, 3, 4 -> walk.host.somethingHappens(random)
                    5 -> if (random.nextInt(4) == 0) link.hostRestarts()
                    6 -> if (random.nextInt(3) == 0) walk.sayHello()
                    7 -> if (random.nextInt(3) == 0) link.drop()
                    8, 9, 10 -> link.hostAnswers()
                    else -> link.deliverOne(random)
                }
            }
            if (walk.helloCount == 0 || link.down) walk.sayHello()
            link.hostAnswers()
            while (link.deliverOne(random)) Unit
            assertEquals(walk.host.othersHere(), walk.room.members, walk.name)
        }
        reached.assertAll()
    }

    private companion object {
        const val SEEDS = 600
        const val STEPS = 120
    }
}

/** How often the walks came to each thing they are for. A walk that never does proves nothing about it. */
private class Reached {
    private val counts = Situation.entries.associateWith { 0 }.toMutableMap()

    enum class Situation { Added, Dropped, Unobserved, Paused, Unpaused, Held, Noted, Refused, Resumed, Readmitted, Returned, EarlyNotice }

    fun note(situation: Situation) {
        counts[situation] = counts.getValue(situation) + 1
    }

    fun note(verdicts: List<HostVerdict>) {
        for (verdict in verdicts) when (verdict) {
            is HostVerdict.Added -> note(Situation.Added)
            is HostVerdict.Dropped -> note(if (verdict.reason == LeaveReason.Unobserved) Situation.Unobserved else Situation.Dropped)
            is HostVerdict.Paused -> note(Situation.Paused)
            is HostVerdict.Unpaused -> note(Situation.Unpaused)
            HostVerdict.Held -> note(Situation.Held)
            HostVerdict.Noted -> note(Situation.Noted)
            is HostVerdict.Refused -> note(Situation.Refused)
            is HostVerdict.Seated -> when (verdict.how) {
                Seating.Admitted -> Unit
                Seating.Resumed -> note(Situation.Resumed)
                Seating.Readmitted -> note(Situation.Readmitted)
            }
            is HostVerdict.SeatTaken, HostVerdict.SayHelloAgain -> throw AssertionError("no walk does this: $verdict")
        }
        if (verdicts.size == 2 && verdicts[0] is HostVerdict.Added) note(Situation.EarlyNotice)
    }

    fun assertAll() = assertEquals(emptyList(), Situation.entries.filter { counts.getValue(it) < 20 }, "reached too rarely: $counts")
}

/** One statement: the signed one for the judge, and what it says for the reference. */
private class Said(val signed: HostSaid, val plain: Plain)

private class Answer(val signed: CheckedWelcome, val plain: Plain.Welcome, val ended: Set<Pair<Int, Long>>)

/** The watcher, its room, the reference, and the checks after each thing heard. */
private class Walk(val name: String, private val reached: Reached) {
    val host = RoomHost()
    val room = ShownRoster()
    val answers = ArrayList<Answer>()
    private val judge = HostStatementJudge(PeerId(WATCHER))
    private val plain = PlainMember()

    var helloCount = 0
        private set
    private var answered: Answer? = null
    private var held = ArrayList<Plain.Notice>()
    private val seenLeft = HashSet<Pair<Int, Long>>()
    private val lastTaken = HashMap<Pair<Int, Long>, Int>()

    val waiting: Boolean get() = helloCount > 0 && answered?.plain?.hello != helloCount

    fun sayHello() {
        helloCount++
        judge.saidHello(hello(helloCount))
        judge.answered(setOf(StatementHost().signer))
        plain.heard += Plain.Hello(helloCount)
        held = ArrayList()
    }

    fun take(answer: Answer) {
        val taken = waiting && answer.plain.hello == helloCount
        val before = room.members.size
        var droppedByRun = 0
        val verdicts = apply(judge.welcomed(answer.signed), answer.plain)
        assertEquals(taken, verdicts.first() is HostVerdict.Seated, "$name: $verdicts")
        if (taken) {
            // A seat ends with its run, so whoever a new run drops is gone.
            if (answered?.plain?.run != answer.plain.run) droppedByRun = before
            answered = answer
            held.filter { it.run == answer.plain.run }.forEach(::sawLeave)
            held = ArrayList()
        }
        check(verdicts, droppedByRun)
    }

    fun take(said: Said) {
        val wasWaiting = waiting
        val refusedUnchecked = judge.whyNot(said.signed.claim) != null
        val verdicts = apply(judge.hear(said.signed), said.plain)
        assertEquals(refusedUnchecked, verdicts.first() is HostVerdict.Refused, "$name: whyNot refuses what hear refuses, and nothing else: $verdicts")
        val notice = said.plain as? Plain.Notice
        if (notice != null) {
            if (wasWaiting) held += notice else if (notice.run == answered?.plain?.run) sawLeave(notice)
            if (!wasWaiting && verdicts.single().let { it is HostVerdict.Paused || it is HostVerdict.Unpaused }) noStaleNotice(notice)
        }
        check(verdicts)
    }

    private fun apply(verdicts: List<HostVerdict>, heard: Plain): List<HostVerdict> {
        plain.heard += heard
        reached.note(verdicts)
        return room.apply(verdicts)
    }

    private fun sawLeave(notice: Plain.Notice) {
        if (notice.leaves) seenLeft += notice.run to notice.admission
    }

    private fun noStaleNotice(notice: Plain.Notice) {
        val id = notice.run to notice.admission
        val listed = answered?.plain?.live?.get(notice.admission) ?: 0
        assertEquals(notice.admission, room.members[notice.peer]?.admission, "$name: NoStaleNotice, $notice is about another admission")
        assertTrue(notice.number >= listed && notice.number > (lastTaken[id] ?: 0), "$name: NoStaleNotice, $notice is old")
        lastTaken[id] = notice.number
    }

    private fun check(verdicts: List<HostVerdict>, droppedByRun: Int = 0) {
        val shown = room.members
        val believed = plain.believes()
        // The history is long, so it is written out only for a failure.
        if (believed != shown) assertEquals(believed, shown, "$name: the reference believes otherwise, after $verdicts\n${plain.heard.joinToString("\n")}")
        val run = answered?.plain?.run ?: return
        val ids = shown.values.map { run to it.admission }
        if (shown.any { (peer, member) -> seenLeft.any { it.first == run && it.second < member.admission && host.peerOf(it) == peer } }) reached.note(Reached.Situation.Returned)
        assertEquals(emptySet(), seenLeft.intersect(ids.toSet()), "$name: NoReturn")
        assertEquals(emptySet(), answered?.ended.orEmpty().intersect(ids.toSet()), "$name: NoGhost")
        for (dropped in verdicts.filterIsInstance<HostVerdict.Dropped>().drop(droppedByRun)) {
            assertTrue(!host.holds(run, dropped.admission), "$name: NoFalseLeave, $dropped")
        }
    }
}

/** The host as it is: who is in the room, and what it has said. */
private class RoomHost {
    private class Seat(val run: Int, val number: Long, val peer: String, var notices: Int = 0, var pausedUntil: Long? = null, var here: Boolean = true)

    val said = ArrayList<Said>()

    /** Told of each thing said about somebody else, as it is said. */
    var onSaid: (Said) -> Unit = {}

    private var run = 1
    private var admitted = 0L
    private var deadline = 0L
    private var lastAnswered = 0
    private val seats = ArrayList<Seat>()
    private val signer get() = StatementHost(run)
    private val here get() = seats.filter { it.here }
    private val others get() = here.filter { it.peer != WATCHER }

    fun othersHere(): Map<String, Shown> = others.associate { it.peer to Shown(it.number, it.pausedUntil) }

    fun holds(run: Int, admission: Long): Boolean = here.any { it.run == run && it.number == admission }

    fun peerOf(id: Pair<Int, Long>): String = seats.first { it.run == id.first && it.number == id.second }.peer

    suspend fun somethingHappens(random: Random) {
        val absent = PEERS - here.map { it.peer }.toSet()
        val seat = here.randomOrNull(random)
        when {
            seat == null || (absent.isNotEmpty() && random.nextInt(3) == 0) -> seat(absent.random(random))
            random.nextInt(3) == 0 -> {
                seat.here = false
                // Nobody takes the watcher's own seat over, as that ends the walk.
                val news = if (seat.peer == WATCHER) News.Left else listOf(News.Left, News.Expired, News.Superseded("other")).random(random)
                notify(seat, news)
            }
            else -> {
                seat.pausedUntil = if (seat.pausedUntil == null || random.nextInt(4) == 0) ++deadline else null
                notify(seat, seat.pausedUntil?.let(News::Paused) ?: News.Unpaused)
            }
        }
    }

    fun restart() {
        run++
        admitted = 0
        seats.forEach { it.here = false }
    }

    /** Answers the watcher's `Hello` number [hello], or `null` when it has. */
    suspend fun answerTo(hello: Int): Answer? {
        if (hello == lastAnswered) return null
        lastAnswered = hello
        val own = here.firstOrNull { it.peer == WATCHER } ?: seat(WATCHER)
        val live = others.map { LiveAdmission(it.number, it.notices) }
        return Answer(
            signer.welcome(hello(hello), own.number, admitted, *live.toTypedArray()),
            Plain.Welcome(hello, run, admitted, live.associate { it.number to it.lastNotice }),
            ended = seats.filterNot { it.here }.map { it.run to it.number }.toSet(),
        )
    }

    /** What a burst says of admission [number] when it comes to it: its entry, and its last notice if it has one. */
    suspend fun sayAgain(number: Long): List<Said> {
        val seat = others.firstOrNull { it.number == number } ?: return emptyList()
        val news = seat.pausedUntil?.let(News::Paused) ?: News.Unpaused
        return listOfNotNull(entry(seat), if (seat.notices > 0) notice(seat, news) else null)
    }

    private suspend fun seat(peer: String): Seat {
        val seat = Seat(run, ++admitted, peer).also { seats += it }
        say(seat, entry(seat))
        return seat
    }

    private suspend fun notify(seat: Seat, news: News) {
        seat.notices++
        say(seat, notice(seat, news))
    }

    private fun say(about: Seat, what: Said) {
        said += what
        if (about.peer != WATCHER) onSaid(what)
    }

    private suspend fun entry(seat: Seat) = Said(signer.entry(seat.number, seat.peer), Plain.Entry(run, seat.number, seat.peer))

    private suspend fun notice(seat: Seat, news: News) = Said(
        signer.notice(seat.number, seat.peer, seat.notices, news),
        Plain.Notice(run, seat.number, seat.peer, seat.notices, (news as? News.Paused)?.untilEpochMillis, leaves = news !is News.Paused && news != News.Unpaused),
    )

    private companion object {
        val PEERS = listOf("ann", "bob", "cat")
    }
}

/**
 * The network the host has: a lane, in order, for what happens once the watcher is a member, and a burst that
 * answers its `Hello`. The two interleave, and a dropped link loses both.
 */
private class Link(private val walk: Walk) {
    private val lane = ArrayDeque<Said>()

    /** Each step makes what it sends when its turn comes, so the lane can go between. */
    private val burst = ArrayDeque<BurstStep>()
    private var member = false

    var down = false
        private set
    private var hellosAtDrop = 0

    private sealed interface BurstStep {
        class Send(val said: Said) : BurstStep
        class Welcome(val answer: Answer) : BurstStep
        class Describe(val run: Int, val admission: Long) : BurstStep
    }

    init {
        walk.host.onSaid = { if (member) lane += it }
    }

    fun drop() {
        if (walk.helloCount == 0) return
        lane.clear()
        burst.clear()
        down = true
        hellosAtDrop = walk.helloCount
    }

    fun hostRestarts() {
        walk.host.restart()
        member = false
        drop()
    }

    suspend fun hostAnswers() {
        if (walk.helloCount == 0 || (down && walk.helloCount == hellosAtDrop)) return
        val answer = walk.host.answerTo(walk.helloCount) ?: return
        down = false
        member = true
        burst += BurstStep.Welcome(answer)
        for (admission in answer.plain.live.keys.sorted()) burst += BurstStep.Describe(answer.plain.run, admission)
    }

    /** Delivers one frame from the lane or the burst. False when both are empty. */
    suspend fun deliverOne(random: Random): Boolean {
        if (lane.isEmpty() && burst.isEmpty()) return false
        if (burst.isEmpty() || (lane.isNotEmpty() && random.nextBoolean())) {
            walk.take(lane.removeFirst())
            return true
        }
        when (val step = burst.removeFirst()) {
            is BurstStep.Send -> walk.take(step.said)
            is BurstStep.Welcome -> walk.take(step.answer)
            is BurstStep.Describe -> burst.addAll(0, walk.host.sayAgain(step.admission).map(BurstStep::Send))
        }
        return true
    }
}

/** What was heard, as plain numbers. */
private sealed interface Plain {
    data class Hello(val number: Int) : Plain

    /** [live] is each listed admission and its last notice. */
    data class Welcome(val hello: Int, val run: Int, val admitted: Long, val live: Map<Long, Int>) : Plain

    data class Entry(val run: Int, val admission: Long, val peer: String) : Plain

    data class Notice(val run: Int, val admission: Long, val peer: String, val number: Int, val pausedUntil: Long?, val leaves: Boolean) : Plain
}

/**
 * A member that never forgets. It keeps all it ever [heard], and works out what to believe by going through it
 * from the start: first it puts each `Welcome` before what was held for it, then it writes out by name every
 * admission that can no longer come.
 *
 * Written from the design's prose, and slow. It shares nothing with [HostStatementJudge], which keeps one
 * number where this keeps every one.
 */
private class PlainMember {
    val heard = ArrayList<Plain>()

    fun believes(): Map<String, Shown> {
        val told = inOrderOfJudging()
        val run = told.filterIsInstance<Plain.Welcome>().lastOrNull()?.run ?: return emptyMap()
        val from = told.indexOfFirst { it is Plain.Welcome && it.run == run }

        val never = HashSet<Long>()
        val awaited = HashSet<Long>()
        val here = HashMap<Long, String>()
        var listed = emptyMap<Long, Int>()
        val notices = HashMap<Long, List<Plain.Notice>>()

        // Whoever was admitted up to [last], and is neither here nor awaited, is gone or was passed over.
        fun closeUpTo(last: Long) {
            never += (1..last).filter { it !in here && it !in awaited }
        }

        for (one in told.drop(from)) when (one) {
            is Plain.Hello -> Unit
            is Plain.Welcome -> {
                listed = one.live
                here.keys.removeAll { it <= one.admitted && it !in one.live }
                awaited.clear()
                awaited += one.live.keys.filter { it !in here }
                // One passed over, because its entry was lost with a link, is live after all.
                never -= one.live.keys
                notices.keys.removeAll { it !in here }
                closeUpTo(one.admitted)
            }
            is Plain.Entry -> {
                val sameName = here.filterValues { it == one.peer }.keys
                if (one.run != run || one.admission in never || one.admission in here || sameName.any { it > one.admission }) continue
                here.keys.removeAll(sameName)
                never += sameName
                awaited -= one.admission
                here[one.admission] = one.peer
                closeUpTo(one.admission)
            }
            is Plain.Notice -> {
                if (one.run != run || one.admission in never) continue
                if (one.leaves) {
                    here -= one.admission
                    awaited -= one.admission
                    closeUpTo(one.admission)
                } else if ((one.admission in here || one.admission in awaited) && one.number >= (listed[one.admission] ?: 0)) {
                    notices[one.admission] = notices[one.admission].orEmpty() + one
                }
            }
        }
        return here.entries.associate { (admission, peer) ->
            peer to Shown(admission, notices[admission].orEmpty().maxByOrNull { it.number }?.pausedUntil)
        }
    }

    /** What was judged, in the order it was: what no `Welcome` has answered for is left out. */
    private fun inOrderOfJudging(): List<Plain> {
        val told = ArrayList<Plain>()
        var held: MutableList<Plain>? = null
        var latest = 0
        for (one in heard) {
            val holding = held
            when {
                one is Plain.Hello -> {
                    latest = one.number
                    held = ArrayList()
                }
                one is Plain.Welcome -> if (holding != null && one.hello == latest) {
                    told += one
                    told += holding
                    held = null
                }
                holding != null -> holding += one
                latest > 0 -> told += one
            }
        }
        return told
    }
}
