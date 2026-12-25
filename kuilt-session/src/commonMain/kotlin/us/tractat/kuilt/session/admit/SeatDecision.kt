package us.tractat.kuilt.session.admit

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.PersonaId
import kotlin.time.Instant

/**
 * A seat the host is still holding for a joiner: a member that was admitted and has not left. [key]
 * is the device key that member proved when it was admitted. The peer id is not a field: seats are
 * held in a `Map<PeerId, Seat>`, which is what makes "one seat per id" a property of the type.
 *
 * [lastContact] is when the host last heard anything from the member. It breaks the tie when one key
 * holds several partitioned seats: the one heard from most recently is the one a new id restores
 * (Decided 30). It is not when the host noticed the silence — a closed transport is noticed at once
 * and a quiet one only after the heartbeat timeout, so that order can disagree with this one.
 *
 * [persona], [vetting] and [admittedAtMs] are what the seat was admitted as, for whom, and when. Only
 * [decideClaim] reads them; [decideSeat] sees the seats it lets through.
 */
internal data class Seat(
    val key: DidKey,
    val liveness: SeatLiveness,
    val lastContact: Instant,
    val persona: PersonaId?,
    val vetting: Vetting,
    val admittedAtMs: Long,
)

/** Whether a held seat's member is reachable right now. */
internal enum class SeatLiveness {
    /** The member's link is up. */
    Connected,

    /** The member's link is down and the host is holding its seat inside the reconnect window. */
    Partitioned,
}

/**
 * What the host does with a joiner that has just proved its device key: the key → seat table, one
 * variant per outcome.
 */
internal sealed interface SeatDecision {
    /** The verdicts for a claimed id that holds no seat: what [decideSeat] answers from the key alone. */
    sealed interface FreshId : SeatDecision

    /**
     * The verdicts that seat a **new membership the host's `AdmissionPolicy` must vet** (#3220):
     * [Ordinary], and [AdditionalSeat], which is a new membership too (plan Amendment C). Never
     * [Returning], which a valid grant lets in unasked, and never a restore. `newcomerRequest` takes
     * one, so the room cannot build a policy request from any other verdict.
     */
    sealed interface Newcomer : FreshId

    /**
     * The claimed id holds a seat under the proven key, connected or partitioned: the same membership
     * comes back.
     */
    data class Restore(val peerId: PeerId) : SeatDecision

    /**
     * The claimed id holds no seat, but the proven key holds the **partitioned** seat [previous]: the
     * same device came back under a fresh id, and the new id inherits that membership. With several,
     * [previous] is the one heard from most recently (Decided 30).
     */
    data class RestoreUnderNewId(val previous: PeerId) : FreshId

    /**
     * The claimed id's seat is to be given up, and the joiner's key decided again without it
     * ([decideSeat] on the seats that remain), which answers one of the [FreshId] verdicts. Two
     * causes reach it:
     * - [decideSeat]'s rule 3: the seat is held **partitioned** under a different key. This is how a
     *   device whose key store was cleared, and whose peer id is durable, gets back in with no prompt
     *   (Decided 18); the key it now holds may have seats of its own (Decided 30).
     * - [decideClaim], never [decideSeat]: the seat is held under the joiner's **own** key, connected
     *   or partitioned, and is not the joiner's to come back to ([SeatClaim.mayNotKeep]).
     *
     * [decideClaim] says when it is given up: before the policy is asked, or only for its `Admit`.
     */
    data class ReleaseAndAdmit(val released: PeerId) : SeatDecision

    /**
     * The claimed id holds no seat, and every seat the proven key holds is connected: another tab of
     * the same device. It is admitted to a seat of its own, and no seat is superseded (Decided 30).
     */
    data object AdditionalSeat : Newcomer

    /** Neither the id nor the key holds a seat, and the joiner presented a valid grant. */
    data object Returning : FreshId

    /**
     * Terminal refusal: the claimed id holds a **connected** seat under a different key — a different
     * device claiming a present member's id (Decided 18).
     */
    data object KeyConflict : SeatDecision

    /** Neither the id nor the key holds a seat, and no valid grant: ordinary admission. */
    data object Ordinary : Newcomer
}

