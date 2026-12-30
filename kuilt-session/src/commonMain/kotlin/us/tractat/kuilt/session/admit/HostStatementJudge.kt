@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.HostRosterEntryV2
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.session.LeaveReason

/**
 * **Member only.** Decides what one member believes of what its host says about the others: is a signed
 * statement still true?
 *
 * A signature proves the host said it, not that it still holds. "Ann is here" was true when it was signed,
 * and Ann has gone home. So the host numbers each admission, and each notice about it, and this compares the
 * numbers. The rules are `docs/architecture/host-statements.md`, § *How a member judges*, and are cited here
 * by number.
 *
 * ```
 * saidHello(nonce) ─▶ hear(…) is held ─▶ welcomed(answer) ─▶ the held ones, in order ─▶ hear(…) is judged
 *        ▲                                                                                    │
 *        └──────────────────────────────  the link dropped: say Hello again  ◀────────────────┘
 * ```
 *
 * It acts only on checked statements ([HostSaid], [CheckedWelcome]). One that is only claimed ([HostClaim]) it
 * can refuse ([whyNot]), which saves checking its signature. It answers in values
 * ([HostVerdict]) that the room acts on. It keeps the members it has added and those the last `Welcome`
 * listed, and nothing for one that has left, so what it holds is bounded by the room and not by its history.
 *
 * Not thread-safe: the room calls it under its own lock, where a verdict and the change it calls for are one
 * step. No call suspends.
 *
 * @param self this member's own peer id. An entry under it is refused: the host tells a member of its own
 *   seat in the `Welcome` alone.
 */
internal class HostStatementJudge(private val self: PeerId) {
    /** What the latest `Welcome` proved and counted. */
    private class Home(val roomId: String, val hostKey: DidKey, val own: AdmissionId, val admitted: Long)

    /** A member on the roster. [listed] is the last notice the latest `Welcome` listed for it, 0 for none. */
    private class Row(val admission: Long, val lastNotice: Int, val listed: Int)

    private sealed interface Phase {
        /** No `Hello` said, so nobody to listen to. */
        data object Silent : Phase

        /** Between a `Hello` and the `Welcome` that answers it. */
        class Waiting(val nonce: ByteArray) : Phase {
            /** Who signed the challenges kept for this `Hello`: any of them may turn out to be the host. */
            var candidates: Set<ChallengeSigner> = emptySet()
            val held = ArrayList<HostSaid>()
            var heldBytes = 0
        }

        /** Too much came while waiting. Only another `Hello` leads out. */
        data object Overrun : Phase

        /** The latest `Hello` is answered. */
        data object Settled : Phase
    }

    private var phase: Phase = Phase.Silent
    private var home: Home? = null
    private val roster = LinkedHashMap<String, Row>()

    /** This member's own admission, once a `Welcome` has named it. */
    val seat: AdmissionId? get() = home?.own

    /** The highest admission counted (*high*). Everyone at or below it has been told of, or is [expected]. */
    private var high = 0L

    /** The admissions the latest `Welcome` listed whose entry has not come, each with its last notice. */
    private val expected = HashMap<Long, Int>()

    /** The latest notice about each [expected] admission that has had one, waiting for its entry. */
    private val early = HashMap<Long, HostClaim.Notice>()

    /**
     * This member said `Hello` with [nonce]: from here until the `Welcome` that answers it, what the host says
     * is held. Whatever was held for an earlier `Hello` is dropped, since the next list covers it.
     */
    fun saidHello(nonce: ByteArray) {
        phase = Phase.Waiting(nonce.copyOf())
    }

    /**
     * [signers] signed the challenges that this member has answered for its latest `Hello`, and still keeps
     * ([AnsweredHello]). Before the first `Welcome`, only what such a key signed about such a room is held.
     *
     * They take the place of those named before, and are not added to them: a `Welcome` counts only over a challenge
     * that is kept, so nobody else can turn out to be the host (#4917).
     *
     * So a stranger's statements take no place from the host's. Nothing true is lost: a host says nothing to
     * a member it has not seated, and seats it only once its challenge is answered. A stranger can sign a
     * challenge too, and then its statements do count towards [MAX_HELD]; one that can do that can end the
     * join anyway, with a refusal, which nobody signs.
     */
    fun answered(signers: Set<ChallengeSigner>) {
        (phase as? Phase.Waiting)?.candidates = signers
    }

    /**
     * [peerId] left this member's roster by its own doing, as when it gave up on a link the host still
     * holds. Its entry is taken again only once a later `Welcome` lists it.
     */
    fun lost(peerId: PeerId) {
        roster -= peerId.value
    }

