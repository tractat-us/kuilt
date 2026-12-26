package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The handshake of a link, between two tables and with no coroutines. The test is the ply (#4518). */
class PlyLinkTableTest {
    private val ann = End("ann")
    private val bob = End("bob")

    @Test
    fun aLinkIsUsedOnceItsOwnNameHasComeBack() {
        ann.lists(bob)
        bob.lists(ann)
        val fromAnn = ann.says(bob)
        bob.hears(ann, fromAnn)
        val beforeAnyAnswer = bob.usesLinkTo(ann)
        ann.hears(bob, bob.says(ann))
        assertAll(
            { assertEquals(false, beforeAnyAnswer, "ann has not heard bob yet") },
            { assertEquals(true, ann.usesLinkTo(bob)) },
            { assertEquals(PlyFrame.NO_NAME, fromAnn.single().echo) },
        )
        settle()
        assertEquals(true, bob.usesLinkTo(ann))
    }

    @Test
    fun aRedialThatOnlyOneEndSawComesUpAgain() {
        connect()
        ann.loses(bob)
        ann.lists(bob)
        val atOnce = ann.usesLinkTo(bob)
        settle()
        assertAll({ assertEquals(false, atOnce) }, { assertEquals(true, ann.usesLinkTo(bob)) }, { assertEquals(true, bob.usesLinkTo(ann)) })
    }

    @Test
    fun anAnswerToAnEarlierLinkIsNotTakenForThisOne() {
        ann.lists(bob)
        bob.lists(ann)
        bob.hears(ann, ann.says(bob))
        val late = bob.says(ann)
        ann.loses(bob)
        ann.lists(bob)
        ann.hears(bob, late)
        val onTheOldAnswer = ann.usesLinkTo(bob)
        settle()
        assertAll({ assertEquals(false, onTheOldAnswer) }, { assertEquals(true, ann.usesLinkTo(bob)) })
    }

    @Test
    fun aHelloThatThePlyRefusesIsSaidOnceSomethingTriesAgain() {
        ann.lists(bob)
        bob.lists(ann)
        val refused = ann.says(bob, taken = false)
        val meanwhile = ann.says(bob)
        ann.asks(bob)
        assertAll(
            { assertEquals(1, refused.size) },
            { assertEquals(emptyList(), meanwhile, "it waits, and does not spin") },
            { assertEquals(refused, ann.says(bob)) },
        )
    }

    @Test
    fun aLinkWithNoAnswerIsAskedAgain() {
        ann.lists(bob)
        bob.lists(ann)
        ann.says(bob) // Lost: bob's end is up, but not listening yet.
        bob.hears(ann, emptyList())
        ann.asks(bob)
        settle()
        assertEquals(true, ann.usesLinkTo(bob))
    }

    @Test
    fun aQuestionDoesNotTakeALinkOutOfUse() {
        connect()
        val name = ann.nameFor(bob)
        bob.hears(ann, listOf(PlyFrame.Hello(ann.id, RUN, name, PlyFrame.NO_NAME)))
        assertAll(
            { assertEquals(true, bob.usesLinkTo(ann)) },
            { assertEquals(listOf(name), bob.says(ann).map { it.echo }, "and it is answered") },
        )
    }

    @Test
    fun aHelloFromAPeerThatThePlyDoesNotListIsIgnored() {
        ann.lists(bob)
        bob.hears(ann, ann.says(bob))
        assertEquals(0, bob.table.known)
        bob.lists(ann)
        settle()
        assertEquals(true, ann.usesLinkTo(bob))
    }

    @Test
    fun aLinkKeepsItsIdAndOneNameKeepsItsRun() {
        connect()
        val name = ann.nameFor(bob)
        fun claim(id: PeerId, run: Long, name: Long) = bob.hears(ann, listOf(PlyFrame.Hello(id, run, name, bob.nameFor(ann)))).single()
        assertAll(
            { assertEquals(RefusedHello.Reason.REBIND, claim(PeerId("eve"), RUN, name)) },
            { assertEquals(RefusedHello.Reason.REBIND, claim(PeerId("eve"), RUN, name + 1), "under a new name too") },
            { assertEquals(RefusedHello.Reason.REBIND, claim(ann.id, RUN + 1, name)) },
            { assertNull(claim(ann.id, RUN + 1, name + 1), "ann has restarted") },
        )
    }

    /** Otherwise a peer that redials under one new transport id after another would fill the memory. */
    @Test
    fun theLinkThatEndedFirstMakesRoomAndALiveOneNeverDoes() {
        val host = End("host", maxHeard = 2)
        val (a, b, c, d) = listOf("a", "b", "c", "d").map(::End)
        for (end in listOf(a, b)) greetIn(host, end)
        host.loses(b)
        host.loses(a)
        val c1 = greetIn(host, c)
        val keptAfterOne = listOf(a, b).filter { host.table.knows(PLY, it.transportId) }
        val d1 = greetIn(host, d)
        val refused = greetIn(host, End("e"))
        assertAll(
            { assertNull(c1) },
            { assertEquals(listOf(a), keptAfterOne, "b went first") },
            { assertNull(d1) },
            { assertEquals(RefusedHello.Reason.FULL, refused) },
            { assertEquals(2, host.table.known) },
        )
    }

    /** The peer takes nothing from us, and says hello as somebody new each time. */
    @Test
    fun oneNewNameAfterAnotherDoesNotFillTheQueueOfAStalledLink() {
        connect()
        repeat(100) { n ->
            bob.hears(ann, listOf(PlyFrame.Hello(ann.id, run = 100L + n, name = 100L + n, echo = bob.nameFor(ann))))
        }
        val waiting = bob.gives(ann)
        assertAll(
            { assertEquals(listOf(199L), waiting.filterIsInstance<PlyFrame.Start>().map { it.to }) },
            { assertEquals(listOf(199L), waiting.filterIsInstance<PlyFrame.Hello>().map { it.echo }) },
            { assertEquals(1, bob.table.knownRuns, "and the runs that it has left are forgotten") },
        )
    }

    @Test
    fun aPeerThatNeverSaidWhoItIsLeavesNothingBehind() {
        ann.lists(bob)
        ann.loses(bob)
        assertEquals(false, ann.table.knows(PLY, bob.transportId))
    }

    /** The peer behind [end] says hello to [host] first thing, and [host] says what it made of it. */
    private fun greetIn(host: End, end: End): RefusedHello.Reason? {
        host.lists(end)
        return host.hears(end, listOf(PlyFrame.Hello(end.id, RUN, 1, PlyFrame.NO_NAME))).single()
    }

    private fun connect() {
        ann.lists(bob)
        bob.lists(ann)
        settle()
    }

    /** Carry everything both ways until neither has more to say. */
    private fun settle() {
        repeat(MOST_ROUNDS) {
            val (toBob, toAnn) = ann.says(bob) to bob.says(ann)
            if (toBob.isEmpty() && toAnn.isEmpty()) return
            bob.hears(ann, toBob)
            ann.hears(bob, toAnn)
        }
        error("they never stop greeting each other")
    }

    private class End(name: String, maxHeard: Int = PlyLinkTable.MAX_HEARD) {
        private var names = name.hashCode() * 1000L
        val id = PeerId(name)
        val transportId = PeerId("$name's radio")
        private val listed = mutableSetOf<PeerId>()
        val table = PlyLinkTable(id, RUN, { ++names }, { _, peer -> peer in listed }, maxHeard)

        fun lists(other: End) = roster { it += other.transportId }

        fun loses(other: End) = roster { it -= other.transportId }

        private fun roster(change: (MutableSet<PeerId>) -> Unit) {
            change(listed)
            table.update(PLY, listed, Wakeups()) {}
        }

        private fun link(other: End) = table.links(PLY).single { it.transportId == other.transportId }

        fun nameFor(other: End) = link(other).name

        fun usesLinkTo(other: End) = link(other).far != null

        fun asks(other: End) = link(other).ask(Wakeups())

        /** What the ply is given for [other], and takes or refuses. */
        fun gives(other: End, taken: Boolean = true): List<PlyFrame> = buildList {
            while (true) {
                val bytes = link(other).next(Wakeups()) ?: break
                link(other).finished(taken, Wakeups())
                add(PlyFrame.decode(bytes))
            }
        }

        fun says(other: End, taken: Boolean = true) = gives(other, taken).filterIsInstance<PlyFrame.Hello>()

        fun hears(from: End, hellos: List<PlyFrame.Hello>) = hellos.map { table.hear(PLY, from.transportId, it, Wakeups()) }
    }

    private companion object {
        val PLY = PlyId("ply")
        const val RUN = 7L
        const val MOST_ROUNDS = 10
    }
}
