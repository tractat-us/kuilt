package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What one end gives the app, frame by frame and with no coroutines. The test is the far end, and says exactly what comes
 * on each ply. Each test has the name of the rule's variant in the TLA+ model beside `composite-order.md`.
 */
class PlyLinkTableCountTest {
    private val listed = mutableSetOf<Pair<PlyId, PeerId>>()
    private var names = 0L
    private val table = PlyLinkTable(PeerId("me"), ME, { ++names }, { ply, peer -> ply to peer in listed })

    /** `noFirst`: the count to this peer begins above 1, and B has said hello and no more. */
    @Test
    fun theFirstFrameOfACountWaitsForNobody() {
        greet(A)
        greet(B)
        bring(A, start(5, first = 5), data(5))
        assertEquals(listOf(5), heard())
    }

    /** `alwaysFirst`: 0 says that something may have come before. */
    @Test
    fun aCountThatMayHaveBegunBeforeWaitsForALinkThatCanSay() {
        greet(A)
        greet(B)
        bring(A, start(5, first = 0), data(5))
        val before = heard()
        bring(B, data(4), data(5))
        assertAll({ assertEquals(emptyList(), before) }, { assertEquals(listOf(4, 5), heard()) })
    }

    /** `noRunInData`, and `firstForAnyone`: a device that restarts reads what was sent to it before. */
    @Test
    fun whatIsForAnotherRunOfThisDeviceSaysNothing() {
        connect()
        bring(A, start(9, first = 9, to = ME - 1), data(1, payload = 101, to = ME - 1), data(9, to = ME - 1))
        val before = heard()
        bring(A, data(2))
        bring(B, data(1), data(2))
        assertAll({ assertEquals(emptyList(), before) }, { assertEquals(listOf(1, 2), heard()) })
    }

    /** It is no sign that the far end does not know who it is. It may have been sent before this end's first hello. */
    @Test
    fun whatIsForAnotherRunIsNotComplainedOf() {
        list(A)
        assertEquals(true, table.take(A, FAR, data(1, to = ME - 1)))
    }

    /** `waitFromStart`: the far end uses a link from our answer on, and its first frame there may already be on its way. */
    @Test
    fun aLinkIsWaitedForFromItsHelloOn() {
        greet(A)
        bring(A, start(1, first = 1), data(1))
        greet(B)
        bring(A, data(3))
        val before = heard()
        bring(B, data(2))
        assertAll({ assertEquals(listOf(1), before) }, { assertEquals(listOf(2, 3), heard()) })
    }

    /** `noStart`: B joins the count at 3, and will never bring 2. */
    @Test
    fun aStartSaysWhatALinkWillNeverBring() {
        greet(A)
        greet(B)
        bring(A, start(1, first = 1), data(1), data(3))
        val before = heard()
        bring(B, start(3))
        assertAll({ assertEquals(listOf(1), before) }, { assertEquals(listOf(3), heard()) })
    }

    @Test
    fun aFrameThatEveryLinkHasPassedIsGivenUp() {
        connect()
        bring(A, data(3))
        val before = heard()
        bring(B, data(3))
        assertAll({ assertEquals(emptyList(), before, "B may bring 1 and 2") }, { assertEquals(listOf(3), heard()) })
    }

    @Test
    fun aFrameIsGivenUpWhenTheLastLinkThatCouldBringItEnds() {
        connect()
        bring(A, data(2))
        val before = heard()
        lose(B)
        assertAll({ assertEquals(emptyList(), before) }, { assertEquals(listOf(2), heard()) })
    }

    /** `ownListOnly`: the ply lists the peer again before this end has heard that it had gone. */
    @Test
    fun aLinkThatThePlyListsAgainMayStillBringSomething() {
        connect()
        bring(A, data(2))
        table.update(B, emptySet(), Wakeups()) {}
        val before = heard()
        bring(B, data(1))
        assertAll({ assertEquals(emptyList(), before) }, { assertEquals(listOf(1, 2), heard()) })
    }

    /** `forgetGone`: the far end never saw the link go, and says no new hello. */
    @Test
    fun whatALostLinkHadBroughtIsStillHeard() {
        connect()
        lose(A)
        lose(B)
        bring(A, data(1))
        assertEquals(listOf(1), heard())
    }