    /**
     * Takes [answer] if it answers the latest `Hello` (rule 5), and then judges what was held, in the order it
     * came (rule 6). Otherwise one [HostVerdict.Refused], and the wait goes on.
     */
    fun welcomed(answer: CheckedWelcome): List<HostVerdict> {
        val waiting = phase as? Phase.Waiting ?: return refused("no Hello is waiting for a welcome")
        val welcome = answer.welcome
        if (!welcome.joinerNonce.contentEquals(waiting.nonce)) return refused("the welcome answers an earlier Hello")
        home?.strangerIn(welcome.roomId, welcome.hostKey)?.let { return refused(it) }

        val before = home?.own
        val sameRun = before?.run == welcome.admission.run
        val listed = welcome.live.associate { it.number to it.lastNotice }
        val gone = roster.filterValues { !sameRun || (it.admission !in listed && it.admission <= welcome.admitted) }

        roster -= gone.keys
        for (kept in roster) kept.setValue(kept.value.let { Row(it.admission, it.lastNotice, listed[it.admission] ?: 0) })
        expected.clear()
        expected += listed - roster.values.map { it.admission }.toSet()
        early.clear()
        high = if (sameRun) maxOf(high, welcome.admitted) else welcome.admitted
        home = Home(welcome.roomId, welcome.hostKey, welcome.admission, welcome.admitted)
        phase = Phase.Settled

        val how = when (before) {
            null -> Seating.Admitted
            welcome.admission -> Seating.Resumed
            else -> Seating.Readmitted
        }
        return listOf(HostVerdict.Seated(how, welcome)) +
            gone.map { (peerId, row) -> HostVerdict.Dropped(PeerId(peerId), row.admission, LeaveReason.Unobserved) } +
            waiting.held.flatMap(::judge)
    }

    /**
     * Why [claim] would be refused now even if its host did sign it, or `null` when only its signature can tell.
     * Ask before the signature is checked, which is what costs: a stranger can send frames as fast as the link
     * takes them, and a host sends a member every entry again each time it reconnects.
     *
     * `null` accepts nothing. The checked statement is judged in full by [hear], since this may have changed
     * while its signature was checked. While a `Welcome` is awaited only the key and the room are compared: that
     * `Welcome` may name another run, and says anew who is here.
     */
    fun whyNot(claim: HostClaim): String? = when (val now = phase) {
        Phase.Silent -> "no Hello has been said"
        Phase.Overrun -> "too much was said before the welcome, and Hello has not been said again"
        // Another host's word whatever the welcome says, so it takes no place among the held.
        is Phase.Waiting -> now.stranger(claim)
        Phase.Settled -> settledHome().whyNot(claim)
    }

    /** Judges [said], or holds it while a `Welcome` is awaited. Never empty. */
    fun hear(said: HostSaid): List<HostVerdict> = whyNot(said.claim)?.let(::refused) ?: when (val now = phase) {
        is Phase.Waiting -> listOf(hold(now, said))
        else -> judge(said)
    }

    /**
     * Judges the [notice] a superseded refusal carries (rule 4). At once, even while waiting: the refusal is
     * the answer to the `Hello`, and no `Welcome` will follow.
     *
     * A member that was never admitted has no proven host whose word could end its room, so to it this is a
     * refusal like any other. So is a notice about any admission but its own.
     */
    fun hearRefusal(notice: HostSaid.Notice): RefusalVerdict {
        val claim = notice.claim
        val home = home ?: return RefusalVerdict.Ordinary("this member has no seat to lose")
        home.outsider(claim)?.let { return RefusalVerdict.Ordinary(it) }
        if (claim.admission != home.own) return RefusalVerdict.Ordinary("the notice is about admission ${claim.admission.number}, not this member's ${home.own.number}")
        val news = claim.notice.news as? News.Superseded ?: return RefusalVerdict.Ordinary("the notice says something else of this member's seat")
        return RefusalVerdict.SeatTaken(PeerId(news.by))
    }

    private fun Phase.Waiting.stranger(claim: HostClaim): String? = when (val home = home) {
        null -> "no challenge answered for this Hello names its key and room".takeIf { ChallengeSigner(claim.roomId, claim.hostKey) !in candidates }
        else -> home.strangerIn(claim.roomId, claim.hostKey)
    }

    private fun hold(waiting: Phase.Waiting, said: HostSaid): HostVerdict {
        if (waiting.held.size == MAX_HELD || said.claim.size > MAX_HELD_BYTES - waiting.heldBytes) {
            phase = Phase.Overrun
            return HostVerdict.SayHelloAgain
        }
        waiting.held += said
        waiting.heldBytes += said.claim.size
        return HostVerdict.Held
    }

    private fun settledHome(): Home = checkNotNull(home) { "a statement was judged before any welcome" }

    private fun judge(said: HostSaid): List<HostVerdict> {
        val home = settledHome()
        home.whyNot(said.claim)?.let { return refused(it) }
        return when (said) {
            is HostSaid.Entry -> takeEntry(home, said.claim.entry)
            is HostSaid.Notice -> listOf(if (said.claim.admission == home.own) takeOwn(said.claim) else takeNotice(said.claim))
        }
    }

    /** Why [claim] is refused, true or not: every refusal of a settled member is one of these. */
    private fun Home.whyNot(claim: HostClaim): String? = outsider(claim) ?: when (claim) {
        is HostClaim.Entry -> whyNotEntry(claim.entry)
        is HostClaim.Notice -> if (claim.admission == own) whyNotOwn(claim) else whyNotNotice(claim)
    }

