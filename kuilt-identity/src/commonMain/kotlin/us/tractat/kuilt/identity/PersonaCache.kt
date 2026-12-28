package us.tractat.kuilt.identity

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.PersonaCache")

/**
 * What a host knows about other people's personas: one [PersonaGraph] per persona, kept within a
 * bound, so it can tell whether a device still speaks for the persona it says it does.
 *
 * A friend joins your room as a persona from her phone, and later from her laptop. Each device brings
 * the persona's statements with it. The host merges them here, so when her phone is lost and her
 * laptop revokes it, the host hears the revocation once and refuses the phone from then on, whichever
 * device carried the news.
 *
 * **Who gets space.** A persona is cached only once the host has admitted a device presenting it
 * (`presenterAdmitted` on [merge]) or issued it a pass that has not run out ([recordPassIssuedTo]).
 * Anyone can mint a persona, so a flood of throwaway inceptions from joiners the host refuses buys
 * nothing. Only an admitted presenter's statements are merged in full. From anyone else, a pass
 * holder's presenter included, only the revocations and retirements that stand are merged, with the
 * statements they name: news travels with anyone, and junk travels with nobody.
 *
 * **The bound.** At most `bound` personas are kept that hold no live pass, nor a retirement, nor a
 * standing statement that makes a key invalid. Past it, the one least recently admitted is evicted.
 * Three kinds of entry are kept beyond the bound (spec § *Rooms*):
 * - a persona holding a **live pass**, one the host issued it that may still be presented, so news
 *   the host heard for that persona is kept while the pass may come back. The pin lasts until the
 *   `notAfter` of the latest pass recorded for it, plus [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS], on
 *   the clock [merge] is told the time by (#4159). A room issues every persona it admits a pass,
 *   so a pin that never lapsed would keep every persona a room ever admitted, and the bound would
 *   evict nothing. **A pass with no expiry ([Grant.NO_EXPIRY]) pins its persona forever:** a room
 *   whose terms never expire (`GrantTerms(Duration.INFINITE)`) keeps every persona it admits, and
 *   under an open policy that is every throwaway too;
 * - a persona holding a **standing revocation**, one that counts in its graph, or a standing
 *   **reveal** that kills an endorsement of its key (#4066), so the device made invalid cannot come
 *   back on its stale statements once the entry is gone (#4109, #4159). Under an open policy anyone
 *   can be admitted as many throwaway personas, and each admission would otherwise push the least
 *   recently admitted entry out, the revocation with it. Nothing bounds how long a revoked key can
 *   present itself: a device key does not expire, a persona statement carries no time, and an open
 *   host asks for no pass. So such an entry is never evicted: it is kept for the cache's lifetime,
 *   or until the persona retires and its tombstone takes its place;
 * - a retired persona's **tombstone**: the retirement and the statements it stands on, which
 *   replaces the rest of that persona's graph. Nothing grows on a tombstone, and it is never evicted.
 *
 * The last two, and a pass with no expiry, grow without limit by design: a host that deletes many
 * boards keeps one tombstone each.
 *
 * **The cap.** Despite its name, `revocationCap` counts every entry the bound can never evict (the
 * rulings on #4109 and #4159): one holding a standing revocation or reveal, a retired persona's
 * tombstone, and one pinned by a pass with no expiry, whatever else it holds. Only a pin that lapses
 * on its own, a pass with an expiry, is left out. These are what a stranger can add to for good:
 * under an open policy one member can mint persona after persona and revoke a device in each, retire
 * each, or join each on terms that never expire, and pin every one. Retiring a revoked persona keeps
 * it counted, since the tombstone is pinned as surely as the revocation was. Each time their number
 * reaches the cap from below, the cache logs a warning, once. Reaching the cap evicts nothing and
 * refuses nothing. Evicting a revocation is what the never-evict rule exists to stop, and refusing
 * new ones would let a stranger's revocations crowd out a real one heard later. The cap is the
 * host's alarm that its cache is growing past what honest use explains; a cache that opens already
 * at or past it warns once as it opens.
 *
 * **What has no limit: the statements in one persona's entry.** [PersonaGraph.MAX_HELD] bounds only
 * the statements still waiting for their context. Every statement already judged is kept, however many
 * there are. A refused presenter can add little, as above, but an admitted one is merged in full, so a
 * device that was admitted and later revoked can grow its persona's entry until the host hears of the
 * revocation, and a pinned entry stays that size until its persona retires. Each merge that adds a
 * statement judges the whole graph again, and on a cache from [open] each change writes the whole
 * cache again. The cost is memory and time, never authority: a statement counts by the persona's
 * rules, however many come with it. This is accepted for phase 1, and phase 4 caps the judged
 * statements per persona (#4038).
 *
 * **Asking about a device.** [graph]`(persona)?.`[isValid][PersonaGraph.isValid]`(key)` says whether
 * a key speaks for a persona now; it is empty once the persona retires. Do not ask
 * [PersonaGraph.hasAuthorityAsDevice]: that is a writer's question, and a revoked device keeps authority in
 * its own context, which is how a revoked owner revokes the thief back.
 *
 * Two ways to hold one, as with [RevocationList]. [inMemory] forgets everything with the process,
 * and writes nothing anywhere. [open] keeps the whole cache in a [DurableStore], so a restarted host
 * still knows the revocations, passes and tombstones it heard, and when each pass runs out.
 *
 * Safe under a multi-threaded dispatcher: one lock guards the cache's state and nothing suspends
 * while it is held, and one [Mutex] serialises every change with its write, so concurrent merges
 * lose nothing and the store never ends on an older snapshot than one already written. That also
 * means merges run one at a time, signature checks included. On a cache from [open] a change is
 * written first and only then seen by readers, so this process never answers from a state its store
 * does not hold, and a change whose write failed is made again, in full, by a retry.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaCache
 */
