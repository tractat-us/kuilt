@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Graphs.device
import us.tractat.kuilt.identity.Graphs.endorse
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.retire
import us.tractat.kuilt.identity.Graphs.revoke
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [PersonaCache]: which personas a host keeps, what it merges from whom, and the two kinds of entry
 * it never evicts. Every arm asserting that something was kept past the bound first shows that the
 * bound evicted something in the same run, so a cache that never evicts cannot pass it.
 */
@OptIn(ExperimentalCoroutinesApi::class) // runCurrent
class PersonaCacheTest {
    private val o = key(1)
    private val a = key(2)
    private val b = key(3)
    private val c = key(4)

    /** A persona with two devices beside its first: O endorses A, then B. */
    private class History(val inception: Inception, val oa: Endorsement, val ob: Endorsement) {
        val persona: PersonaId get() = inception.persona
        val all: List<PersonaStatement> get() = listOf(inception, oa, ob)
    }

    private suspend fun history(first: Int = 1): History {
        val owner = key(first)
        val inception = incept(first)
        val p = inception.persona
        val oa = endorse(p, owner, device(owner, inception), a.id)
        val ob = endorse(p, owner, device(owner, oa), b.id)
        return History(inception, oa, ob)
    }

    /** O's revocation of B, signed after [h]'s last statement. */
    private suspend fun revokeB(h: History, first: Int = 1): Revocation = revoke(h.persona, key(first), device(key(first), h.ob), b.id)

    /**
     * Admits [count] fresh personas, each with nothing but its inception: the flood that makes the
     * bound evict. Returns whether the flood's first persona is gone, the rig's witness: the
     * eviction counter alone would still count under an eviction that removes nothing.
     */
    private suspend fun PersonaCache.flood(count: Int, from: Int = 500): Boolean {
        val first = incept(from).persona
        repeat(count) { assertNotNull(incept(from + it).let { merge(it.persona, listOf(it), presenterAdmitted = true, now = 0) }, "flood persona $it was not cached") }
        return graph(first) == null
    }

    @Test
    fun throwawayInceptionsBuyNoSpace() = runTest {
        val cache = PersonaCache.inMemory(bound = 4, scheme)
        val kept = (0 until 4).map { incept(200 + it) }
        kept.forEach { assertNotNull(cache.merge(it.persona, listOf(it), presenterAdmitted = true, now = 0)) }
        val throwaways = (0 until 200).map { incept(1_000 + it) }
        val answers = throwaways.map { cache.merge(it.persona, listOf(it), presenterAdmitted = false, now = 0) }
        val control = PersonaCache.inMemory(bound = 4, scheme)
        val admitted = control.merge(throwaways[0].persona, listOf(throwaways[0]), presenterAdmitted = true, now = 0)
        assertAll(
            { assertTrue(answers.all { it == null }, "a persona nobody admitted is merged nowhere") },
            { assertTrue(throwaways.none { cache.graph(it.persona) != null }) },
            { assertEquals(kept.map { it.persona }.toSet(), cache.personas().toSet(), "every admitted persona is still here") },
            { assertEquals(0, cache.evictions, "the throwaways evicted nobody") },
            { assertNotNull(admitted, "the control: the same inception, admitted, is cached") },
            { assertNotNull(control.graph(throwaways[0].persona)) },
        )
    }

    @Test
    fun boundIsHeldAndTheLeastRecentlyAdmittedGoesFirst() = runTest {
        val cache = PersonaCache.inMemory(bound = 3, scheme)
        val personas = (0 until 10).map { incept(300 + it) }
        val presentRightAfterMerge = personas.map {
            cache.merge(it.persona, listOf(it), presenterAdmitted = true, now = 0)
            cache.graph(it.persona) != null
        }
        val afterTen = cache.personas()
        val evictedByTen = cache.evictions
        // Admitting the oldest of the three again makes it the newest, so the next newcomer evicts the one after it.
        cache.merge(personas[7].persona, listOf(personas[7]), presenterAdmitted = true, now = 0)
        val newcomer = incept(399)
        cache.merge(newcomer.persona, listOf(newcomer), presenterAdmitted = true, now = 0)
        assertAll(
            { assertTrue(presentRightAfterMerge.all { it }, "the rig: each persona was cached when it was admitted") },
            { assertEquals(personas.takeLast(3).map { it.persona }, afterTen, "the bound holds, newest kept") },
            { assertEquals(7, evictedByTen, "seven evicted to hold three") },
            { assertNull(cache.graph(personas[0].persona)) },
            { assertEquals(listOf(personas[9], personas[7]).map { it.persona } + newcomer.persona, cache.personas()) },
            { assertEquals(8, cache.evictions) },
        )
    }

