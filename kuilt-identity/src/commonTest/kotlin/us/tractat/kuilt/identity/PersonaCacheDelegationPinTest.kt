@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Graphs.device
import us.tractat.kuilt.identity.Graphs.endorse
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.revoke
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [PersonaCache.recordDelegationFrom]: a verifier that found a delegation valid pins its person, so
 * news about the person merged by anyone is kept while the delegation may come back, and only the
 * news (personas spec § *Phase 3*, *What the verifier caches*). Every arm that shows a pin keeping
 * something shows, in the same run, the same merge keeping nothing without it.
 */
class PersonaCacheDelegationPinTest {
    private val o = key(1)
    private val a = key(2)
    private val b = key(3)

    private class Person(val inception: Inception, val oa: Endorsement, val ob: Endorsement, val revokeB: Revocation) {
        val persona: PersonaId get() = inception.persona
    }

    private suspend fun person(): Person {
        val inception = incept(1)
        val oa = endorse(inception.persona, o, device(o, inception), a.id)
        val ob = endorse(inception.persona, o, device(o, oa), b.id)
        val revokeB = revoke(inception.persona, o, device(o, ob), b.id)
        return Person(inception, oa, ob, revokeB)
    }

    @Test
    fun aPinnedPersonKeepsItsRevocationsFromAnyone() = runTest {
        val h = person()
        val unpinned = PersonaCache.inMemory(bound = 8, scheme)
        val pinned = PersonaCache.inMemory(bound = 8, scheme).apply { recordDelegationFrom(h.persona, NOT_AFTER, NOW) }
        val news = listOf(h.inception, h.oa, h.ob, h.revokeB)
        val without = unpinned.merge(h.persona, news, presenterAdmitted = false, now = NOW)
        val with = assertNotNull(pinned.merge(h.persona, news, presenterAdmitted = false, now = NOW), "the pin starts the entry")
        assertAll(
            { assertNull(without, "control: no pin, nothing about a stranger is kept") },
            { assertTrue(h.revokeB.hash in with.graph.statements.map { it.hash }, "the revocation is kept") },
            { assertFalse(with.graph.isValid(b.id), "and counts: B no longer speaks for the person here") },
        )
    }

    @Test
    fun aPinKeepsTheNewsAndNeverTheRest() = runTest {
        // An endorsement no revocation names is not news: the person's full graph never takes space here.
        val h = person()
        val cache = PersonaCache.inMemory(bound = 8, scheme).apply { recordDelegationFrom(h.persona, NOT_AFTER, NOW) }
        val merge = assertNotNull(cache.merge(h.persona, listOf(h.inception, h.oa), presenterAdmitted = false, now = NOW))
        assertAll(
            { assertEquals(listOf(h.inception.hash), merge.graph.statements.map { it.hash }, "the inception alone is stored") },
            { assertTrue(h.oa.hash in merge.refused.map { it.hash }, "the endorsement is refused") },
        )
    }

    @Test
    fun aPinLapsesOnceTheDelegationHasRunOutByTheSkewAllowance() = runTest {
        val h = person()
        val news = listOf(h.inception, h.oa, h.ob, h.revokeB)
        val atTheEdge = PersonaCache.inMemory(bound = 8, scheme).apply { recordDelegationFrom(h.persona, NOT_AFTER, NOW) }
        val past = PersonaCache.inMemory(bound = 8, scheme).apply { recordDelegationFrom(h.persona, NOT_AFTER, NOW) }
        val kept = atTheEdge.merge(h.persona, news, presenterAdmitted = false, now = NOT_AFTER + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS - 1)
        val lapsed = past.merge(h.persona, news, presenterAdmitted = false, now = NOT_AFTER + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS)
        assertAll(
            { assertNotNull(kept, "control: within the allowance the pin holds") },
            { assertNull(lapsed, "run out by the allowance, the pin keeps nothing") },
        )
    }