public class PersonaCache private constructor(
    private val bound: Int,
    private val revocationCap: Int,
    /** The scheme every statement here is checked in, and what [DelegationTrust]'s constructor without one reads. */
    internal val scheme: KeyScheme,
    private val keeping: Keeping,
    initialEntries: List<PersonaGraph>,
    initialPasses: Map<PersonaId, Long>,
    initialHeard: Map<PersonaId, HeardState>,
) {
    private val lock = reentrantLock()

    /** What readers see. Replaced whole, never changed in place. Guarded by [lock]. */
    private var state: State

    /** Held across a change and its write, so changes reach the store in the order they were made. */
    private val changes = Mutex()

    /** How many times [warnAtCap] has warned. Guarded by [lock]. */
    private var capAlerts = 0

    init {
        requireLimits(bound, revocationCap)
        val entries = LinkedHashMap(initialEntries.associateBy { it.persona })
        val passes = initialPasses.toMap()
        val pinned = pinnedForGood(entries, passes)
        state = State(entries, passes, evicted = 0, initialHeard)
        if (pinned >= revocationCap) warnAtCap(pinned)
    }

    internal val evictions: Int get() = lock.withLock { state.evicted }

    /**
     * How many times the cache warned that the entries the bound can never evict reached
     * [revocationCap]: what a test in another module reads to see the warning fired.
     */
    @IdentityInternalApi
    public val revocationCapAlerts: Int get() = lock.withLock { capAlerts }

    /** The cached personas, least recently admitted first. */
    internal fun personas(): List<PersonaId> = lock.withLock { state.entries.keys.toList() }

    /**
     * Merges [statements] about [persona] into the cache, and returns what changed, or `null` when
     * nothing about [persona] is cached and may not be.
     *
     * Statements about any other persona are [refused][PersonaMerge.refused] and cache nothing, so a
     * bundle carrying a stranger's inception beside the presenter's cannot win the stranger space.
     *
     * [presenterAdmitted] is whether the host admitted the device presenting [statements], and
     * nothing else: pass `false` for a joiner being refused, even one whose persona holds a pass.
     * [now] is the host's time in **epoch milliseconds**, on the clock it judges passes by: a pass
     * pins its persona until it has run out at [now] by [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS]. The
     * cache keeps no clock of its own, so [now] is the only time it knows, and a merge prunes every
     * pass that has run out at it. **A wrong [now] prunes pass records for good:** on a cache two
     * callers share, or one kept in a store, one caller passing a time in the future, or in seconds
     * rather than milliseconds read as a date far ahead, drops every pass record that time has
     * outrun, and a later merge with the right time does not bring one back.
     * - `true`: every statement is merged, the persona is cached if it was not (its inception must be
     *   among [statements]), and it becomes the most recently admitted.
     * - `false`: only the revocations and retirements among [statements] that stand are merged, with
     *   the statements they name; the rest is refused. Nothing is cached that was not, unless the
     *   host issued [persona] a pass ([recordPassIssuedTo]): then its entry is started from the
     *   inception among [statements], with that news alone. A pass that has run out at [now] counts
     *   for neither. A refused presenter's merge writes only
     *   when it changed something.
     *
     * When a retirement counts, the persona's entry becomes its tombstone, which this returns as
     * [PersonaMerge.graph]; a merge into a tombstone stores nothing.
     *
     * On a cache from [open], returns only once the whole cache, this change included, is written to
     * its store, and the change is seen by [graph] only once its write returns. If the write throws,
     * so does this, the cache answers as before, and what the store holds is unknown; calling again
     * makes the same change and writes it again. The write runs to its end even when the caller is
     * cancelled.
     *
     * @throws IllegalStateException when the cache's [KeyScheme] cannot run on this platform at all,
     *   which is not a verdict on any signature.
     */
    public suspend fun merge(persona: PersonaId, statements: Collection<PersonaStatement>, presenterAdmitted: Boolean, now: Long): PersonaMerge? = changes.withLock {
        val (own, foreign) = statements.partition { (it as? PersonaScopedStatement)?.persona == persona }
        val before = lock.withLock { state }
        val current = before.entries[persona]
        // The passes that may still be presented: a lapsed one pins nothing and is not written again.
        val passes = before.passes.filterValues { !passHasRunOut(it, now) }
        // Two questions, kept apart: who may create or pin an entry, and whose statements merge in full.
        val mayHold = presenterAdmitted || persona in passes
        val merge = when {
            current != null && current.isRetired -> PersonaMerge(current, emptyList(), own, emptyList(), 0)
            current != null && presenterAdmitted -> current.merge(own, scheme)
            current != null -> mergeNews(current, own, persona)
            !mayHold -> return@withLock null
            else -> start(own, persona, full = presenterAdmitted) ?: return@withLock null
        }
        val stored = if (merge.graph.isRetired && merge.graph !== current) merge.graph.tombstone(scheme) else merge.graph
        val changed = current == null || !current.sameContentAs(stored)
        // An entry is replaced only when its content changed, so a reader holding it can tell a change
        // by identity alone: a merge that adds nothing moves only the persona's place in the order.
        val kept = if (changed) stored else checkNotNull(current) { "an unchanged entry was cached" }
        val entries = LinkedHashMap(before.entries)
        if (presenterAdmitted) entries.remove(persona)
        entries[persona] = kept
        val evictedNow = evictOverBound(entries, passes)
        if (changed || evictedNow > 0 || presenterAdmitted) commitAlerting(before, State(entries, passes, before.evicted + evictedNow, before.heard))
        PersonaMerge(kept, merge.added, merge.refused + foreign, merge.newForks, merge.discardedCoSignatures)
    }

    /**
     * The graph cached for [persona], or `null` when none is. The same object until a [merge] changes
     * what is known of [persona]: a merge that adds nothing leaves it in place.
     */
    public fun graph(persona: PersonaId): PersonaGraph? = lock.withLock { state.entries[persona] }

    /**
     * Whether this cache checks signatures as [other] does: in the same kind of [KeyScheme], compared
     * by class, and accepting exactly the same [passkey origins][KeyScheme.passkeyOrigins]. A room asks
     * it of its own device's scheme when it is built. A cache in another scheme refuses every statement
     * the room's joiners sign, so it would cache nothing, and say nothing; one whose origins differ
     * would refuse, or keep, a passkey's statement the room judges the other way.
     */
    @IdentityInternalApi
    public fun checksSignaturesLike(other: KeyScheme): Boolean = scheme.signsLike(other) && scheme.passkeyOrigins == other.passkeyOrigins

    /**
     * Records that the host issued [persona] a pass good until [notAfter] (its [Grant.notAfter], or
     * [Grant.NO_EXPIRY]), so until that pass has run out its entry is not evicted, and a refused
     * joiner's news about it is kept even before any device of it was admitted here. A refused
     * joiner's other statements still merge nowhere. The host keeps no passes ([RevocationList]
     * keeps only cutoffs), so the latest `notAfter` per persona is what the pin reads: record every
     * pass, renewals included, and an older pass recorded after a newer one changes nothing. Once
     * the latest has run out by [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] at a [merge]'s `now`, the
     * pin lapses (#4159), and the persona is evicted like any other unless something else keeps it.
     *
     * On a cache from [open], returns once the pass is written, and a write that throws leaves it
     * unrecorded, so calling again records and writes it, as [merge] does.
     */
    public suspend fun recordPassIssuedTo(persona: PersonaId, notAfter: Long): Unit = pin(persona, notAfter)

    /**
     * Records that this verifier found a [Delegation] from [person] valid, good until [notAfter] (its
     * [Delegation.notAfter], or [Grant.NO_EXPIRY]), so news about [person] is kept while that
     * delegation may come back: [DelegationTrust] reads this cache for the person's revocations and
     * retirement.
     *
     * The pin is a pass's ([recordPassIssuedTo]), and the two share one record per persona, the later
     * `notAfter` of either. While it holds, a [merge] with `presenterAdmitted = false` starts [person]'s
     * entry from the inception among its statements and keeps only the revocations and retirements
     * that stand, with the statements they name: the person's full graph never takes space here, since
     * the path to the signing key comes with every presentation. It lapses once [notAfter] has run out
     * by [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] at a [merge]'s `now`. A delegation with no expiry
     * pins [person] for good, and counts against `revocationCap` as a pass with no expiry does.
     *
     * [now] is the verifier's time in epoch milliseconds, on the clock it judges delegations by, read
     * as [merge] reads its own: every pin record, a pass's included, that has run out by the allowance
     * at [now] is dropped here, and a [notAfter] already run out at [now] is not recorded. The same
     * warning holds: a wrong [now] prunes pin records for good.
     *
     * **Pin only the delegations you act on.** Anyone can mint a person and an agent that end in
     * [DelegationVerdict.Valid], so a verifier with open intake that pinned every valid delegation
     * would keep a record per stranger for as long as each delegation lives: up to
     * [Delegation.MAX_UNHEARD_LIFETIME_MILLIS] for a short one, and for good for one with no expiry.
     * Pin when the app lets the agent do something on the person's behalf, not on every check.
     *
     * On a cache from [open], returns once the pin is written, and a write that throws leaves it
     * unrecorded, so calling again records and writes it.
     */
    public suspend fun recordDelegationFrom(person: PersonaId, notAfter: Long, now: Long) {
        changes.withLock {
            val before = lock.withLock { state }
            // Pruned as a merge prunes: under open intake every valid delegation pins its person, and a
            // verifier that rarely merges would otherwise collect a record per person for good.
            val live = before.passes.filterValues { !passHasRunOut(it, now) }
            val held = live[person]
            val recorded = when {
                passHasRunOut(notAfter, now) -> live
                held == null || notAfter > held -> live + (person to notAfter)
                else -> live
            }
            if (recorded != before.passes) commitAlerting(before, State(before.entries, recorded, before.evicted, before.heard))
        }
    }

    /**
     * Takes a person's published revocation list ([PublishedRevocations], the bytes
     * [PersonaStore.publishRevocations] signed) as this verifier's, so [DelegationTrust] reads it:
     * a delegation the person gave an agent before that agent's cutoff is
     * [Revoked][DelegationVerdict.Revoked], and once the person is **heard**, a delegation from it that
     * outlives [Delegation.MAX_UNHEARD_LIFETIME_MILLIS] is no longer
     * [Unrevocable][DelegationVerdict.Unrevocable].
     *
     * **Who makes the person heard.** [carrier] is who showed this verifier the list: a key it
     * *proved* in this exchange, presenting as a persona, such as a joiner a room admitted or a device
     * [DeviceProofGate.judgePersona] answered [PersonaVerdict.Proven] for. Pass `null` for a carrier
     * that proved nothing. Only a carrier presenting as the list's own person, with a key valid for
     * it, makes the person heard ([HearOutcome.Heard]). A list anyone else shows, the agent
     * included, is still merged, since more cutoffs are always safe, but does not make the person
     * heard ([HearOutcome.Merged]): otherwise an agent could carry an old, empty list to every
     * verifier, and its revoked long-lived delegation would look revocable there. An empty list
     * counts: it says "my revocations reach you".
     *
     * **What is merged.** The list counts only while its signer is valid for the person now, judged
     * as [DelegationTrust] judges the person: this cache's graph of it, with [personStatements]
     * (the person's statements that came with the list, its path to the signing key) merged on top,
     * and nothing presented kept. Then each cutoff is merged, keeping the later of the one held and
     * the one heard, so lists merge in any order and an old list cannot undo a newer one. A cutoff
     * once merged stays, even if its signer is revoked later.
     *
     * **What is refused.** A list longer than [PublishedRevocations.MAX_BYTES], or [personStatements]
     * past [DeviceProofGate.MAX_PRESENTED_BYTES] or with a copy carrying other than one signature, is
     * read no further ([HearOutcome.TooLarge]). A list for a person this cache holds no entry for is
     * dropped ([HearOutcome.NotCached]): the heard state lives beside the entry, and goes when it is
     * evicted, which fails closed. So a verifier admits the person's device, or pins the person, before
     * it hears the person: a server merges the statements of a person's device it proved and lets in
     * with `presenterAdmitted = true`. A list whose signer is not valid, or whose signature is not its
     * signer's, merges nothing. A list its signer signed that this build cannot read whole, because a
     * later build wrote an arm this one does not know, merges nothing and makes the person **not**
     * heard from then on ([HearOutcome.Unreadable]), whoever carried it, until a list this build reads
     * comes from the person.
     *
     * On a cache from [open], returns once what changed is written, as [merge] does; a list that
     * changes nothing writes nothing.
     *
     * @throws IllegalStateException when the cache's [KeyScheme] cannot run on this platform at all.
     * @sample us.tractat.kuilt.identity.sampleHearRevocations
     */
    public suspend fun hear(revocations: ByteArray, carrier: GrantPresenter.PersonaKey?, personStatements: Collection<PersonaStatement>): HearOutcome =
        changes.withLock {
            if (revocations.size > PublishedRevocations.MAX_BYTES || isTooLarge(personStatements, DeviceProofGate.MAX_PRESENTED_BYTES)) {
                return@withLock HearOutcome.TooLarge
            }
            val read = PublishedRevocations.read(revocations) ?: return@withLock HearOutcome.Malformed
            val person = read.issuer.persona
            val before = lock.withLock { state }
            val current = before.entries[person] ?: return@withLock HearOutcome.NotCached
            val own = personStatements.ofPersona(person)
            val judged = if (own.isEmpty()) current else current.merge(own, scheme).graph
            if (!judged.isValid(read.issuer.signer)) return@withLock HearOutcome.SignerNotValid
            if (!read.isSignedByIssuer(scheme)) return@withLock HearOutcome.BadSignature
            val held = before.heard[person] ?: HeardState(isHeard = false, cutoffs = emptyMap())
            val cutoffs = read.cutoffs
            val (next, outcome) = if (cutoffs == null) {
                held.copy(isHeard = false) to HearOutcome.Unreadable
            } else {
                val union = held.cutoffs.laterOf(cutoffs)
                if (union.size > PublishedRevocations.MAX_AGENTS) {
                    // Never a held cutoff dropped to make room: that would bring a revoked agent back.
                    held.copy(isHeard = false) to HearOutcome.CutoffsFull
                } else {
                    val proven = carrier != null && carrier.persona == person && judged.isValid(carrier.key)
                    held.copy(isHeard = held.isHeard || proven, cutoffs = union) to if (proven) HearOutcome.Heard else HearOutcome.Merged
                }
            }
            if (next != held) {
                // A record that says nothing (not heard, no cutoffs) is no record.
                val heard = if (!next.isHeard && next.cutoffs.isEmpty()) before.heard - person else before.heard + (person to next)
                commit(State(before.entries, before.passes, before.evicted, heard))
            }
            outcome
        }

    /**
     * What this cache heard of [person]'s published revocations, or `null` when nothing (see
     * [HeardState]); `null` too when [person] is not cached.
     */
    internal fun heardOf(person: PersonaId): HeardState? = lock.withLock { state.heard[person] }

    /**
     * [person]'s entry and what was heard of it, read together: [DelegationTrust] derives verdicts 2,
     * 3, 6 and 7 from one state, so a [hear] or [merge] landing mid-check cannot pair one state's
     * cutoffs with another's heard flag.
     */
    internal fun personOf(person: PersonaId): CachedPerson = lock.withLock { CachedPerson(state.entries[person], state.heard[person]) }

    /** Pins [persona] until [notAfter], unless it is already pinned at least as long. */
    private suspend fun pin(persona: PersonaId, notAfter: Long) {
        changes.withLock {
            val before = lock.withLock { state }
            // A pin with no expiry keeps its entry for good, so recording one can reach the cap.
            val held = before.passes[persona]
            if (held == null || notAfter > held) commitAlerting(before, State(before.entries, before.passes + (persona to notAfter), before.evicted, before.heard))
        }
    }

    /** Whether the cached graph for [persona] is retired: its tombstone is here. `false` when none is cached. */
    public fun isRetired(persona: PersonaId): Boolean = graph(persona)?.isRetired == true

    /**
     * A new entry for [persona], from the inception among [statements], with the rest merged in when
     * [full], or only the news [mergeNews] keeps when not.
     */
    private suspend fun start(statements: Collection<PersonaStatement>, persona: PersonaId, full: Boolean): PersonaMerge? {
        val inceptions = statements.filterIsInstance<Inception>().filter { it.persona == persona }
        val empty = inceptions.firstNotNullOfOrNull { PersonaGraph.of(it, scheme) } ?: return null
        val merge = if (full) empty.merge(statements, scheme) else mergeNews(empty, statements, persona)
        val inception = empty.statements.single()
        val added = (merge.added + inception).sortedBy { it.hash }
        // The inception is stored, so it is never reported refused, even when no news named it.
        val refused = merge.refused.filter { it.hash != inception.hash }
        return PersonaMerge(merge.graph, added, refused, merge.newForks, merge.discardedCoSignatures)
    }

    /**
     * [current] with the revocations and retirements among [statements] that stand, each with the
     * statements its context names from [statements]. What does not stand is refused, as is every
     * other statement: a refused joiner's news, never its junk.
     */
    private suspend fun mergeNews(current: PersonaGraph, statements: Collection<PersonaStatement>, persona: PersonaId): PersonaMerge {
        val own = statements.ofPersona(persona)
        val offered = closure(own.filter { it is Revocation || it is Retirement }, own)
        val tentative = current.merge(offered, scheme)
        val counted = tentative.graph.counted
        val standing = tentative.added.filter { (it is Revocation || it is Retirement) && it.hash in counted }
        val kept = closure(standing, offered).map { it.hash }.toSet()
        val merge = if (kept == offered.map { it.hash }.toSet()) tentative else current.merge(offered.filter { it.hash in kept }, scheme)
        val refused = statements.filter { it !is PersonaScopedStatement || it.hash !in kept }
        return PersonaMerge(merge.graph, merge.added, refused, merge.newForks, merge.discardedCoSignatures)
    }

    /**
     * Drops from [entries] the least recently admitted that hold no live pass in [passes], and are
     * neither retired nor holding a standing statement that makes a key invalid, until at most [bound]
     * remain. How many it dropped.
     */
    private fun evictOverBound(entries: LinkedHashMap<PersonaId, PersonaGraph>, passes: Map<PersonaId, Long>): Int {
        val evictable = entries.entries.filter { (persona, graph) -> persona !in passes && !graph.isRetired && !graph.invalidatesAKey() }.map { it.key }
        val excess = evictable.size - bound
        if (excess <= 0) return 0
        evictable.take(excess).forEach { entries.remove(it) }
        return excess
    }

    /**
     * [commit]s [next], and warns if the entries the bound can never evict reached [revocationCap]
     * from below [before]'s count: once per crossing, and only once the change is the cache's. The
     * warning is part of the commit, so a caller cancelled while the change is being written still
     * warns once the write lands.
     */
    private suspend fun commitAlerting(before: State, next: State) {
        val was = pinnedForGood(before.entries, before.passes)
        val held = pinnedForGood(next.entries, next.passes)
        val crossed = was < revocationCap && held >= revocationCap
        commit(next) { if (crossed) warnAtCap(held) }
    }

    private fun warnAtCap(held: Int) {
        lock.withLock { capAlerts++ }
        logger.warn {
            "persona-cache.revocation-cap reached held=$held cap=$revocationCap: entries kept for good, for a standing revocation " +
                "or reveal, a retirement's tombstone, or a pass with no expiry, " +
                "are never evicted, so this cache is growing past its bound of $bound; nothing is refused or evicted for it"
        }
    }

    /**
     * Makes [next] the cache, then runs [committed]: on a store, writes it first and only then lets
     * readers see it, so a write that throws leaves the cache as it was, runs nothing, and a retry
     * makes the whole change again.
     */
    private suspend fun commit(next: State, committed: () -> Unit = {}) {
        when (keeping) {
            Keeping.InMemory -> {
                lock.withLock { state = next }
                committed()
            }
            // Shielded, so cancelling a change cannot release `changes` while its write is still in
            // flight, which would let the next change's newer snapshot be overwritten by this one,
            // and so a write that returned is always seen: memory never lags what the store holds.
            // [committed] runs inside the shield too, so what follows a change that landed does not
            // rest on how `withContext` returns to a cancelled caller. Today it returns normally,
            // since `NonCancellable` keeps the caller's dispatcher, but a check between the two would
            // use the crossing up in silence.
            is Keeping.InStore -> withContext(NonCancellable) {
                keeping.store.write(keeping.key, snapshot(next))
                lock.withLock { state = next }
                committed()
            }
        }
    }

    /** [state] as [PersonaCacheLayout] writes it: each entry's inception first. */
    private fun snapshot(state: State): ByteArray = PersonaCacheLayout.encode(
        state.passes,
        state.entries.values.map { graph ->
            val (inception, rest) = graph.statements.partition { it is Inception }
            (inception + rest + graph.held).map { it.wire }
        },
        state.heard,
    )

    /** One whole state of the cache. Never changed once built; a change builds the next one. */
    private class State(
        /** Every cached graph, least recently admitted first. */
        val entries: LinkedHashMap<PersonaId, PersonaGraph>,
        /**
         * The personas the host issued a pass to, each with the latest [Grant.notAfter] recorded for
         * it. A lapsed one may linger until the next change, and is never read as live.
         */
        val passes: Map<PersonaId, Long>,
        /** How many entries the bound has evicted, for the tests that prove it fired. */
        val evicted: Int,
        heard: Map<PersonaId, HeardState>,
    ) {
        /**
         * What was heard of each cached person's published revocations ([hear]). Kept only beside an
         * entry: when an entry goes, so does what was heard of it, which fails closed.
         */
        val heard: Map<PersonaId, HeardState> = heard.filterKeys { it in entries }
    }

    /** Where a cache is kept beyond its own memory. */
    private sealed interface Keeping {
        data object InMemory : Keeping

        class InStore(val store: DurableStore, val key: StoreKey) : Keeping
    }

    public companion object {
        /** The key [open] keeps the cache under unless told otherwise. */
        public val DEFAULT_STORE_KEY: StoreKey = StoreKey("kuilt.identity.persona-cache")

        /**
         * The `revocationCap` a cache warns at unless told otherwise: how many personas it may keep
         * for good, for a revocation or reveal, a tombstone or a pass with no expiry, before it says
         * so. A host hears a revocation when someone loses a device, and a retirement when someone
         * deletes a persona, both rare, so a thousand is far past honest use and still small in
         * memory. A host whose terms never expire pins every persona it admits, and reaches it sooner.
         */
        public const val DEFAULT_REVOCATION_CAP: Int = 1_024

        /**
         * An empty cache held in memory, keeping at most [bound] personas beyond the ones it never
         * evicts, checking signatures in [scheme], and warning when the personas it keeps for good
         * reach [revocationCap]. It forgets everything when the process ends and
         * writes nothing anywhere.
         *
         * @throws IllegalArgumentException when [bound] or [revocationCap] is less than 1.
         */
        public fun inMemory(bound: Int, scheme: KeyScheme, revocationCap: Int = DEFAULT_REVOCATION_CAP): PersonaCache =
            PersonaCache(bound, revocationCap, scheme, Keeping.InMemory, emptyList(), emptyMap(), emptyMap())

        /** [inMemory], checking signatures in [KeyScheme.P256]: what a server outside kuilt builds. */
        public fun inMemory(bound: Int, revocationCap: Int = DEFAULT_REVOCATION_CAP): PersonaCache = inMemory(bound, KeyScheme.P256, revocationCap)

        /**
         * [inMemory], checking signatures as a room on [keys] does, in its [DeviceKeyStore.keyScheme]:
         * what a host whose store lists passkey origins ([DeviceKeyStore.acceptingPasskeyOrigins])
         * builds, so the cache accepts the same passkeys its rooms do.
         *
         * @throws IllegalArgumentException when [bound] or [revocationCap] is less than 1.
         */
        @OptIn(IdentityInternalApi::class)
        public fun inMemory(bound: Int, keys: DeviceKeyStore, revocationCap: Int = DEFAULT_REVOCATION_CAP): PersonaCache =
            inMemory(bound, keys.keyScheme, revocationCap)

        /** [open], checking signatures in [KeyScheme.P256]: what a server outside kuilt opens. */
        public suspend fun open(
            store: DurableStore,
            bound: Int,
            key: StoreKey = DEFAULT_STORE_KEY,
            revocationCap: Int = DEFAULT_REVOCATION_CAP,
        ): PersonaCache = open(store, bound, KeyScheme.P256, key, revocationCap)

        /**
         * [open], checking signatures as a room on [keys] does, in its [DeviceKeyStore.keyScheme]: what
         * a host whose store lists passkey origins ([DeviceKeyStore.acceptingPasskeyOrigins]) opens.
         * Every stored statement is checked again under that list, so a cache written under a longer
         * one fails to open rather than keep a passkey's statement it would now refuse.
         */
        @OptIn(IdentityInternalApi::class)
        public suspend fun open(
            store: DurableStore,
            bound: Int,
            keys: DeviceKeyStore,
            key: StoreKey = DEFAULT_STORE_KEY,
            revocationCap: Int = DEFAULT_REVOCATION_CAP,
        ): PersonaCache = open(store, bound, keys.keyScheme, key, revocationCap)

        /**
         * The cache kept in [store] under [key], with every persona it held when the host last wrote
         * it, each statement's signature checked again in [scheme]. Each change writes the whole cache
         * back before returning. Open one cache per store key per process. It warns at
         * [revocationCap] as [inMemory] does, and once as it opens when the store already holds that
         * many personas kept for good.
         *
         * Nothing under [key] opens an empty cache. That is also what a lost store looks like, and it
         * forgets every revocation and tombstone the host heard.
         *
         * @throws IllegalArgumentException when [bound] or [revocationCap] is less than 1.
         * @throws IllegalStateException naming [key] when the bytes there are not a persona cache, or
         *   name a statement that no longer checks out in [scheme]. Opening a damaged cache as empty
         *   would forget every revocation without a word, so it does not; the bytes are left as they are.
         * @throws Exception whatever [DurableStore.read] throws, unchanged.
         */
        public suspend fun open(
            store: DurableStore,
            bound: Int,
            scheme: KeyScheme,
            key: StoreKey = DEFAULT_STORE_KEY,
            revocationCap: Int = DEFAULT_REVOCATION_CAP,
        ): PersonaCache {
            requireLimits(bound, revocationCap)
            val bytes = store.read(key) ?: return PersonaCache(bound, revocationCap, scheme, Keeping.InStore(store, key), emptyList(), emptyMap(), emptyMap())
            fun damaged(why: String): Nothing = throw IllegalStateException(
                "the ${bytes.size} bytes under store key \"${key.name}\" are not a persona cache ($why); " +
                    "refusing to open it as empty, which would forget every revocation and tombstone it holds",
            )
            val decoded = PersonaCacheLayout.decode(bytes) ?: damaged("unreadable layout")
            val graphs = decoded.entries.map { entry ->
                val statements = entry.map { PersonaStatement.decode(it) ?: damaged("a statement does not decode") }
                val inception = statements.firstOrNull() as? Inception ?: damaged("an entry does not start with its inception")
                val graph = PersonaGraph.of(inception, scheme) ?: damaged("an inception no longer checks out")
                val merged = graph.merge(statements.drop(1), scheme)
                if (merged.refused.isNotEmpty()) damaged("a stored statement no longer checks out")
                merged.graph
            }
            val personas = graphs.map { it.persona }.toSet()
            if (personas.size != graphs.size) damaged("a persona is stored twice")
            if (!personas.containsAll(decoded.heard.keys)) damaged("what was heard of a persona is stored without its entry")
            return PersonaCache(bound, revocationCap, scheme, Keeping.InStore(store, key), graphs, decoded.passes, decoded.heard)
        }
    }
}

