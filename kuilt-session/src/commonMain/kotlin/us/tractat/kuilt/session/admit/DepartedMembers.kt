package us.tractat.kuilt.session.admit

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.GrantTrust
import us.tractat.kuilt.identity.RevocationList

/**
 * **Host only.** For each holder whose membership left, the peer id it held and the last pass the
 * host signed it, kept while that pass is good: not run out, and not voided by the host's
 * [RevocationList] (#3222, #3745, #3762; spec *Membership and the wire*, Decided 34).
 *
 * The holder is a [GrantSubject]: the persona a member was admitted as, when it had one, and its
 * device key otherwise (personas Task 5.5, the wall ruled on #3949). So any valid device of a
 * persona takes a departed member's record back, and the device that left need not be the one that
 * returns.
 *
 * Two uses. The id is what lets a device that comes back on a pass be announced as the same device
 * returning ([us.tractat.kuilt.session.ReturningMark.previousId]). The pass is what lets a device back
 * in whose last renewal the host signed and sent but the link lost: the device holds the pass before
 * it, and the host checks the one it signed ([pass]) as it checks a presented one. The record is never
 * the only way in: a device this has forgotten — after a host restart, say — still gets back in on a
 * good pass it presents, and is announced with no previous id.
 *
 * - **Forgotten when the pass is no longer good**, lazily: every read and write first drops the
 *   records whose [Grant.notAfter] is at or before `now`, and those whose pass [revocations] now
 *   voids — a revocation made after the record was written included. A record outlives no pass that
 *   could use it.
 * - **One record per holder.** It names the id the latest departure held, so a device with several tabs
 *   that all left is announced under the id that left last. Of their passes it keeps the good one the
 *   host issued last (by [Grant.issuedAt], then the later-ending on a tie), the pass the device's own
 *   store would keep. For a persona holder, a pass naming the persona comes before one naming a key,
 *   however much newer: a v12 device of the persona leaves with a pass only its own key can use, and
 *   it must not displace the pass every device of the persona can. A revocation voids a device's passes issued before one cutoff, so it can void
 *   the kept pass only by voiding every other one too: a voided pass never displaces a good one, at
 *   the departure or later. One exception to "issued last": a pass dated more than
 *   [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] ahead when the record is written, which
 *   [GrantTrust.verify] would refuse as `NotYetValid`, gives way to one that is not, as the device's
 *   store gives up a post-dated pass for a fresh one. The cost: an earlier pass that runs out later
 *   than the kept one is not kept.
 * - **Taken on return** ([take]): a key back in the room is a member again, and its next departure
 *   writes a new record.
 * - **Bounded.** A pass that never expires would keep its record for the host's life, so at most
 *   [capacity] are kept, the oldest departure forgotten first. A forgotten record costs the previous
 *   id on the mark, and a device whose last renewal was lost then comes back on what it holds.
 *
 * Not thread-safe: the room calls it under its own lock. [revocations] takes its own leaf lock.
 */
internal class DepartedMembers(
    private val revocations: RevocationList,
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    private class Record(val previousId: PeerId, val pass: Grant)

    // Insertion order is the eviction order.
    private val records = LinkedHashMap<GrantSubject, Record>()

    /**
     * The membership [holder] held under [previousId] has left at [now]; [pass] is the last the host
     * signed it. Of [pass] and the one an earlier departure of [holder] left, the record keeps the
     * good one issued last, preferring one not post-dated at [now], and is dropped if neither is good.
     */
    fun record(holder: GrantSubject, previousId: PeerId, pass: Grant, now: Long) {
        prune(now)
        val earlier = records.remove(holder)?.pass
        val kept = listOfNotNull(earlier, pass).filter { it.isGoodAt(holder, now) }.maxWithOrNull(preferredAt(holder, now)) ?: return
        records[holder] = Record(previousId, kept)
        while (records.size > capacity) records.remove(records.keys.first())
    }

    /** The last pass the host signed [holder] while a membership of it was here, as kept at [now]; null when none is. */
    fun pass(holder: GrantSubject, now: Long): Grant? {
        prune(now)
        return records[holder]?.pass
    }

    /** The id [holder] last held, forgetting the record; null when none is remembered at [now]. */
    fun take(holder: GrantSubject, now: Long): PeerId? {
        prune(now)
        return records.remove(holder)?.previousId
    }

    /** How many departures are remembered at [now]. */
    fun size(now: Long): Int {
        prune(now)
        return records.size
    }

    fun clear() {
        records.clear()
    }

    private fun prune(now: Long) {
        records.entries.removeAll { (holder, record) -> !record.pass.isGoodAt(holder, now) }
    }

    /**
     * Not run out at [now], and not issued before its subject's cutoff, a key's or a persona's, nor
     * before [holder]'s: a key pass a persona member was issued at protocol 12 is voided by revoking
     * the persona too. The key of a device that returns is checked when it presents the pass
     * ([GrantTrust.verify]), not here: the device that left need not be the one that returns. A device
     * coming back on that key pass as its key alone, claiming no persona, finds no record under the
     * persona; the room voids the pass it presents by the persona's cutoff instead, from the persona it
     * last signed that key a pass as.
     */
    private fun Grant.isGoodAt(holder: GrantSubject, now: Long): Boolean {
        val cutoffs = listOfNotNull(revocations.notBefore(subject), revocations.notBefore(holder))
        return stillGood(cutoffs.maxOrNull(), now)
    }

    companion object {
        /** Past this, a host forgets the oldest departure first. */
        const val DEFAULT_CAPACITY: Int = 256

        /**
         * The pass not post-dated at [now], then one naming [holder] itself over one naming a key of it,
         * then the one issued later, then the one that runs out later ([Grant.NO_EXPIRY] is the largest
         * `Long`): greatest first under `maxWith`.
         */
        private fun preferredAt(holder: GrantSubject, now: Long): Comparator<Grant> =
            compareBy<Grant>({ !it.isPostDatedAt(now) }, { it.subject == holder }, { it.issuedAt }, { it.notAfter })
    }
}