    @Test
    fun aPassAndADelegationForOnePersonKeepTheLaterNotAfterWhicheverCameFirst() = runTest {
        // One pin record per persona. At `now` the pass alone has run out by the allowance; the delegation has not.
        val h = person()
        val news = listOf(h.inception, h.oa, h.ob, h.revokeB)
        val now = NOT_AFTER + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        val later = NOT_AFTER + 3_600_000L
        val passOnly = PersonaCache.inMemory(bound = 8, scheme).apply { recordPassIssuedTo(h.persona, NOT_AFTER) }
        val passThenDelegation = PersonaCache.inMemory(bound = 8, scheme).apply {
            recordPassIssuedTo(h.persona, NOT_AFTER)
            recordDelegationFrom(h.persona, later, NOW)
        }
        val delegationThenPass = PersonaCache.inMemory(bound = 8, scheme).apply {
            recordDelegationFrom(h.persona, later, NOW)
            recordPassIssuedTo(h.persona, NOT_AFTER)
        }
        val laterPassThenEarlierDelegation = PersonaCache.inMemory(bound = 8, scheme).apply {
            recordPassIssuedTo(h.persona, later)
            recordDelegationFrom(h.persona, NOT_AFTER, NOW)
        }
        val lapsed = passOnly.merge(h.persona, news, presenterAdmitted = false, now = now)
        val keptA = passThenDelegation.merge(h.persona, news, presenterAdmitted = false, now = now)
        val keptB = delegationThenPass.merge(h.persona, news, presenterAdmitted = false, now = now)
        val keptC = laterPassThenEarlierDelegation.merge(h.persona, news, presenterAdmitted = false, now = now)
        assertAll(
            { assertNull(lapsed, "control: the pass alone has lapsed at now") },
            { assertNotNull(keptA, "a later delegation after the pass holds the pin") },
            { assertNotNull(keptB, "an earlier pass after the delegation does not shorten it") },
            { assertNotNull(keptC, "an earlier delegation after a later pass does not shorten it") },
        )
    }

    @Test
    fun aDelegationWithNoExpiryCountsAgainstTheCap() = runTest {
        // The cap counts entries, so each pinned person gets one: its inception, with no news that pins it.
        val h = person()
        val short = PersonaCache.inMemory(bound = 8, scheme, revocationCap = 1).apply { recordDelegationFrom(h.persona, NOT_AFTER, NOW) }
        val forGood = PersonaCache.inMemory(bound = 8, scheme, revocationCap = 1).apply { recordDelegationFrom(h.persona, Grant.NO_EXPIRY, NOW) }
        assertNotNull(short.merge(h.persona, listOf(h.inception), presenterAdmitted = false, now = NOW), "rig: the short pin starts an entry")
        assertNotNull(forGood.merge(h.persona, listOf(h.inception), presenterAdmitted = false, now = NOW), "rig: so does the one with no expiry")
        assertAll(
            { assertEquals(0, short.revocationCapAlerts, "control: a pin that lapses is not counted") },
            { assertEquals(1, forGood.revocationCapAlerts, "a pin with no expiry is kept for good, and counted") },
        )
    }

    @Test
    fun aPinSurvivesReopeningTheStore() = runTest {
        val h = person()
        val store = InMemoryDurableStore()
        PersonaCache.open(store, bound = 8, scheme).recordDelegationFrom(h.persona, NOT_AFTER, NOW)
        val reopened = PersonaCache.open(store, bound = 8, scheme)
        val fresh = PersonaCache.open(InMemoryDurableStore(), bound = 8, scheme)
        val news = listOf(h.inception, h.oa, h.ob, h.revokeB)
        val kept = reopened.merge(h.persona, news, presenterAdmitted = false, now = NOW)
        val none = fresh.merge(h.persona, news, presenterAdmitted = false, now = NOW)
        assertAll(
            { assertNotNull(kept, "the reopened cache still holds the pin") },
            { assertNull(none, "control: an empty store holds none") },
        )
    }

    @Test
    fun aPinPrunesThePinsThatHaveRunOutAndRecordsNoneThatHas() = runTest {
        // The review of #4272: under open intake every valid delegation pins its person, and only a merge
        // pruned the records. Each pin now prunes too, at the time it is told, and a pin already run out
        // is not recorded.
        val h = person()
        val other = incept(21).persona
        val third = incept(31).persona
        val store = InMemoryDurableStore()
        val cache = PersonaCache.open(store, bound = 8, scheme)
        cache.recordDelegationFrom(other, NOT_AFTER, NOW)
        cache.recordPassIssuedTo(third, NOT_AFTER)
        val both = pinned(store)
        val later = NOT_AFTER + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        cache.recordDelegationFrom(h.persona, later + 3_600_000L, later)
        val pruned = pinned(store)
        cache.recordDelegationFrom(incept(41).persona, NOT_AFTER, later)
        val notRecorded = pinned(store)
        assertAll(
            { assertEquals(setOf(other, third), both, "rig: a delegation pin and a pass pin, both live") },
            { assertEquals(setOf(h.persona), pruned, "both run out by the allowance: pruned by the next pin") },
            { assertEquals(setOf(h.persona), notRecorded, "a pin already run out is not recorded") },
        )
    }

    /** The personas pinned in [store]'s written cache. */
    private suspend fun pinned(store: InMemoryDurableStore): Set<PersonaId> =
        assertNotNull(PersonaCacheLayout.decode(assertNotNull(store.read(PersonaCache.DEFAULT_STORE_KEY)))).passes.keys

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val NOT_AFTER = NOW + 3_600_000L
    }
}