    /**
     * A room judges a joiner against the entry it read, and judges again only when the entry it reads
     * when it seats is another object. So a merge that adds nothing keeps the entry in place, while
     * still making the persona the most recently admitted; a merge that adds something replaces it.
     */
    @Test
    fun mergeThatAddsNothingKeepsTheEntry() = runTest {
        val h = history()
        val other = incept(7)
        val cache = PersonaCache.inMemory(bound = 4, scheme)
        cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
        cache.merge(other.persona, listOf(other), presenterAdmitted = true, now = 0)
        val first = assertNotNull(cache.graph(h.persona))
        val orderBefore = cache.personas()

        cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
        val again = cache.graph(h.persona)
        val orderAfter = cache.personas()
        cache.merge(h.persona, h.all, presenterAdmitted = false, now = 0)
        val news = cache.graph(h.persona)
        cache.merge(h.persona, listOf(revokeB(h)), presenterAdmitted = false, now = 0)
        val revoked = assertNotNull(cache.graph(h.persona))
        assertAll(
            { assertEquals(listOf(h.persona, other.persona), orderBefore, "rig: the other persona was admitted last") },
            { assertTrue(first === again, "an admitted merge that adds nothing keeps the entry") },
            { assertEquals(listOf(other.persona, h.persona), orderAfter, "and moves the persona to most recently admitted") },
            { assertTrue(first === news, "a refused merge that adds nothing keeps it too") },
            { assertTrue(first !== revoked, "a merge that adds a revocation replaces it") },
            { assertFalse(revoked.isValid(b.id)) },
        )
    }

    @Test
    fun revocationForACachedPersonaIsMergedFromAnyone() = runTest {
        val h = history()
        val p = h.persona
        val cache = PersonaCache.inMemory(bound = 4, scheme)
        assertNotNull(cache.merge(p, h.all, presenterAdmitted = true, now = 0))
        val before = assertNotNull(cache.graph(p))
        val rev = revokeB(h)
        // B, still valid when it signed, endorses C: not news, so a refused joiner cannot add it.
        val junk = endorse(p, b, device(b, null, listOf(h.ob)), c.id)
        // A stranger signs a "revocation" of A in the persona: well formed, but it never stands.
        val x = key(9)
        val forged = revoke(p, x, device(x, null, listOf(h.inception)), a.id)
        val merge = cache.merge(p, listOf(rev, junk, forged), presenterAdmitted = false, now = 0)
        val after = assertNotNull(cache.graph(p))
        val hashes = after.statements.map { it.hash }.toSet()

        val control = PersonaCache.inMemory(bound = 4, scheme)
        control.merge(p, h.all, presenterAdmitted = true, now = 0)
        control.merge(p, listOf(rev, junk, forged), presenterAdmitted = true, now = 0)
        val controlHashes = assertNotNull(control.graph(p)).statements.map { it.hash }.toSet()

        val uncached = PersonaCache.inMemory(bound = 4, scheme)
        val unknown = uncached.merge(p, h.all + rev, presenterAdmitted = false, now = 0)
        assertAll(
            { assertTrue(before.isValid(b.id), "the precondition: B was valid before the revocation") },
            { assertNotNull(merge) },
            { assertTrue(rev.hash in hashes, "the owner's revocation was merged from a refused joiner") },
            { assertFalse(after.isValid(b.id)) },
            { assertFalse(junk.hash in hashes, "an endorsement is not news") },
            { assertFalse(forged.hash in hashes, "a revocation that never stands buys no space") },
            { assertTrue(after.isValid(a.id)) },
            { assertTrue(junk.hash in controlHashes && forged.hash in controlHashes, "the control: admitted, both are stored") },
            { assertNull(unknown, "news about a persona the host never cached is not merged") },
            { assertNull(uncached.graph(p)) },
            // Why the cache's readers ask isValid: B, revoked, keeps authority in its own context,
            // which is how an owner a thief revoked revokes the thief back. It is not leave to act now.
            { assertTrue(after.hasAuthorityAsDevice(b.id), "hasAuthority is a writer's question, not a host's") },
        )
    }