/**
 * The key → seat decision for a joiner that claimed [claimedId] and proved [provenKey], against the
 * seats the host holds at Proof time.
 *
 * Pure: no clock, no lock, no I/O, and it never throws. The caller reads [held] under the room lock
 * **when the Proof arrives**, not when the Challenge went out, since a `Goodbye` or a window expiry
 * can land between the two. Whether the grant is valid is decided before this is called, so
 * [holdsValidGrant] is the verdict, not the grant.
 *
 * [held] holds **joiner seats only, never the host's own.** A joiner presenting the host's key is
 * decided against the joiner seats that key holds like any other key, so the host's second tab gets
 * a seat of its own, and gets that seat back on a later Hello (Decided 30). Where leaving the host's
 * seat out matters today is rule 1: with it in [held], a joiner claiming the host's own **peer id**
 * under the host's key would be told [SeatDecision.Restore] of the host's membership. A joiner on
 * the host's key under a fresh id would not notice: the host's seat is never partitioned, so it would
 * get [SeatDecision.AdditionalSeat] where it now gets [SeatDecision.Ordinary]. Both are
 * [SeatDecision.Newcomer]s, which the host's policy vets alike (plan Amendment C), so the first tab
 * on the host's key is decided by rules 6–7 and a later one by rule 5 (plan Amendment J).
 *
 * The precedence, first match wins:
 * 1. the claimed id holds a seat under the proven key → [SeatDecision.Restore];
 * 2. the claimed id holds a connected seat under another key → [SeatDecision.KeyConflict];
 * 3. the claimed id holds a partitioned seat under another key → [SeatDecision.ReleaseAndAdmit],
 *    and the caller decides again without that seat, which reaches rules 4–7;
 * 4. the proven key holds a partitioned seat → [SeatDecision.RestoreUnderNewId], naming the one
 *    with the latest [Seat.lastContact];
 * 5. the proven key holds only connected seats → [SeatDecision.AdditionalSeat];
 * 6. [holdsValidGrant] → [SeatDecision.Returning];
 * 7. otherwise → [SeatDecision.Ordinary].
 *
 * So a grant never overrides a held seat, and a connected seat is never superseded by another id.
 *
 * **Falling through means deciding again.** When a restore cannot be carried out — the reconnect
 * window refuses it, or the device was revoked since it was admitted — the caller calls this again
 * with the seat removed from [held], and acts on that answer. It does not substitute
 * [SeatDecision.Ordinary]: the answer may be [SeatDecision.Returning], or another seat under the same
 * key. [SeatDecision.ReleaseAndAdmit] asks for that same re-decision once the seat is released.
 * Revocation and delegations are [decideClaim]'s to check; this function never sees them.
 *
 * **One key may hold many seats (Decided 30), so nothing here assumes one.** Ties on
 * [Seat.lastContact] go to the lowest peer id, so the answer never depends on the map's iteration
 * order.
 */
internal fun decideSeat(
    claimedId: PeerId,
    provenKey: DidKey,
    held: Map<PeerId, Seat>,
    holdsValidGrant: Boolean,
): SeatDecision {
    val byId = held[claimedId]
    return when {
        byId == null -> decideFreshId(provenKey, held, holdsValidGrant)
        byId.key == provenKey -> SeatDecision.Restore(claimedId)
        byId.liveness == SeatLiveness.Connected -> SeatDecision.KeyConflict
        else -> SeatDecision.ReleaseAndAdmit(released = claimedId)
    }
}

/** Rules 4–7 of [decideSeat]: the claimed id holds no seat in [held], so the key alone decides. */
private fun decideFreshId(provenKey: DidKey, held: Map<PeerId, Seat>, holdsValidGrant: Boolean): SeatDecision.FreshId {
    val keySeats = held.entries.filter { it.value.key == provenKey }
    val mostRecent = keySeats
        .filter { it.value.liveness == SeatLiveness.Partitioned }
        .sortedWith(compareByDescending<Map.Entry<PeerId, Seat>> { it.value.lastContact }.thenBy { it.key.value })
        .firstOrNull()
    return when {
        mostRecent != null -> SeatDecision.RestoreUnderNewId(previous = mostRecent.key)
        keySeats.isNotEmpty() -> SeatDecision.AdditionalSeat
        holdsValidGrant -> SeatDecision.Returning
        else -> SeatDecision.Ordinary
    }
}

/**
 * What a joiner that proved [key] asks for: a seat under [id], as [persona] (`null` for its device),
 * let in as [shown].
 *
 * [shown] is the room's last judgement of the delegation, which may have stopped holding since. What makes
 * that safe is the order in `SeamRoom.settleSeat`: under the same lock, `settlePersona` finds that it no
 * longer stands, and the ruling is thrown away, before the room pins anyone or takes the step. Only
 * `settleSpentWindow` reads the ruling earlier, to see whether it uses a window already spent. The claim is
 * then judged and decided again.
 *
 * [pass] is whom the joiner's pass was given to it as, or `null` when it holds none that is still good.
 * [cutoff] is when the host revoked the key or the persona, whichever is later, or `null` for neither.
 */