/**
 * What a verifier heard of one person's published revocations ([PersonaCache.hear]): whether the
 * person is heard, and the latest cutoff it heard for each agent, at most
 * [PublishedRevocations.MAX_AGENTS] of them.
 */
internal data class HeardState(val isHeard: Boolean, val cutoffs: Map<PersonaId, Long>)

/** One person as a [PersonaCache] holds it at one moment: its [graph], and what was [heard] of it. */
internal class CachedPerson(val graph: PersonaGraph?, val heard: HeardState?)

private fun requireLimits(bound: Int, revocationCap: Int) {
    require(bound >= 1) { "a persona cache's bound must be at least 1, was $bound" }
    require(revocationCap >= 1) { "a persona cache's revocation cap must be at least 1, was $revocationCap" }
}

/**
 * Whether this graph holds a standing statement that makes a key invalid: a revocation that counts
 * (rule 3), or a reveal that counts and kills an endorsement of its key (#4066), which [killed]
 * holds beside the revocations' kills. Either way the device it made invalid, presenting statements
 * from before it, would be valid again in a graph that had forgotten it. A revocation of the first
 * key kills no endorsement, so [killed] alone would miss it.
 */
private fun PersonaGraph.invalidatesAKey(): Boolean {
    val counted = counted
    return killed().isNotEmpty() || statements.any { it is Revocation && it.hash in counted }
}