    @Test
    fun tombstoneIsNeverEvictedAndReplacesTheEntry() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        // A endorses B: on no path the retirement needs.
        val ab = endorse(p, a, device(a, null, listOf(oa)), b.id)
        val retired = retire(p, o, device(o, oa))
        val cache = PersonaCache.inMemory(bound = 2, scheme)
        cache.merge(p, listOf(inception, oa, ab), presenterAdmitted = true, now = 0)
        val before = assertNotNull(cache.graph(p))
        cache.merge(p, listOf(retired), presenterAdmitted = false, now = 0)
        val tomb = assertNotNull(cache.graph(p))
        val floodEvicted = cache.flood(6)
        val afterFlood = cache.graph(p)
        val live = incept(505).persona
        cache.merge(p, listOf(ab, endorse(p, a, device(a, null, listOf(oa)), c.id)), presenterAdmitted = true, now = 0)
        assertAll(
            { assertEquals(setOf(inception.hash, oa.hash, ab.hash), before.statements.map { it.hash }.toSet()) },
            { assertTrue(tomb.isRetired) },
            { assertEquals(setOf(inception.hash, oa.hash, retired.hash), tomb.statements.map { it.hash }.toSet(), "the tombstone replaces the rest") },
            { assertTrue(floodEvicted && cache.evictions >= 4, "the rig: the flood evicted ${cache.evictions}") },
            { assertNotNull(afterFlood, "the tombstone outlived the flood") },
            { assertTrue(cache.isRetired(p)) },
            { assertEquals(tomb.statements.map { it.hash }, assertNotNull(cache.graph(p)).statements.map { it.hash }, "nothing grows on a tombstone") },
            { assertFalse(cache.isRetired(live), "the control: a live persona is not retired") },
            { assertNotNull(cache.graph(live), "and that persona is cached") },
        )
    }

    @Test
    fun personaWithAnIssuedPassIsNeverEvicted() = runTest {
        // No revocation before the flood: since #4109 a standing revocation pins an entry by itself,
        // so the flood isolates the pass. The revocation arrives after it, from a refused joiner.
        val issued = history(first = 1)
        val other = history(first = 5)
        val cache = PersonaCache.inMemory(bound = 2, scheme)
        cache.merge(issued.persona, issued.all, presenterAdmitted = true, now = 0)
        cache.merge(other.persona, other.all, presenterAdmitted = true, now = 0)
        cache.recordPassIssuedTo(issued.persona, Grant.NO_EXPIRY)
        val floodEvicted = cache.flood(6)
        val kept = cache.graph(issued.persona)
        cache.merge(issued.persona, listOf(revokeB(issued, first = 1)), presenterAdmitted = false, now = 0)
        val revoked = cache.graph(issued.persona)
        assertAll(
            { assertTrue(floodEvicted && cache.evictions >= 5, "the rig: the flood evicted ${cache.evictions}") },
            { assertNull(cache.graph(other.persona), "the control: the same history, no pass issued, is evicted") },
            { assertNotNull(kept, "a persona the host issued a pass to is kept past the bound") },
            { assertEquals(true, kept?.isValid(b.id), "the rig: B was valid before its revocation") },
            { assertEquals(false, revoked?.isValid(b.id), "a revocation merged after the pass is kept") },
            { assertEquals(true, revoked?.isValid(a.id)) },
        )
    }

    /**
     * #4109: under an open policy anyone can be admitted as as many throwaway personas as they like,
     * and each admission used to push the least recently admitted entry out, a revocation with it.
     * P holds no pass; its owner revoked B. A flood of admitted throwaways fills the cache past its
     * bound and evicts the control, a persona with the same history and no revocation. P stays, and
     * B's statements from before the revocation, merged back in as a returning device's would be,
     * do not make B valid again.
     */
    @Test
    fun aStandingRevocationOutlivesAFloodOfAdmittedThrowaways() = runTest {
        val revoked = history(first = 1)
        val control = history(first = 5)
        val cache = PersonaCache.inMemory(bound = 2, scheme)
        cache.merge(revoked.persona, revoked.all, presenterAdmitted = true, now = 0)
        cache.merge(revoked.persona, listOf(revokeB(revoked, first = 1)), presenterAdmitted = false, now = 0)
        cache.merge(control.persona, control.all, presenterAdmitted = true, now = 0)
        val heldBefore = assertNotNull(cache.graph(revoked.persona))
        val floodEvicted = cache.flood(6)
        val kept = cache.graph(revoked.persona)
        val afterStale = kept?.merge(revoked.all, scheme)?.graph
        assertAll(
            { assertFalse(heldBefore.isValid(b.id), "the rig: the cache held B's revocation before the flood") },
            { assertTrue(floodEvicted && cache.evictions >= 5, "the rig: the flood evicted ${cache.evictions}") },
            { assertEquals(3, cache.personas().size, "the rig: the cache is at its bound of 2, plus the one it keeps") },
            { assertNull(cache.graph(control.persona), "the control: the same history, unrevoked, is evicted") },
            { assertNotNull(kept, "a persona holding a standing revocation is kept past the bound") },
            { assertEquals(false, afterStale?.isValid(b.id), "and B's stale statements do not make it valid again") },
            { assertEquals(true, afterStale?.isValid(a.id), "while A still speaks for P") },
        )
    }

    /**
     * The entries kept for their revocations count against the cap. Reaching it warns once; going past
     * it does not warn again, and nor does two of them retiring and a fourth arriving, since a
     * tombstone is counted as surely as the revocation was (#4159). Nothing is evicted or refused for
     * it: every revocation is still held after a flood that evicts others.
     */
    @Test
    fun revocationCapWarnsOncePerCrossingAndKeepsEveryRevocation() = runTest {
        val cache = PersonaCache.inMemory(bound = 1, scheme, revocationCap = 2)
        /** A persona whose first key is [first], admitted, whose owner then revokes B: its history and the revocation. */
        suspend fun revokedIn(first: Int): Pair<History, Revocation> {
            val h = history(first)
            cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
            val rev = revokeB(h, first)
            cache.merge(h.persona, listOf(rev), presenterAdmitted = false, now = 0)
            return h to rev
        }
        val firsts = listOf(1, 5, 9)
        val revoked = mutableListOf<Pair<History, Revocation>>()
        val alerts = mutableListOf<Int>()
        for (first in firsts) {
            revoked += revokedIn(first)
            alerts += cache.revocationCapAlerts
        }
        val floodEvicted = cache.flood(4)
        val stillHeld = revoked.map { (h, _) -> cache.graph(h.persona)?.isValid(b.id) }
        for ((i, entry) in revoked.take(2).withIndex()) {
            val (h, rev) = entry
            val owner = key(firsts[i])
            cache.merge(h.persona, listOf(retire(h.persona, owner, device(owner, rev))), presenterAdmitted = false, now = 0)
        }
        val afterRetiring = cache.revocationCapAlerts
        revokedIn(13)
        assertAll(
            { assertEquals(listOf(0, 1, 1), alerts, "reaching the cap warns once, and going past it does not warn again") },
            { assertTrue(floodEvicted && cache.evictions >= 4, "the rig: the flood evicted ${cache.evictions}") },
            { assertEquals(listOf<Boolean?>(false, false, false), stillHeld, "every revocation is still held past the cap") },
            { assertTrue(revoked.take(2).all { (h, _) -> cache.isRetired(h.persona) }, "the rig: two of them retired") },
            { assertEquals(1, afterRetiring, "retiring them does not take them out of the count") },
            { assertEquals(1, cache.revocationCapAlerts, "so a fourth only goes further past the cap, and does not warn again") },
        )
    }

    @Test
    fun revocationHeldEntrySurvivesReopenAndACacheOpenedAtTheCapWarns() = runTest {
        val h = history()
        val store = InMemoryDurableStore()
        val cache = PersonaCache.open(store, bound = 1, scheme, revocationCap = 1)
        cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
        cache.merge(h.persona, listOf(revokeB(h)), presenterAdmitted = false, now = 0)
        val alertsWhenHeard = cache.revocationCapAlerts
        val atCap = PersonaCache.open(store, bound = 1, scheme, revocationCap = 1)
        val belowCap = PersonaCache.open(store, bound = 1, scheme, revocationCap = 2)
        val floodEvicted = belowCap.flood(3)
        assertAll(
            { assertEquals(1, alertsWhenHeard, "the rig: the one revocation reached a cap of one") },
            { assertEquals(1, atCap.revocationCapAlerts, "a cache that opens at its cap warns once") },
            { assertEquals(0, belowCap.revocationCapAlerts, "the control: below its cap it does not") },
            { assertTrue(floodEvicted && belowCap.evictions >= 2, "the rig: the flood evicted ${belowCap.evictions}") },
            { assertEquals(false, belowCap.graph(h.persona)?.isValid(b.id), "the reopened revocation outlived the flood") },
        )
    }

    /**
     * Only a revocation that counts pins an entry. A stranger's "revocation" of A, stored because a
     * presenter the host admitted showed it, never stands, so the persona holding it is evicted like
     * any other and is not counted against the cap. P, beside it, holds one that does count.
     */
    @Test
    fun aRevocationThatDoesNotCountPinsNothing() = runTest {
        val h = history(first = 1)
        val x = key(9)
        val forged = revoke(h.persona, x, device(x, null, listOf(h.inception)), a.id)
        val p = history(first = 5)
        val cache = PersonaCache.inMemory(bound = 2, scheme, revocationCap = 1)
        cache.merge(h.persona, h.all + forged, presenterAdmitted = true, now = 0)
        val held = assertNotNull(cache.graph(h.persona))
        val alertsBefore = cache.revocationCapAlerts
        cache.merge(p.persona, p.all, presenterAdmitted = true, now = 0)
        cache.merge(p.persona, listOf(revokeB(p, first = 5)), presenterAdmitted = false, now = 0)
        val floodEvicted = cache.flood(6)
        assertAll(
            { assertTrue(forged.hash in held.statements.map { it.hash }, "the rig: the forged revocation is stored") },
            { assertTrue(held.isValid(a.id), "the rig: and it does not count") },
            { assertTrue(floodEvicted && cache.evictions >= 5, "the rig: the flood evicted ${cache.evictions}") },
            { assertEquals(0, alertsBefore, "a revocation that does not count is not counted against the cap") },
            { assertNull(cache.graph(h.persona), "and its persona is evicted like any other") },
            { assertEquals(false, cache.graph(p.persona)?.isValid(b.id), "the control: one that counts is kept") },
            { assertEquals(1, cache.revocationCapAlerts, "and counted") },
        )
    }

    /**
     * The cap counts every entry holding a standing revocation, pass or no pass (#4159, the ruling on
     * #4109: "revocation-holding entries get a separate cap"). A room issues every persona it admits a
     * pass, so a cap that left pass holders out counted nothing in a room. Here the pass holder's
     * revocation alone reaches a cap of one; the control, a pass holder with no revocation, does not.
     */
    @Test
    fun aPassHoldersRevocationCountsAgainstTheCap() = runTest {
        val issued = history(first = 1)
        val other = history(first = 5)
        val cache = PersonaCache.inMemory(bound = 4, scheme, revocationCap = 1)
        cache.merge(other.persona, other.all, presenterAdmitted = true, now = 0)
        cache.recordPassIssuedTo(other.persona, notAfter = HOUR)
        val alertsWithPassAlone = cache.revocationCapAlerts
        cache.merge(issued.persona, issued.all, presenterAdmitted = true, now = 0)
        cache.recordPassIssuedTo(issued.persona, notAfter = HOUR)
        cache.merge(issued.persona, listOf(revokeB(issued, first = 1)), presenterAdmitted = false, now = 0)
        assertAll(
            { assertEquals(false, cache.graph(issued.persona)?.isValid(b.id), "the rig: the pass holder's revocation stands") },
            { assertEquals(0, alertsWithPassAlone, "the control: a pass that expires is not counted") },
            { assertEquals(1, cache.revocationCapAlerts, "a pass holder's revocation reaches a cap of one") },
        )
    }

    /**
     * #4159's review: under an open policy a member can be admitted as X and then show X's retirement,
     * which leaves a tombstone the bound never evicts. Two joins buy one permanent entry, so the
     * tombstone counts against the cap. The control, the same persona admitted and not retired, does
     * not.
     */
    @Test
    fun aTombstoneCountsAgainstTheCap() = runTest {
        val h = history(first = 1)
        val retirement = retire(h.persona, o, device(o, h.ob))
        val cache = PersonaCache.inMemory(bound = 4, scheme, revocationCap = 1)
        cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
        val alertsBefore = cache.revocationCapAlerts
        cache.merge(h.persona, listOf(retirement), presenterAdmitted = true, now = 0)
        assertAll(
            { assertTrue(cache.isRetired(h.persona), "the rig: the persona retired") },
            { assertEquals(0, alertsBefore, "the control: admitted and not retired, it is not counted") },
            { assertEquals(1, cache.revocationCapAlerts, "its tombstone reaches a cap of one") },
        )
    }

    /**
     * Revoking a device and then retiring used to move an entry out of the count, from "pinned by a
     * revocation" to an uncounted tombstone. It stays counted. P revokes B and retires; Q revokes B.
     * Both are counted, so a cap of two warns. The control: the same two caches with P only
     * admitted, where Q alone is one below the cap.
     */
    @Test
    fun aRevokedPersonaThatRetiresStaysCounted() = runTest {
        suspend fun run(pRevokesAndRetires: Boolean): PersonaCache {
            val cache = PersonaCache.inMemory(bound = 4, scheme, revocationCap = 2)
            val p = history(first = 1)
            cache.merge(p.persona, p.all, presenterAdmitted = true, now = 0)
            if (pRevokesAndRetires) {
                val rev = revokeB(p, first = 1)
                cache.merge(p.persona, listOf(rev), presenterAdmitted = false, now = 0)
                cache.merge(p.persona, listOf(retire(p.persona, o, device(o, rev))), presenterAdmitted = false, now = 0)
            }
            val q = history(first = 5)
            cache.merge(q.persona, q.all, presenterAdmitted = true, now = 0)
            cache.merge(q.persona, listOf(revokeB(q, first = 5)), presenterAdmitted = false, now = 0)
            return cache
        }
        val retired = run(pRevokesAndRetires = true)
        val control = run(pRevokesAndRetires = false)
        val p = history(first = 1).persona
        assertAll(
            { assertTrue(retired.isRetired(p), "the rig: P revoked and then retired") },
            { assertEquals(1, retired.revocationCapAlerts, "P's tombstone and Q's revocation reach a cap of two") },
            { assertEquals(0, control.revocationCapAlerts, "the control: with P only admitted, Q alone does not") },
        )
    }

    /**
     * A pass with no expiry pins its persona forever, so it counts against the cap; a pass that
     * expires lapses on its own and does not.
     */
    @Test
    fun aPassWithNoExpiryCountsAgainstTheCap() = runTest {
        val h = history(first = 1)
        val forever = PersonaCache.inMemory(bound = 4, scheme, revocationCap = 1)
        val expiring = PersonaCache.inMemory(bound = 4, scheme, revocationCap = 1)
        for (cache in listOf(forever, expiring)) cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
        forever.recordPassIssuedTo(h.persona, Grant.NO_EXPIRY)
        expiring.recordPassIssuedTo(h.persona, notAfter = HOUR)
        assertAll(
            { assertEquals(1, forever.revocationCapAlerts, "a pass with no expiry reaches a cap of one") },
            { assertEquals(0, expiring.revocationCapAlerts, "the control: a pass that expires does not") },
        )
    }

    /**
     * A caller cancelled while the change that reaches the cap is being written still warns: the
     * write runs to its end in a shield, and the warning goes with it.
     *
     * What this does not see: moving the warning to just after the shield stays green, because
     * `withContext(NonCancellable)` keeps the caller's dispatcher and so returns to a cancelled caller
     * normally. It reds when anything between the landed write and the warning checks for
     * cancellation, which is the way the warning would be lost.
     */
    @Test
    fun aCallerCancelledDuringTheWriteThatReachesTheCapStillWarns() = runTest {
        val h = history()
        val store = GatedStore()
        val cache = PersonaCache.open(store, bound = 4, scheme, revocationCap = 1)
        cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
        val gate = CompletableDeferred<Unit>()
        store.gate = gate
        val revocation = launch { cache.merge(h.persona, listOf(revokeB(h)), presenterAdmitted = false, now = 0) }
        runCurrent()
        val gateHeld = store.gate == null && !gate.isCompleted
        revocation.cancel()
        gate.complete(Unit)
        revocation.join()
        assertAll(
            { assertTrue(gateHeld, "the rig: the revocation's write was held at the gate") },
            { assertTrue(revocation.isCancelled, "the rig: the caller was cancelled") },
            { assertEquals(false, cache.graph(h.persona)?.isValid(b.id), "the rig: the change landed") },
            { assertEquals(1, cache.revocationCapAlerts, "and the crossing it made warned") },
        )
    }

    @Test
    fun issuedSetSurvivesReopen() = runTest {
        val h = history()
        val store = InMemoryDurableStore()
        PersonaCache.open(store, bound = 2, scheme).recordPassIssuedTo(h.persona, Grant.NO_EXPIRY)
        val reopened = PersonaCache.open(store, bound = 2, scheme)
        // A refused presenter brings the persona's history and the owner's revocation of B: the
        // revocation stands, so it and everything it names are kept.
        val rev = revokeB(h)
        val merged = reopened.merge(h.persona, h.all + rev, presenterAdmitted = false, now = 0)
        val floodEvicted = reopened.flood(5)
        val control = PersonaCache.open(InMemoryDurableStore(), bound = 2, scheme).merge(h.persona, h.all + rev, presenterAdmitted = false, now = 0)
        val again = PersonaCache.open(store, bound = 2, scheme)
        assertAll(
            { assertNotNull(merged, "a persona with an issued pass keeps a refused joiner's news even before any device was admitted") },
            { assertNull(control, "the control: on an empty store the same merge caches nothing") },
            { assertTrue(floodEvicted && reopened.evictions >= 3, "the rig: the flood evicted ${reopened.evictions}") },
            { assertNotNull(reopened.graph(h.persona), "and it is never evicted") },
            { assertEquals((h.all + rev).map { it.hash }.toSet(), again.graph(h.persona)?.statements?.map { it.hash }?.toSet(), "its graph survives a second reopen") },
        )
    }

    @Test
    fun cacheSurvivesReopenInRecencyOrderWithItsTombstone() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val retired = retire(p, o, device(o, oa))
        val store = InMemoryDurableStore()
        val cache = PersonaCache.open(store, bound = 2, scheme)
        cache.merge(p, listOf(inception, oa, retired), presenterAdmitted = true, now = 0)
        cache.flood(3)
        val reopened = PersonaCache.open(store, bound = 2, scheme)
        assertAll(
            { assertEquals(cache.personas(), reopened.personas()) },
            { assertTrue(reopened.isRetired(p)) },
            { assertEquals(cache.graph(p)?.statements?.map { it.wire.toHexString() }, reopened.graph(p)?.statements?.map { it.wire.toHexString() }) },
        )
    }

    @Test
    fun inMemoryCacheWritesNothing() = runTest {
        // An in-memory cache is handed no store, so it has nothing to write to; what this pins is
        // that it needs none: the same run gives the same answers it gives on a store, and the
        // store run is shown to write.
        val h = history()
        val counting = CountingStore()
        val durable = PersonaCache.open(counting, bound = 2, scheme)
        val memory = PersonaCache.inMemory(bound = 2, scheme)
        for (cache in listOf(durable, memory)) {
            cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
            cache.recordPassIssuedTo(h.persona, Grant.NO_EXPIRY)
            cache.merge(h.persona, listOf(revokeB(h)), presenterAdmitted = false, now = 0)
            cache.flood(3)
        }
        assertAll(
            { assertTrue(counting.writes > 0, "the control: the same run on a store writes (${counting.writes})") },
            { assertEquals(durable.personas(), memory.personas()) },
            { assertEquals(durable.graph(h.persona)?.statements?.map { it.hash }, memory.graph(h.persona)?.statements?.map { it.hash }) },
        )
    }

    @Test
    fun damagedStoreIsRefusedNotOpenedEmpty() = runTest {
        val store = InMemoryDurableStore()
        store.write(PersonaCache.DEFAULT_STORE_KEY, byteArrayOf(1, 2, 3))
        val failure = assertFailsWith<IllegalStateException> { PersonaCache.open(store, bound = 2, scheme) }
        assertTrue(failure.message.orEmpty().contains(PersonaCache.DEFAULT_STORE_KEY.name), failure.message)
    }

    @Test
    fun storeNeverEndsOnAnOlderSnapshot() = runTest {
        val h = history()
        val store = GatedStore()
        val cache = PersonaCache.open(store, bound = 4, scheme)
        cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
        val gate = CompletableDeferred<Unit>()
        store.gate = gate
        val revocation = launch { cache.merge(h.persona, listOf(revokeB(h)), presenterAdmitted = false, now = 0) }
        runCurrent()
        val issue = launch { cache.recordPassIssuedTo(h.persona, Grant.NO_EXPIRY) }
        runCurrent()
        val gateHeld = store.gate == null && !gate.isCompleted
        gate.complete(Unit)
        revocation.join()
        issue.join()
        val reopened = PersonaCache.open(store, bound = 1, scheme)
        val floodEvicted = reopened.flood(2)
        assertAll(
            { assertTrue(gateHeld, "the rig: the revocation's write was held at the gate") },
            { assertTrue(floodEvicted && reopened.evictions >= 1, "the rig: the flood evicted ${reopened.evictions}") },
            { assertEquals(false, reopened.graph(h.persona)?.isValid(b.id), "the revocation reached the store") },
            { assertNotNull(reopened.graph(h.persona), "and so did the issued pass, which pins it past the flood") },
        )
    }

    @Test
    fun aBundleLedByAnotherPersonaCachesNothingForIt() = runTest {
        val h = history()
        val throwaway = incept(700)
        val cache = PersonaCache.inMemory(bound = 2, scheme)
        val residents = listOf(incept(701), incept(702))
        residents.forEach { cache.merge(it.persona, listOf(it), presenterAdmitted = true, now = 0) }
        val bundle = listOf(throwaway) + h.all
        val merge = cache.merge(h.persona, bundle, presenterAdmitted = true, now = 0)
        assertAll(
            { assertNull(cache.graph(throwaway.persona), "the stranger leading the bundle is not cached") },
            { assertTrue(merge?.refused.orEmpty().any { it.hash == throwaway.hash }, "and its inception is refused") },
            { assertNotNull(cache.graph(h.persona), "the persona named is") },
            { assertEquals(listOf(residents[1].persona, h.persona), cache.personas(), "it evicted one resident, for itself only") },
            { assertEquals(1, cache.evictions) },
        )
    }

    @Test
    fun aRetryAfterAFailedWriteMakesTheWholeChange() = runTest {
        val h = history()
        val store = FailingStore()
        val cache = PersonaCache.open(store, bound = 1, scheme)
        cache.merge(h.persona, h.all, presenterAdmitted = true, now = 0)
        store.failNext = true
        val passFailure = assertFailsWith<IllegalStateException> { cache.recordPassIssuedTo(h.persona, Grant.NO_EXPIRY) }
        cache.recordPassIssuedTo(h.persona, Grant.NO_EXPIRY)
        store.failNext = true
        val revocation = revokeB(h)
        val revocationFailure = assertFailsWith<IllegalStateException> { cache.merge(h.persona, listOf(revocation), presenterAdmitted = false, now = 0) }
        val readBetween = cache.graph(h.persona)?.isValid(b.id)
        cache.merge(h.persona, listOf(revocation), presenterAdmitted = false, now = 0)
        val reopened = PersonaCache.open(store, bound = 1, scheme)
        val floodEvicted = reopened.flood(2)
        assertAll(
            { assertEquals("the disk is full", passFailure.message, "the rig: the pass's first write failed") },
            { assertEquals("the disk is full", revocationFailure.message, "the rig: the revocation's first write failed") },
            { assertEquals(2, store.failures) },
            { assertEquals(true, readBetween, "a revocation whose write failed is not seen before it is written") },
            { assertTrue(floodEvicted, "the rig: the flood evicted") },
            { assertNotNull(reopened.graph(h.persona), "the retried pass reached the store, so it pins the persona") },
            { assertEquals(false, reopened.graph(h.persona)?.isValid(b.id), "the retried revocation reached the store") },
        )
    }

    @Test
    fun refusedJoinerOfAPassHolderAddsOnlyNews() = runTest {
        val h = history()
        val p = h.persona
        val store = CountingStore()
        val cache = PersonaCache.open(store, bound = 4, scheme)
        cache.merge(p, h.all, presenterAdmitted = true, now = 0)
        cache.recordPassIssuedTo(p, Grant.NO_EXPIRY)
        // B, still valid when it signed, endorses C; a stranger X endorses a key of its own.
        val junk = endorse(p, b, device(b, null, listOf(h.ob)), c.id)
        val x = key(9)
        val strangers = endorse(p, x, device(x, null, listOf(h.inception)), key(10).id)
        val writesBefore = store.writes
        val junkOnly = cache.merge(p, listOf(junk, strangers), presenterAdmitted = false, now = 0)
        val writesAfterJunk = store.writes
        val rev = revokeB(h)
        cache.merge(p, listOf(rev, junk), presenterAdmitted = false, now = 0)
        val after = assertNotNull(cache.graph(p))
        val hashes = after.statements.map { it.hash }.toSet()

        val control = PersonaCache.inMemory(bound = 4, scheme)
        control.merge(p, h.all, presenterAdmitted = true, now = 0)
        control.merge(p, listOf(junk, strangers), presenterAdmitted = true, now = 0)
        val controlHashes = assertNotNull(control.graph(p)).statements.map { it.hash }.toSet()
        assertAll(
            { assertTrue(junk.hash in controlHashes && strangers.hash in controlHashes, "the control: from an admitted presenter both are stored") },
            { assertFalse(junk.hash in hashes, "a pass holder's refused presenter adds no endorsement") },
            { assertFalse(strangers.hash in hashes) },
            { assertEquals(setOf(junk.hash, strangers.hash), junkOnly?.refused?.map { it.hash }?.toSet()) },
            { assertEquals(writesBefore, writesAfterJunk, "a refused merge that changed nothing writes nothing") },
            { assertTrue(rev.hash in hashes, "the standing revocation from the same presenter is stored") },
            { assertFalse(after.isValid(b.id)) },
        )
    }

    private class CountingStore : DurableStore {
        private val inner = InMemoryDurableStore()
        var writes = 0

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            writes++
            inner.write(key, bytes)
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }

    /** A store whose next write throws once [failNext] is set. */
    private class FailingStore : DurableStore {
        private val inner = InMemoryDurableStore()
        var failNext = false
        var failures = 0

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            if (failNext) {
                failNext = false
                failures++
                throw IllegalStateException("the disk is full")
            }
            inner.write(key, bytes)
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }

    /** A store whose next write, once [gate] is set, waits for it to complete. */
    private class GatedStore : DurableStore {
        private val inner = InMemoryDurableStore()
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            val held = gate
            gate = null
            held?.await()
            inner.write(key, bytes)
        }

        override suspend fun delete(key: StoreKey) = inner.delete(key)
    }

    private companion object {
        const val HOUR = 3_600_000L
    }
}
