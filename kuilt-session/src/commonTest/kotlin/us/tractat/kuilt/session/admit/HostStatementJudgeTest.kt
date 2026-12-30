@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.LiveAdmission
import us.tractat.kuilt.session.LeaveReason
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The member's rules, `docs/architecture/host-statements.md` § *How a member judges*.
 *
 * The first group is the model's: one test for each row of
 * `docs/superpowers/formal/host-statements/expected.txt` that reads `VIOLATED`, named by variant and
 * property. Each plays the trace that breaks the variant, to the design. Two rows are not here: `v19
 * NoForgery` is `CheckedStatementsTest`'s, and `noResend AtRest` is about what the host sends.
 */
class HostStatementJudgeTest {
    private val host = StatementHost()
    private val judge = HostStatementJudge(PeerId(WATCHER))
    private val room = ShownRoster()

    private fun hear(said: HostSaid) = room.apply(judge.hear(said))

    private fun welcomed(answer: CheckedWelcome) = room.apply(judge.welcomed(answer))

    /** The watcher says its [number]th `Hello`, and keeps the challenge of each of [by]. */
    private fun saidHello(number: Int, vararg by: StatementHost = arrayOf(host)) {
        judge.saidHello(hello(number))
        judge.answered(by.mapTo(HashSet()) { it.signer })
    }

    /** Seats the watcher as admission [own], with [live] on the list. */
    private suspend fun join(own: Long, admitted: Long, vararg live: LiveAdmission, by: StatementHost = host, helloNumber: Int = 1) {
        saidHello(helloNumber, by)
        assertIs<HostVerdict.Seated>(welcomed(by.welcome(hello(helloNumber), own, admitted, *live)).first())
    }

    private fun List<HostVerdict>.assertRefused() = assertIs<HostVerdict.Refused>(single())

    // The model's rows.

    @Test
    fun v19NoReturnAnEntryShownAgainDoesNotBringAMemberBack() = runTest {
        join(own = 1, admitted = 1)
        val ann = host.entry(2, "ann")
        hear(ann)
        hear(host.notice(2, "ann", 1, News.Left))
        hear(ann).assertRefused()
        assertEquals(emptyMap(), room.members)
    }

    @Test
    fun v19NoGhostAMemberThatLeftWhileTheLinkWasDownStaysGone() = runTest {
        join(own = 1, admitted = 1)
        val ann = host.entry(2, "ann")
        hear(ann)
        saidHello(2)
        val dropped = welcomed(host.welcome(hello(2), own = 1, admitted = 2)).drop(1)
        hear(ann).assertRefused()
        assertAll(
            { assertEquals(listOf<HostVerdict>(HostVerdict.Dropped(PeerId("ann"), 2, LeaveReason.Unobserved)), dropped) },
            { assertEquals(emptyMap(), room.members) },
        )
    }

    @Test
    fun v19NoFalseLeaveAReconnectDropsOnlyWhomTheListLeavesOut() = runTest {
        // Protocol 19 drops whoever an early intro says the burst did not name; the list alone says it now.
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        hear(host.entry(3, "bob"))
        saidHello(2)
        val verdicts = welcomed(host.welcome(hello(2), own = 1, admitted = 3, LiveAdmission(3, 0)))
        assertAll(
            { assertEquals(listOf<HostVerdict>(HostVerdict.Dropped(PeerId("ann"), 2, LeaveReason.Unobserved)), verdicts.drop(1)) },
            { assertEquals(mapOf("bob" to Shown(3)), room.members) },
        )
    }