/**
 * How many of [entries] the bound can never evict: retired, holding a standing revocation or reveal,
 * or pinned by a pass in [passes] with no expiry. What the revocation cap counts (#4109, #4159).
 */
private fun pinnedForGood(entries: Map<PersonaId, PersonaGraph>, passes: Map<PersonaId, Long>): Int =
    entries.count { (persona, graph) -> graph.isRetired || graph.invalidatesAKey() || passes[persona] == Grant.NO_EXPIRY }

/** [this] with each of [heard]'s cutoffs, keeping the later of two for one agent. */
private fun Map<PersonaId, Long>.laterOf(heard: Map<PersonaId, Long>): Map<PersonaId, Long> {
    val out = LinkedHashMap(this)
    heard.forEach { (agent, cutoff) -> if ((out[agent] ?: Long.MIN_VALUE) < cutoff) out[agent] = cutoff }
    return out
}

/** The statements among [this] about [persona]. */
private fun Collection<PersonaStatement>.ofPersona(persona: PersonaId): List<PersonaScopedStatement> =
    mapNotNull { (it as? PersonaScopedStatement)?.takeIf { s -> s.persona == persona } }

/**
 * [seeds] and every statement in [available] they name, by context or `prev`, directly or through
 * what they name, each copy of a named hash included.
 */