    @Test
    fun aPlyThatHasBeenReadToItsEndHoldsNothingUp() {
        connect()
        bring(A, data(2))
        val before = heard()
        table.readOut(B)
        assertAll({ assertEquals(emptyList(), before) }, { assertEquals(listOf(2), heard()) })
    }

    @Test
    fun aPlyThatIsDetachedHoldsNothingUp() {
        connect()
        bring(A, data(2))
        table.remove(B, Wakeups())
        assertEquals(listOf(2), heard())
    }

    /** `newRunEndsOld`: the device has restarted, and B still holds what its last run sent. */
    @Test
    fun anOldRunIsHeardUntilItsLastLinkEnds() {
        connect()
        bring(A, data(1))
        greet(A, run = THEM + 1, name = 50)
        bring(A, start(1, first = 1), data(1, payload = 101))
        bring(B, data(1), data(2))
        assertEquals(listOf(1, 101, 2), heard())
    }

    /**
     * The peer left [B], came back and left again, and this end was told of neither. So nobody says that B will bring nothing
     * more, and a frame waits for it. The next one from that run ends the wait.
     */
    @Test
    fun whatWaitsForALinkThatCameAndWentUnseenIsHeardWithTheNextFrame() {
        waitForALinkThatCameAndWentUnseen()
        val before = heard()
        bring(A, data(3))
        assertAll({ assertEquals(emptyList(), before) }, { assertEquals(listOf(2, 3), heard()) })
    }

    /**
     * From a run that has ended there is no next frame. If the device is back under other transport ids, what the old run sent
     * waits for good. Nothing of the new run waits with it.
     */
    @Test
    fun whatWaitsFromARunThatEndedHoldsUpNothingOfTheNextRun() {
        waitForALinkThatCameAndWentUnseen(aEndsFirst = true)
        list(A, OTHER)
        table.hear(A, OTHER, PlyFrame.Hello(ID, THEM + 1, name = 1, PlyFrame.NO_NAME), Wakeups())
        val each = (1..3).map { n ->
            if (n == 1) table.take(A, OTHER, start(1, first = 1))
            table.take(A, OTHER, data(n, payload = 100 + n))
            heard()
        }
        val waiting = table.heldFrom(THEM)
        greet(B, run = THEM + 1, name = 50)
        assertAll(
            { assertEquals(listOf(listOf(101), listOf(102), listOf(103)), each) },
            { assertEquals(1, waiting) },
            { assertEquals(listOf(2), heard(), "a hello on the old link ends the wait") },
        )
    }

    private fun waitForALinkThatCameAndWentUnseen(aEndsFirst: Boolean = false) {
        connect()
        bring(A, data(2))
        if (aEndsFirst) lose(A)
        table.update(B, emptySet(), Wakeups()) {}
        listed -= B to FAR
    }

    /** `startOnce`: only the far end saw the link replaced, and it has a new count of what the link will bring. */
    @Test
    fun aNewNameForALinkBeginsItAgain() {
        connect()
        bring(A, data(1), data(2), data(5))
        greet(A, name = 50)
        bring(B, start(6))
        val before = heard()
        bring(A, data(3))
        val afterThree = heard()
        bring(A, start(5))
        assertAll(
            { assertEquals(listOf(1, 2), before, "A may bring 3 and 4 after all") },
            { assertEquals(listOf(3), afterThree) },
            { assertEquals(listOf(5), heard()) },
        )
    }

    @Test
    fun aSecondCopyIsDroppedEarlyOrLate() {
        connect()
        bring(A, data(2), data(2), data(1), data(1))
        bring(B, data(1), data(2))
        assertEquals(listOf(1, 2), heard())
    }

    /** One link stalls for ever. What waits for it is bounded. */
    @Test
    fun aStalledLinkIsWaitedForNoLongerThanSixteenFrames() {
        connect()
        for (n in 2..PlyLinkTable.MAX_HELD) bring(A, data(n))
        val before = heard()
        bring(A, data(PlyLinkTable.MAX_HELD + 1))
        val atTheLimit = heard()
        bring(B, data(1), data(2))
        assertAll(
            { assertEquals(emptyList(), before) },
            { assertEquals((2..PlyLinkTable.MAX_HELD + 1).toList(), atTheLimit) },
            { assertEquals(emptyList(), heard(), "too late") },
        )
    }