    /** Rule 2. */
    private fun whyNotEntry(entry: HostRosterEntryV2): String? {
        val admission = entry.admission.number
        val holder = roster[entry.peerId]
        return when {
            entry.peerId == self.value -> "the entry is under this member's own peer id"
            admission !in expected && admission <= high -> "admission $admission has left, or is here already"
            holder != null && holder.admission >= admission -> "admission ${holder.admission} has ${entry.peerId}, and is later than $admission"
            else -> null
        }
    }

    private fun takeEntry(home: Home, entry: HostRosterEntryV2): List<HostVerdict> {
        val admission = entry.admission.number
        val holder = roster[entry.peerId]
        roster[entry.peerId] = Row(admission, lastNotice = 0, listed = expected.remove(admission) ?: 0)
        high = maxOf(high, admission)
        return listOfNotNull(
            holder?.let { HostVerdict.Dropped(PeerId(entry.peerId), it.admission, LeaveReason.Unobserved) },
            HostVerdict.Added(entry, joinedAfter = admission > home.admitted),
            early.remove(admission)?.let { waited -> whyNotNotice(waited)?.let(HostVerdict::Refused) ?: takeNotice(waited) },
        )
    }

    /** Rule 3. */
    private fun whyNotNotice(claim: HostClaim.Notice): String? {
        val admission = claim.admission.number
        val number = claim.notice.number
        val row = roster[claim.notice.peerId]
        return when {
            row != null && row.admission == admission -> when {
                number <= row.lastNotice -> "notice $number about admission $admission is no later than ${row.lastNotice}"
                number < row.listed -> "notice $number about admission $admission is older than the welcome, which lists ${row.listed}"
                else -> null
            }
            admission in expected -> {
                val waiting = early[admission]?.notice?.number ?: 0
                "notice $number about admission $admission is no later than one waiting".takeIf { claim.departure() == null && number <= waiting }
            }
            admission > high && claim.departure() != null -> null
            else -> "admission $admission is not here as ${claim.notice.peerId}"
        }
    }

    private fun takeNotice(claim: HostClaim.Notice): HostVerdict {
        val admission = claim.admission.number
        val row = roster[claim.notice.peerId]
        return when {
            row != null && row.admission == admission -> takeAbout(row, claim)
            admission in expected -> takeEarly(claim)
            // It left before its entry came. Counted, so a later copy of the entry is refused.
            else -> {
                high = admission
                HostVerdict.Noted
            }
        }
    }

    private fun takeAbout(row: Row, claim: HostClaim.Notice): HostVerdict {
        val peerId = PeerId(claim.notice.peerId)
        claim.departure()?.let { reason ->
            roster -= claim.notice.peerId
            return HostVerdict.Dropped(peerId, row.admission, reason)
        }
        roster[claim.notice.peerId] = Row(row.admission, claim.notice.number, row.listed)
        return when (val news = claim.notice.news) {
            is News.Paused -> HostVerdict.Paused(peerId, news.untilEpochMillis)
            else -> HostVerdict.Unpaused(peerId)
        }
    }

    /** One about an admission whose entry is still to come. */
    private fun takeEarly(claim: HostClaim.Notice): HostVerdict {
        val admission = claim.admission.number
        if (claim.departure() != null) {
            expected -= admission
            early -= admission
        } else {
            early[admission] = claim
        }
        return HostVerdict.Noted
    }

    /** Rule 4. */
    private fun whyNotOwn(claim: HostClaim.Notice): String? =
        if (claim.notice.news is News.Superseded) null else "a notice about this member itself counts only as superseded, not ${claim.notice.news}"

    private fun takeOwn(claim: HostClaim.Notice): HostVerdict = when (val news = claim.notice.news) {
        is News.Superseded -> HostVerdict.SeatTaken(PeerId(news.by))
        else -> error("whyNotOwn refuses $news")
    }

    /** Why [claim] is not this host's word in this run (rule 1), or `null` when it may be. */
    private fun Home.outsider(claim: HostClaim): String? =
        strangerIn(claim.roomId, claim.hostKey) ?: "it is from another run of the host".takeIf { claim.admission.run != own.run }

    /** Why [roomId] and [hostKey] are not this home's (rule 1), or `null` when they are. */
    private fun Home.strangerIn(roomId: String, hostKey: DidKey): String? = when {
        hostKey != this.hostKey -> "it is signed by another host key"
        roomId != this.roomId -> "it is about another room"
        else -> null
    }

    private fun HostClaim.Notice.departure(): LeaveReason? = when (val news = notice.news) {
        News.Left -> LeaveReason.Normal
        News.Expired -> LeaveReason.PartitionExpired
        is News.Superseded -> LeaveReason.Superseded(PeerId(news.by))
        is News.Paused, News.Unpaused -> null
    }

    private fun refused(reason: String): List<HostVerdict> = listOf(HostVerdict.Refused(reason))

    companion object {
        /** How many statements are held for one `Welcome`. */
        const val MAX_HELD: Int = 256

        /** How many bytes of them, as they came on the wire. */
        const val MAX_HELD_BYTES: Int = 1 shl 20
    }
}