internal class SeatClaim(
    val id: PeerId,
    val key: DidKey,
    val persona: PersonaId?,
    val shown: Vetting,
    val pass: Vetting?,
    val cutoff: Long?,
) {
    /**
     * Whether [seat] is this key's, and names a person whom the joiner does not show it acts for now
     * (#4261). Such a seat is given up whatever the policy says of the joiner: kept, it would outlive a
     * refusal, and heal on the next heartbeat still naming the person.
     */
    fun namesAnother(seat: Seat): Boolean = seat.key == key && seat.vetting is Vetting.For && seat.vetting != shown

    /**
     * Whether [seat] is this key's, but not the joiner's to come back to:
     * - it was admitted before [cutoff] (Decided 14); or
     * - it was admitted as someone else than [shown] (#4261). A restore keeps the seat's
     *   `Member.actingFor`, so a revoked agent would go on naming its person, and a plain one would never
     *   gain its own. A plain seat asked for as another persona is not one of these: [decideClaim]
     *   refuses that outright ([SeatStep.WrongPersona]).
     */
    fun mayNotKeep(seat: Seat): Boolean =
        seat.key == key &&
            ((cutoff != null && seat.admittedAtMs < cutoff) || namesAnother(seat) || (seat.vetting != shown && seat.persona == persona))
}

/** The policy's [decision] about a joiner let in as [about]. It says nothing about any other. */
internal class PolicyVerdict(val decision: AdmissionDecision, val about: Vetting)

/**
 * The right to be added to the roster, as [vetting]. [decideClaim] gives them out, and nothing outside this
 * package can make one, so the room cannot add a member without the comparison that function makes. A
 * file in this package still could: none should.
 */
internal sealed interface SeatRight {
    val vetting: Vetting
}

private class Compared(override val vetting: Vetting) : SeatRight

/** What the room does next for a joiner: see [decideClaim]. */
internal sealed interface SeatStep {
    /** The joiner comes back to the seat its own id [peerId] holds. */
    class Restore(val peerId: PeerId) : SeatStep

    /** The joiner takes over the partitioned seat [previous], under its new id. */
    class TakeOver(val previous: PeerId, val right: SeatRight) : SeatStep

    /** The joiner is let in unasked on its pass. */
    class Return(val right: SeatRight) : SeatStep

    /** The policy said yes: the joiner is a new member, on [terms]. */
    class Admit(val terms: GrantTerms, val right: SeatRight) : SeatStep

    /** [seat] is given up, and the claim decided again without it. */
    class Release(val seat: PeerId) : SeatStep

    /** The host's policy decides about [newcomer], and the claim is then decided again. */
    class Ask(val newcomer: SeatDecision.Newcomer) : SeatStep

    /** The policy said no. */
    class Refuse(val code: RejectCode) : SeatStep

    /** The key's own [seat] was admitted as another persona than the joiner proved, or as its device: refuse the joiner. */
    class WrongPersona(val seat: PeerId) : SeatStep

    /** The claimed id is held, connected, by another device. */
    data object KeyConflict : SeatStep
}

/**
 * [step], and whether the person the joiner shows it acts for must be pinned before it is taken: true
 * for a step that seats the joiner, or that gives up a seat for a joiner the policy said yes to. So the
 * policy has always said yes to an agent of that person first: now, or when it let the joiner into the seat
 * or gave it the pass it comes back on.
 */
internal class SeatRuling(val step: SeatStep, val pinFirst: Boolean)

/**
 * Whether [claim] gets a seat among those [held], and which seat goes first (#4465). It
 * compares whom each seat, the pass and the policy's [answer] were [vetted][Vetting] for with whom the
 * joiner shows it is now, and no seat is given without it.
 *
 * Three more places compare a pass, before this is called, to choose the one it is told of:
 * `SeamRoom.returnPass`, `SeamRoom.presentedPass` and `GrantTrust.verify`.
 *
 * Pure, like [decideSeat], which it asks once the seats the joiner may not keep are set aside. It gives
 * up one seat at a time: the room does so and asks again, until the step ends the exchange.
 *
 * **1. A partitioned seat of the key that names another person goes first**, under any id
 * ([SeatClaim.namesAnother]). An agent back under a new id leaves its old seat under the old one, where
 * a heartbeat would heal it. A connected seat is a member who is here, and stays: a revocation evicts
 * nobody (Decided 12).
 *
 * For a seat under another id this is best effort, since only a call of this looks. A seat that drops
 * after the last one stays, naming the person, until its window ends or it heals. Two orders get there,
 * both accepted, and neither seats anyone the policy did not vet:
 * - [spent] names a seat whose reconnect window was spent on this joiner. That must be acted on first,
 *   so nothing is given up here, and the restore ends the exchange.
 * - The policy runs out or throws, or the pin fails. The exchange ends with no further call.
 *
 * **2. Then the key decides** ([decideSeat]), without the seats the joiner may not keep
 * ([SeatClaim.mayNotKeep]): the claimed id's own is given up, and any other is as if not there, so it is
 * never taken over. A partitioned one then ends when its window does. A pass counts only when it was
 * given to the joiner as whom it shows it is: beside any other delegation, or none, the policy is asked
 * as at a first join (ruled 2026-12-24).
 *
 * **3. A seat comes back only as what it was admitted as.** A restore or a takeover keeps the seat's
 * `Member.persona`. So a key that held a seat as a persona could otherwise come back claiming none, be
 * judged as its device, and keep the persona on every roster after the persona revoked it. The other way, a
 * device seat would be stamped with a persona nobody proved it for at admission. Both are refused
 * ([SeatStep.WrongPersona]), and nobody is pinned: the policy never heard of the person such a joiner
 * shows, who may be made up (#4474).
 *
 * **4. The claimed id's seat is vetted for before it is given up** (#3220). When the key without it is a
 * newcomer, the policy is asked with the seat still held, and only its `Admit` gives the seat up. So
 * nobody evicts a partitioned member by knocking under its id, and an agent seated as itself, then
 * refused as a person's, keeps the seat it was vetted for. Two cases need no vetting: a key with a seat
 * or a good pass of its own, and a seat that names another person. That last joiner proved the seat's
 * key, so no other device can bring it about by knocking. Someone who can rewrite the agent's frames can,
 * by stripping the delegation, which rides unsigned; they could drop its frames and cost it the seat too.
 */