    @Test
    fun v19NoStaleNoticeAPauseShownAgainDoesNotHideAReturn() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        val paused = host.notice(2, "ann", 1, News.Paused(50))
        hear(paused)
        assertEquals(mapOf("ann" to Shown(2, pausedUntil = 50)), room.members)
        hear(host.notice(2, "ann", 2, News.Unpaused))
        hear(paused).assertRefused()
        assertEquals(mapOf("ann" to Shown(2)), room.members)
    }

    @Test
    fun signedOnlyNoReturnAnEntryThatComesAfterItsDepartureIsRefused() = runTest {
        join(own = 1, admitted = 1)
        val left = hear(host.notice(2, "ann", 1, News.Left))
        hear(host.entry(2, "ann")).assertRefused()
        assertAll(
            { assertEquals(listOf<HostVerdict>(HostVerdict.Noted), left) },
            { assertEquals(emptyMap(), room.members) },
        )
    }

    @Test
    fun signedOnlyNoFalseLeaveAnOldDepartureMissesTheMemberThatCameBack() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        val left = host.notice(2, "ann", 1, News.Left)
        hear(left)
        hear(host.entry(3, "ann"))
        hear(left).assertRefused()
        assertEquals(mapOf("ann" to Shown(3)), room.members)
    }

    @Test
    fun signedOnlyNoStaleNoticeAnOldPauseMissesTheMemberThatCameBack() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        val paused = host.notice(2, "ann", 1, News.Paused(50))
        hear(paused)
        hear(host.notice(2, "ann", 2, News.Left))
        hear(host.entry(3, "ann"))
        hear(paused).assertRefused()
        assertEquals(mapOf("ann" to Shown(3)), room.members)
    }

    @Test
    fun ruling2NoGhostANewcomerRefusesSomebodyWhoLeftBeforeItCame() = runTest {
        join(own = 3, admitted = 3, LiveAdmission(2, 0))
        hear(host.entry(1, "ann")).assertRefused()
        hear(host.entry(2, "bob"))
        assertEquals(mapOf("bob" to Shown(2)), room.members)
    }

    @Test
    fun noNoticeNumbersNoStaleNoticeOneOlderThanTheWelcomeListsIsRefused() = runTest {
        // Ann was paused, then came back, before the newcomer joined. It has heard neither.
        join(own = 3, admitted = 3, LiveAdmission(2, 2))
        hear(host.entry(2, "ann"))
        hear(host.notice(2, "ann", 1, News.Paused(50))).assertRefused()
        val latest = hear(host.notice(2, "ann", 2, News.Unpaused))
        assertAll(
            { assertEquals(listOf<HostVerdict>(HostVerdict.Unpaused(PeerId("ann"))), latest, "the listed notice itself is taken") },
            { assertEquals(mapOf("ann" to Shown(2)), room.members) },
        )
    }

    @Test
    fun noRunNoGhostAnEntryFromBeforeTheRestartIsRefused() = runTest {
        join(own = 1, admitted = 1)
        val ann = host.entry(5, "ann")
        join(own = 1, admitted = 1, by = StatementHost(run = 2), helloNumber = 2)
        hear(ann).assertRefused()
        assertEquals(emptyMap(), room.members)
    }

    @Test
    fun noRunNoFalseLeaveADepartureFromBeforeTheRestartIsRefused() = runTest {
        val restarted = StatementHost(run = 2)
        join(own = 1, admitted = 1)
        val left = host.notice(2, "ann", 1, News.Left)
        join(own = 1, admitted = 1, by = restarted, helloNumber = 2)
        hear(restarted.entry(2, "ann"))
        hear(left).assertRefused()
        assertEquals(mapOf("ann" to Shown(2)), room.members)
    }

    @Test
    fun noRunNoStaleNoticeAPauseFromBeforeTheRestartIsRefused() = runTest {
        val restarted = StatementHost(run = 2)
        join(own = 1, admitted = 1)
        val paused = host.notice(2, "ann", 1, News.Paused(50))
        join(own = 1, admitted = 1, by = restarted, helloNumber = 2)
        hear(restarted.entry(2, "ann"))
        hear(paused).assertRefused()
        assertEquals(mapOf("ann" to Shown(2)), room.members)
    }

    @Test
    fun noHoldNoReturnADepartureHeardBeforeTheWelcomeIsJudgedAfterIt() = runTest {
        // The Welcome was made while Ann was here, and Ann's departure overtook it. Judged when it came, the
        // departure would be undone by the list.
        join(own = 1, admitted = 1)
        saidHello(2)
        val left = hear(host.notice(2, "ann", 1, News.Left))
        val welcome = welcomed(host.welcome(hello(2), own = 1, admitted = 2, LiveAdmission(2, 0)))
        hear(host.entry(2, "ann")).assertRefused()
        assertAll(
            { assertEquals(listOf<HostVerdict>(HostVerdict.Held), left) },
            { assertEquals(HostVerdict.Noted, welcome.last()) },
            { assertEquals(emptyMap(), room.members) },
        )
    }

    @Test
    fun designNeverCameBackAMemberMayReturnUnderTheSamePeerId() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        val left = hear(host.notice(2, "ann", 1, News.Left))
        hear(host.entry(3, "ann"))
        assertAll(
            { assertEquals(listOf<HostVerdict>(HostVerdict.Dropped(PeerId("ann"), 2, LeaveReason.Normal)), left) },
            { assertEquals(mapOf("ann" to Shown(3)), room.members) },
        )
    }

    @Test
    fun designNeverFromListANewcomerTakesTheEntriesListedForIt() = runTest {
        join(own = 3, admitted = 3, LiveAdmission(1, 0), LiveAdmission(2, 0))
        // Out of order: each is expected in its own right.
        val bob = assertIs<HostVerdict.Added>(hear(host.entry(2, "bob")).single())
        val ann = assertIs<HostVerdict.Added>(hear(host.entry(1, "ann")).single())
        val late = assertIs<HostVerdict.Added>(hear(host.entry(4, "cat")).single())
        assertAll(
            { assertEquals(listOf(false, false, true), listOf(bob, ann, late).map { it.joinedAfter }) },
            { assertEquals(mapOf("bob" to Shown(2), "ann" to Shown(1), "cat" to Shown(4)), room.members) },
        )
    }

    @Test
    fun designNeverUnpausedAPauseMovesAndEnds() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        val verdicts = listOf(News.Paused(50), News.Paused(90), News.Unpaused).flatMapIndexed { i, news -> hear(host.notice(2, "ann", i + 1, news)) }
        val ann = PeerId("ann")
        assertEquals(listOf(HostVerdict.Paused(ann, 50), HostVerdict.Paused(ann, 90), HostVerdict.Unpaused(ann)), verdicts)
    }

    @Test
    fun designNeverNewRunARestartDropsEverybodyAndCountsFromOneAgain() = runTest {
        val restarted = StatementHost(run = 2)
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        hear(host.entry(3, "bob"))
        saidHello(2)
        // Ann's old number is on the new list, about somebody else.
        val verdicts = welcomed(restarted.welcome(hello(2), own = 1, admitted = 2, LiveAdmission(2, 0)))
        assertEquals(emptyMap(), room.members)
        hear(restarted.entry(2, "cat"))
        hear(restarted.entry(3, "ann"))
        assertAll(
            { assertEquals(Seating.Readmitted, assertIs<HostVerdict.Seated>(verdicts.first()).how) },
            { assertEquals(setOf<HostVerdict>(HostVerdict.Dropped(PeerId("ann"), 2, LeaveReason.Unobserved), HostVerdict.Dropped(PeerId("bob"), 3, LeaveReason.Unobserved)), verdicts.drop(1).toSet()) },
            { assertEquals(mapOf("cat" to Shown(2), "ann" to Shown(3)), room.members) },
        )
    }

    // Rule 1.

    @Test
    fun anotherHostKeyOrRoomIsRefused() = runTest {
        join(own = 1, admitted = 1)
        val otherKey = StatementHost(key = 2)
        val otherRoom = StatementHost(roomId = "elsewhere")
        hear(otherKey.entry(2, "ann")).assertRefused()
        hear(otherRoom.entry(2, "ann")).assertRefused()
        saidHello(2)
        // While waiting too: neither can be this host's word, so neither takes a place among the held.
        hear(otherKey.entry(2, "ann")).assertRefused()
        hear(otherRoom.entry(2, "ann")).assertRefused()
        welcomed(otherKey.welcome(hello(2), own = 1, admitted = 1)).assertRefused()
        welcomed(otherRoom.welcome(hello(2), own = 1, admitted = 1)).assertRefused()
        // And the wait goes on.
        assertEquals(Seating.Resumed, assertIs<HostVerdict.Seated>(welcomed(host.welcome(hello(2), own = 1, admitted = 1)).single()).how)
    }

    /** One whose challenge the watcher answered might turn out to be its host. The `Welcome` says it is not. */
    @Test
    fun aStrangersStatementHeldForTheFirstWelcomeIsRefusedByIt() = runTest {
        val stranger = StatementHost(key = 2)
        saidHello(1, stranger, host)
        assertEquals(listOf<HostVerdict>(HostVerdict.Held), hear(stranger.entry(2, "mallory")))
        val verdicts = welcomed(host.welcome(hello(1), own = 1, admitted = 1))
        assertAll(
            { assertIs<HostVerdict.Refused>(verdicts.last()) },
            { assertEquals(emptyMap(), room.members) },
        )
    }

    // Rule 2.

    @Test
    fun anEntryReplacesAnEarlierSeatUnderItsPeerIdAndNeverALaterOne() = runTest {
        join(own = 3, admitted = 3, LiveAdmission(1, 0), LiveAdmission(2, 0))
        hear(host.entry(1, "ann"))
        val replaced = hear(host.entry(4, "ann"))
        // Still expected, and too late: Ann has gone on to another seat.
        hear(host.entry(2, "ann")).assertRefused()
        assertAll(
            { assertEquals(HostVerdict.Dropped(PeerId("ann"), 1, LeaveReason.Unobserved), replaced.first()) },
            { assertEquals(mapOf("ann" to Shown(4)), room.members) },
        )
    }

    @Test
    fun anEntryUnderThisMembersOwnPeerIdIsRefused() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, WATCHER)).assertRefused()
    }

    @Test
    fun anEntryAlreadyTakenIsRefused() = runTest {
        join(own = 2, admitted = 2, LiveAdmission(1, 0))
        val listed = host.entry(1, "ann")
        val later = host.entry(3, "bob")
        hear(listed)
        hear(later)
        hear(listed).assertRefused()
        hear(later).assertRefused()
    }

    // Rule 3.

    @Test
    fun aNoticeAheadOfItsEntryWaitsForItAndTheLatestWins() = runTest {
        join(own = 2, admitted = 2, LiveAdmission(1, 2))
        val noted = hear(host.notice(1, "ann", 3, News.Paused(90)))
        hear(host.notice(1, "ann", 2, News.Unpaused)).assertRefused()
        hear(host.entry(1, "ann"))
        assertAll(
            { assertEquals(listOf<HostVerdict>(HostVerdict.Noted), noted) },
            { assertEquals(mapOf("ann" to Shown(1, pausedUntil = 90)), room.members) },
        )
        hear(host.notice(1, "ann", 3, News.Paused(90))).assertRefused()
    }

    @Test
    fun aNoticeAheadOfItsEntryThatIsOlderThanTheListIsNotTaken() = runTest {
        join(own = 2, admitted = 2, LiveAdmission(1, 2))
        hear(host.notice(1, "ann", 1, News.Paused(50)))
        hear(host.entry(1, "ann"))
        assertEquals(mapOf("ann" to Shown(1)), room.members)
    }

    @Test
    fun aReconnectForgetsTheNoticesItsListReplaces() = runTest {
        join(own = 2, admitted = 2, LiveAdmission(1, 1))
        hear(host.notice(1, "ann", 1, News.Paused(50)))
        join(own = 2, admitted = 2, LiveAdmission(1, 2), helloNumber = 2)
        assertEquals(1, hear(host.entry(1, "ann")).size, "the pause waited for a Welcome that is gone")
    }

    @Test
    fun aReconnectRaisesWhatAMemberItKeepsMayStillSay() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        join(own = 1, admitted = 2, LiveAdmission(2, 2), helloNumber = 2)
        // Ann went and came back while the link was down.
        hear(host.notice(2, "ann", 1, News.Paused(50))).assertRefused()
        assertEquals(mapOf("ann" to Shown(2)), room.members)
    }

    @Test
    fun aPauseAboutNobodyHereIsRefusedAndCountsNobody() = runTest {
        join(own = 1, admitted = 1)
        hear(host.notice(2, "ann", 1, News.Paused(50))).assertRefused()
        assertIs<HostVerdict.Added>(hear(host.entry(2, "ann")).single())
    }

    @Test
    fun aNoticeUnderAnotherPeerIdThanItsAdmissionsIsRefused() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        hear(host.entry(3, "bob"))
        hear(host.notice(2, "bob", 1, News.Left)).assertRefused()
        assertEquals(mapOf("ann" to Shown(2), "bob" to Shown(3)), room.members)
    }

    @Test
    fun eachDepartureKeepsItsReason() = runTest {
        join(own = 1, admitted = 1)
        val departures = listOf(News.Left, News.Expired, News.Superseded("ann-2")).mapIndexed { i, news ->
            val admission = i + 2L
            hear(host.entry(admission, "ann"))
            hear(host.notice(admission, "ann", 1, news)).single()
        }
        assertEquals(
            listOf(LeaveReason.Normal, LeaveReason.PartitionExpired, LeaveReason.Superseded(PeerId("ann-2"))),
            departures.map { assertIs<HostVerdict.Dropped>(it).reason },
        )
    }

    // Rule 4.

    @Test
    fun aNoticeAboutThisMemberCountsOnlyAsSupersededAndOnlyForItsOwnAdmission() = runTest {
        join(own = 2, admitted = 2)
        for (news in listOf(News.Left, News.Expired, News.Paused(50), News.Unpaused)) hear(host.notice(2, WATCHER, 1, news)).assertRefused()
        hear(host.notice(1, WATCHER, 1, News.Superseded("other"))).assertRefused()
        assertEquals(listOf<HostVerdict>(HostVerdict.SeatTaken(PeerId("other"))), hear(host.notice(2, WATCHER, 1, News.Superseded("other"))))
    }

    @Test
    fun aSupersededRefusalEndsTheRoomOnlyForTheSeatThisMemberHolds() = runTest {
        val taken = host.notice(1, WATCHER, 1, News.Superseded("other"))
        saidHello(1)
        assertIs<RefusalVerdict.Ordinary>(judge.hearRefusal(taken), "it has no proven host yet")
        welcomed(host.welcome(hello(1), own = 1, admitted = 1))
        saidHello(2)
        val others = listOf(
            host.notice(2, WATCHER, 1, News.Superseded("other")),
            host.notice(1, WATCHER, 1, News.Left),
            StatementHost(run = 2).notice(1, WATCHER, 1, News.Superseded("other")),
            StatementHost(key = 2).notice(1, WATCHER, 1, News.Superseded("other")),
            StatementHost(roomId = "elsewhere").notice(1, WATCHER, 1, News.Superseded("other")),
        ).map(judge::hearRefusal)
        assertAll(
            { others.forEach { assertIs<RefusalVerdict.Ordinary>(it) } },
            { assertEquals(RefusalVerdict.SeatTaken(PeerId("other")), judge.hearRefusal(taken), "at once, though it is waiting") },
        )
    }

    // Rule 5.

    @Test
    fun onlyAWelcomeForTheLatestHelloIsTakenAndOnlyOnce() = runTest {
        val first = host.welcome(hello(1), own = 1, admitted = 1)
        val second = host.welcome(hello(2), own = 1, admitted = 1)
        welcomed(first).assertRefused()
        saidHello(1)
        saidHello(2)
        welcomed(first).assertRefused()
        assertEquals(Seating.Admitted, assertIs<HostVerdict.Seated>(welcomed(second).single()).how)
        welcomed(second).assertRefused()
    }

    @Test
    fun aNewSeatInTheSameRunIsReadmittedAndKeepsWhoeverIsListed() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        saidHello(2)
        val verdicts = welcomed(host.welcome(hello(2), own = 3, admitted = 3, LiveAdmission(2, 0)))
        assertAll(
            { assertEquals(Seating.Readmitted, assertIs<HostVerdict.Seated>(verdicts.single()).how) },
            { assertEquals(mapOf("ann" to Shown(2)), room.members) },
        )
    }

    @Test
    fun theLastOneCountedByTheWelcomeWasHereBefore() = runTest {
        // This member is back in an earlier seat, so the count is somebody else's admission.
        join(own = 1, admitted = 2, LiveAdmission(2, 0))
        assertEquals(false, assertIs<HostVerdict.Added>(hear(host.entry(2, "ann")).single()).joinedAfter)
    }

    // An honest host makes no Welcome with a lower count than what this member heard before its Hello, so
    // the walks never come to the next two. The judge keeps to rule 5 all the same.

    @Test
    fun aWelcomeSaysNothingOfAMemberPastItsCount() = runTest {
        join(own = 1, admitted = 1)
        hear(host.entry(2, "ann"))
        join(own = 1, admitted = 1, helloNumber = 2)
        assertEquals(mapOf("ann" to Shown(2)), room.members)
    }

    @Test
    fun aWelcomeOlderThanWhatWasHeardDoesNotLowerTheCount() = runTest {
        join(own = 1, admitted = 1)
        val ann = host.entry(2, "ann")
        hear(ann)
        hear(host.notice(2, "ann", 1, News.Left))
        join(own = 1, admitted = 1, helloNumber = 2)
        hear(ann).assertRefused()
    }

    // Rule 6.

    @Test
    fun nothingIsHeardBeforeAHello() = runTest {
        hear(host.entry(2, "ann")).assertRefused()
    }

    @Test
    fun heldStatementsAreJudgedInTheOrderTheyCame() = runTest {
        saidHello(1)
        hear(host.entry(2, "ann"))
        hear(host.notice(2, "ann", 1, News.Paused(50)))
        hear(host.notice(2, "ann", 2, News.Unpaused))
        val verdicts = welcomed(host.welcome(hello(1), own = 1, admitted = 1))
        assertEquals(
            listOf(HostVerdict.Seated::class, HostVerdict.Added::class, HostVerdict.Paused::class, HostVerdict.Unpaused::class),
            verdicts.map { it::class },
        )
    }

    @Test
    fun anotherHelloDropsWhatWasHeldForTheLast() = runTest {
        saidHello(1)
        hear(host.entry(2, "ann"))
        saidHello(2)
        assertEquals(1, welcomed(host.welcome(hello(2), own = 1, admitted = 1)).size)
    }

    @Test
    fun oneStatementPastTheLimitAsksForAnotherHello() = runTest {
        val entry = host.entry(2, "ann")
        saidHello(1)
        val held = List(HostStatementJudge.MAX_HELD) { hear(entry).single() }
        val overrun = hear(entry).single()
        assertAll(
            { assertEquals(setOf<HostVerdict>(HostVerdict.Held), held.toSet()) },
            { assertEquals<HostVerdict>(HostVerdict.SayHelloAgain, overrun) },
        )
        // Said once, and the answer to that Hello came too late: what followed it is lost.
        hear(entry).assertRefused()
        welcomed(host.welcome(hello(1), own = 1, admitted = 1)).assertRefused()
        saidHello(2)
        assertEquals(listOf<HostVerdict>(HostVerdict.Held), hear(entry))
        assertEquals(2, welcomed(host.welcome(hello(2), own = 1, admitted = 1)).size)
    }

    @Test
    fun oneByteOfStatementsPastTheLimitAsksForAnotherHello() = runTest {
        // Whole statements of the largest name a layout holds, then one that fits exactly.
        val large = host.entry(2, "a".repeat(30_000))
        val fits = HostStatementJudge.MAX_HELD_BYTES / large.claim.size
        val rest = HostStatementJudge.MAX_HELD_BYTES - fits * large.claim.size
        // A peer id is on an entry twice here, as its name too, so a notice, which has it once, is what fits.
        val base = host.notice(2, "", 1, News.Left).claim.size
        val exact = host.notice(2, "a".repeat(rest - base), 1, News.Left)
        val over = host.notice(2, "a".repeat(rest - base + 1), 1, News.Left)
        assertEquals(rest, exact.claim.size)

        fun lastOf(last: HostSaid): HostVerdict {
            saidHello(1)
            repeat(fits) { assertEquals(listOf<HostVerdict>(HostVerdict.Held), judge.hear(large)) }
            return judge.hear(last).single()
        }
        assertAll(
            { assertEquals<HostVerdict>(HostVerdict.Held, lastOf(exact)) },
            { assertEquals<HostVerdict>(HostVerdict.SayHelloAgain, lastOf(over)) },
        )
    }

    /**
     * What nobody challenged signs takes no place from the host's: neither another key's, nor the host's
     * own key's about another room. Before the first `Welcome`, and at a later `Hello`, when the host is known.
     */
    @Test
    fun aStrangersStatementsDoNotCountTowardsTheLimit() = runTest {
        val strangers = listOf(StatementHost(key = 2).entry(2, "mallory"), StatementHost(roomId = "elsewhere").entry(2, "mallory"))
        suspend fun flooded(helloNumber: Int, vararg answered: StatementHost): List<HostVerdict> {
            saidHello(helloNumber, *answered)
            strangers.forEach { entry -> repeat(HostStatementJudge.MAX_HELD + 1) { hear(entry).assertRefused() } }
            assertEquals(listOf<HostVerdict>(HostVerdict.Held), hear(host.entry(helloNumber + 1L, "ann-$helloNumber")))
            return welcomed(host.welcome(hello(helloNumber), own = 1, admitted = 1))
        }
        val first = flooded(1, host)
        val later = flooded(2)
        assertAll(
            { assertEquals(listOf(HostVerdict.Seated::class, HostVerdict.Added::class), first.map { it::class }) },
            { assertEquals(listOf(HostVerdict.Seated::class, HostVerdict.Added::class), later.map { it::class }) },
        )
    }

    /** A challenge answered for one `Hello` says nothing of who answers the next. */
    @Test
    fun aChallengeCountsForItsOwnHelloAlone() = runTest {
        saidHello(1)
        saidHello(2, by = emptyArray())
        hear(host.entry(2, "ann")).assertRefused()
    }

    /** A member this one gave up on by itself is not brought back by an entry it has had, and is by the next list. */
    @Test
    fun aMemberLostToThisOneComesBackOnlyOnALaterList() = runTest {
        join(own = 1, admitted = 2, LiveAdmission(2, lastNotice = 0))
        val entry = host.entry(2, "ann")
        assertIs<HostVerdict.Added>(hear(entry).single())
        judge.lost(PeerId("ann"))
        hear(entry).assertRefused()
        saidHello(2)
        welcomed(host.welcome(hello(2), own = 1, admitted = 2, LiveAdmission(2, lastNotice = 0)))
        assertIs<HostVerdict.Added>(judge.hear(entry).single())
    }

    /** A signature takes a while to check, and the member it is about may be let go meanwhile. */
    @Test
    fun aClaimThatPassedIsJudgedAgainOnceItsSignatureIsChecked() = runTest {
        join(own = 1, admitted = 2, LiveAdmission(2, lastNotice = 0))
        val entry = host.entry(2, "ann")
        val before = judge.whyNot(entry.claim)
        saidHello(2)
        welcomed(host.welcome(hello(2), own = 1, admitted = 2))
        hear(entry).assertRefused()
        assertAll(
            { assertEquals(null, before, "rig: it was worth checking") },
            { assertEquals(emptyMap(), room.members) },
        )
    }
}