    @Test
    fun aFrameFromWhoeverHasNotSaidWhoTheyAreIsRefused() {
        list(A)
        val taken = table.take(A, FAR, data(1))
        assertAll({ assertEquals(false, taken) }, { assertEquals(emptyList(), heard()) }, { assertEquals(0, table.knownRuns) })
    }

    // ── sending ───────────────────────────────────────────────────────────────

    @Test
    fun aCountBeginsAboveEveryNumberUsedAndSaysSo() {
        use(A, OTHER)
        repeat(4) { send() }
        use(A, FAR)
        send()
        assertEquals(listOf("start 5 first 5", "data 5"), givenTo(A, FAR))
    }

    /** `noHighWater` and `alwaysFirst`: the peer may remember the count that this end has dropped. */
    @Test
    fun aCountThatWasDroppedIsNotBegunAgainAndIsNotCalledNew() {
        use(A, FAR)
        repeat(3) { send() }
        givenTo(A, FAR)
        table.remove(A, Wakeups())
        listed.clear()
        use(A, FAR)
        send()
        assertEquals(listOf("start 4 first 0", "data 4"), givenTo(A, FAR))
    }

    /** To have dropped one run's count says nothing of another's. The new one hears its first frame without a wait. */
    @Test
    fun aNewRunIsToldThatItsCountIsNewWhenAnotherWasDropped() {
        use(A, FAR)
        send()
        lose(A)
        use(A, FAR, run = THEM + 1)
        send()
        assertEquals(listOf("start 2 first 2", "data 2"), givenTo(A, FAR))
    }

    /** What was dropped is remembered for so many runs. After that nobody can be told that a count is new. */
    @Test
    fun noCountIsCalledNewOnceADroppedRunIsForgotten() {
        for (run in 0L..PlyLinkTable.MAX_DROPPED) {
            use(A, FAR, run = 100 + run)
            table.remove(A, Wakeups())
            listed.clear()
        }
        use(A, FAR, run = 100)
        assertEquals(listOf("start 1 first 0"), givenTo(A, FAR))
    }

    /** `noStart` */
    @Test
    fun aLinkThatJoinsLaterSaysWhereItStarts() {
        use(A, FAR)
        repeat(3) { send() }
        use(B, FAR)
        send()
        assertAll(
            { assertEquals(listOf("start 1 first 1", "data 1", "data 2", "data 3", "data 4"), givenTo(A, FAR)) },
            { assertEquals(listOf("start 4 first 1", "data 4"), givenTo(B, FAR)) },
        )
    }

    /** `startOnce`, from the sender's side. */
    @Test
    fun aLinkIsStartedAgainWhenTheFarEndHasANewNameForIt() {
        use(A, FAR)
        send()
        givenTo(A, FAR)
        table.hear(A, FAR, PlyFrame.Hello(ID, THEM, name = 50, echo = nameOf(A, FAR)), Wakeups())
        assertEquals(listOf("start 2 first 1"), givenTo(A, FAR))
    }

    /** The far end may not have been listening when the first hello went out. */
    @Test
    fun aSendAsksALinkThatHasHadNoAnswer() {
        list(A)
        fun hellos() = generateSequence { link(A, FAR).next(Wakeups())?.also { link(A, FAR).finished(takenByPly = true, Wakeups()) } }.count()
        val first = hellos()
        send()
        assertAll({ assertEquals(1, first) }, { assertEquals(1, hellos()) })
    }

    /** Whoever does not answer is not sent a question with each frame for the others. */
    @Test
    fun aLinkWithNoAnswerIsAskedLessAndLess() {
        list(A)
        fun asked() = link(A, FAR).next(Wakeups())?.also { link(A, FAR).finished(takenByPly = true, Wakeups()) } != null
        val first = asked()
        val sends = (1..200).filter { send(); asked() }
        assertAll({ assertEquals(true, first) }, { assertEquals(listOf(1, 2, 4, 8, 16, 32, 64, 128, 192), sends) })
    }