internal fun decideClaim(claim: SeatClaim, held: Map<PeerId, Seat>, answer: PolicyVerdict?, spent: PeerId?): SeatRuling {
    if (spent == null) {
        val unshown = held.entries.firstOrNull { it.value.liveness == SeatLiveness.Partitioned && claim.namesAnother(it.value) }
        if (unshown != null) return SeatRuling(SeatStep.Release(unshown.key), pinFirst = false)
    }
    // An answer about whom the joiner no longer shows it is, is no answer about it: it is asked again.
    val verdict = answer?.takeIf { it.about == claim.shown }?.decision
    return when (val decision = decideByKey(claim, held)) {
        is SeatDecision.Restore -> comeBack(decision.peerId, claim, held) { SeatStep.Restore(decision.peerId) }
        is SeatDecision.RestoreUnderNewId -> comeBack(decision.previous, claim, held) { SeatStep.TakeOver(decision.previous, Compared(it.vetting)) }
        SeatDecision.Returning -> SeatRuling(SeatStep.Return(Compared(claim.shown)), pinFirst = true)
        is SeatDecision.Newcomer -> decideNewcomer(decision, claim, verdict)
        SeatDecision.KeyConflict -> SeatRuling(SeatStep.KeyConflict, pinFirst = false)
        is SeatDecision.ReleaseAndAdmit -> {
            val without = decideByKey(claim, held - decision.released)
            val vetFirst = without is SeatDecision.Newcomer && !claim.namesAnother(held.getValue(decision.released))
            if (vetFirst && verdict !is AdmissionDecision.Admit) {
                decideNewcomer(without, claim, verdict)
            } else {
                SeatRuling(SeatStep.Release(decision.released), pinFirst = verdict is AdmissionDecision.Admit)
            }
        }
    }
}

/** [decideSeat] for [claim], without the seats it may not keep. */
private fun decideByKey(claim: SeatClaim, held: Map<PeerId, Seat>): SeatDecision =
    if (held[claim.id]?.let(claim::mayNotKeep) == true) {
        SeatDecision.ReleaseAndAdmit(released = claim.id)
    } else {
        decideSeat(claim.id, claim.key, held.filterValues { !claim.mayNotKeep(it) }, holdsValidGrant = claim.pass == claim.shown)
    }

/** [step] to the key's own [seat], if it was admitted as the persona the joiner proved. */
private inline fun comeBack(seat: PeerId, claim: SeatClaim, held: Map<PeerId, Seat>, step: (Seat) -> SeatStep): SeatRuling {
    val own = held.getValue(seat)
    return if (own.persona == claim.persona) SeatRuling(step(own), pinFirst = true) else SeatRuling(SeatStep.WrongPersona(seat), pinFirst = false)
}

private fun decideNewcomer(newcomer: SeatDecision.Newcomer, claim: SeatClaim, verdict: AdmissionDecision?): SeatRuling = when (verdict) {
    null -> SeatRuling(SeatStep.Ask(newcomer), pinFirst = false)
    is AdmissionDecision.Admit -> SeatRuling(SeatStep.Admit(verdict.grant, Compared(claim.shown)), pinFirst = true)
    is AdmissionDecision.Reject -> SeatRuling(SeatStep.Refuse(verdict.code), pinFirst = false)
}