internal fun closure(seeds: Collection<PersonaStatement>, available: Collection<PersonaStatement>): List<PersonaStatement> {
    val byHash = available.groupBy { it.hash }
    val wanted = LinkedHashSet<StatementHash>()
    val queue = ArrayDeque(seeds.mapNotNull { it as? PersonaScopedStatement })
    val out = ArrayList<PersonaStatement>()
    out += seeds
    seeds.forEach { wanted += it.hash }
    while (queue.isNotEmpty()) {
        val s = queue.removeFirst()
        val causal = s.causal
        val named = causal.context.map { it.hash } + listOfNotNull((causal as? CausalFields.Device)?.prev)
        for (hash in named) {
            if (!wanted.add(hash)) continue
            val copies = byHash[hash].orEmpty()
            out += copies
            copies.firstNotNullOfOrNull { it as? PersonaScopedStatement }?.let(queue::addLast)
        }
    }
    return out
}

/** Whether [this] and [other] store the same bytes: the same statements and held statements. */
private fun PersonaGraph.sameContentAs(other: PersonaGraph): Boolean {
    fun wires(g: PersonaGraph) = (g.statements + g.held).map { it.wire.toHexString() }
    return wires(this) == wires(other)
}

/**
 * The tombstone of this graph, a retired persona's: its inception, the retirement that counts with the
 * smallest hash, and every statement that retirement names, directly or through what it names. It is
 * what a host's [PersonaCache] keeps of a retired persona and what a [PersonaStore] keeps once a
 * retired persona is forgotten. A retirement stands in its own context, so the tombstone is retired
 * too; should it somehow not be, the whole graph is kept rather than forgetting the retirement. This
 * graph itself when it is not retired.
 */
internal suspend fun PersonaGraph.tombstone(scheme: KeyScheme): PersonaGraph {
    val counted = counted
    val retirement = statements.filter { it is Retirement && it.hash in counted }.minByOrNull { it.hash } ?: return this
    val inception = statements.filterIsInstance<Inception>().single()
    val path = closure(listOf(retirement), statements)
    val tomb = PersonaGraph.of(inception, scheme)?.merge(path, scheme)?.graph ?: return this
    return if (tomb.isRetired) tomb else this
}