    /** A link that was in use and is not any more is a new one, however long the first answer took. */
    @Test
    fun aLinkThatGoesOutOfUseIsAskedAtOnce() {
        list(A)
        fun hellos() = generateSequence { link(A, FAR).next(Wakeups())?.also { link(A, FAR).finished(takenByPly = true, Wakeups()) } }
            .count { PlyFrame.decode(it) is PlyFrame.Hello }
        hellos()
        repeat(9) { send() }
        use(A, FAR)
        greet(A, name = 50)
        hellos()
        send()
        assertEquals(1, hellos())
    }

    /** `noMark` */
    @Test
    fun aFrameThatIsWithdrawnLeavesAMark() {
        use(A, FAR)
        givenTo(A, FAR)
        send().forEach { (link, copy) -> link.withdraw(copy, Wakeups()) }
        send()
        assertEquals(listOf("start 2 first 0", "data 2"), givenTo(A, FAR))
    }

    @Test
    fun aFrameThatThePlyRefusesLeavesAMark() {
        use(A, FAR)
        givenTo(A, FAR)
        send()
        link(A, FAR).next(Wakeups())
        link(A, FAR).finished(takenByPly = false, Wakeups())
        assertEquals(listOf("start 2 first 0"), givenTo(A, FAR))
    }

    /** A number is only ever missing because it was lost, so what is meant for one peer takes no number of another's. */
    @Test
    fun eachPeerHasItsOwnCount() {
        use(A, FAR)
        use(A, OTHER)
        send(to = ID)
        send()
        assertAll(
            { assertEquals(listOf("start 1 first 1", "data 1", "data 2"), givenTo(A, FAR)) },
            { assertEquals(listOf("start 1 first 1", "data 1"), givenTo(A, OTHER)) },
        )
    }

    // ── the far end ───────────────────────────────────────────────────────────

    private fun list(ply: PlyId, peer: PeerId = FAR) {
        listed += ply to peer
        update(ply)
    }

    private fun lose(ply: PlyId) {
        listed -= ply to FAR
        update(ply)
    }

    private fun update(ply: PlyId) =
        table.update(ply, listed.filter { it.first == ply }.mapTo(mutableSetOf()) { it.second }, Wakeups()) {}

    private fun link(ply: PlyId, peer: PeerId) = table.links(ply).single { it.transportId == peer }

    private fun nameOf(ply: PlyId, peer: PeerId) = link(ply, peer).name

    private fun greet(ply: PlyId, run: Long = THEM, name: Long = 1) {
        list(ply)
        table.hear(ply, FAR, PlyFrame.Hello(ID, run, name, PlyFrame.NO_NAME), Wakeups())
    }

    /** Two links, both at the start of the count. */
    private fun connect() {
        for (ply in listOf(A, B)) {
            greet(ply)
            bring(ply, start(1, first = 1))
        }
    }

    private fun bring(ply: PlyId, vararg frames: PlyFrame.Numbered) = frames.forEach { table.take(ply, FAR, it) }

    private fun data(n: Int, payload: Int = n, to: Long = ME) = PlyFrame.Data(n.toLong(), to, frame(payload))

    private fun start(from: Long, first: Long = 0, to: Long = ME) = PlyFrame.Start(from, first, to)

    private fun heard() = table.takeReleased().map { it.payload.last().toInt() }

    /** Bring a link into use, and let its hellos go out. */
    private fun use(ply: PlyId, peer: PeerId, run: Long = THEM) {
        list(ply, peer)
        val id = if (peer == FAR) ID else PeerId("other")
        table.hear(ply, peer, PlyFrame.Hello(id, run, name = run, echo = nameOf(ply, peer)), Wakeups())
    }

    private fun send(to: PeerId? = null) = table.send(frame(1), to, SendCall(), Wakeups())

    private fun givenTo(ply: PlyId, peer: PeerId) = generateSequence {
        link(ply, peer).next(Wakeups())?.also { link(ply, peer).finished(takenByPly = true, Wakeups()) }
    }.mapNotNull {
        when (val frame = PlyFrame.decode(it)) {
            is PlyFrame.Hello -> null
            is PlyFrame.Start -> "start ${frame.from} first ${frame.first}"
            is PlyFrame.Data -> "data ${frame.number}"
        }
    }.toList()

    private companion object {
        val FAR = PeerId("their radio")
        val OTHER = PeerId("another radio")
        val ID = PeerId("them")
        const val ME = 7L
        const val THEM = 20L
    }
}
