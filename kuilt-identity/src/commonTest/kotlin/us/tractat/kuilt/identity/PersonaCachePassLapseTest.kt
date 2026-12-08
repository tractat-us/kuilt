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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #4159: a pass pins a persona's entry only while the pass may still be presented. A room issues every
 * persona it admits a pass, so a pin that never lapsed kept every persona a room ever admitted, and
 * the cache's bound evicted nothing. The pin now holds until the persona's last pass has run out, by
 * [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] on the clock the host judges passes by, and a standing
 * revocation or a tombstone still pins the entry for good.
 *
 * Every arm that says an entry was kept past the bound shows, in the same run, that the flood evicted
 * something, so a cache that never evicts cannot pass it; every arm that says a pin lapsed shows the
 * same entry kept by the same flood a moment earlier.
 */
class PersonaCachePassLapseTest {
    private val o = key(1)
    private val a = key(2)
    private val b = key(3)

    private class History(val inception: Inception, val oa: Endorsement, val ob: Endorsement) {
        val persona: PersonaId get() = inception.persona
        val all: List<PersonaStatement> get() = listOf(inception, oa, ob)
    }

    private suspend fun history(first: Int): History {
        val owner = key(first)
        val inception = incept(first)
        val oa = endorse(inception.persona, owner, device(owner, inception), a.id)
        val ob = endorse(inception.persona, owner, device(owner, oa), b.id)
        return History(inception, oa, ob)
    }

    private suspend fun revokeB(h: History, first: Int): Revocation = revoke(h.persona, key(first), device(key(first), h.ob), b.id)

    /**
     * Admits [count] fresh personas at [now], each with nothing but its inception. Returns whether the
     * flood's first persona is gone: the witness that the bound evicted.
     */
    private suspend fun PersonaCache.flood(count: Int, from: Int, now: Long): Boolean {
        val first = incept(from).persona
        repeat(count) { i -> incept(from + i).let { assertNotNull(merge(it.persona, listOf(it), presenterAdmitted = true, now = now), "flood persona $i was not cached") } }
        return graph(first) == null
    }

    @Test
    fun aPassPinLapsesOnceThePassHasRunOutByTheAllowance() = runTest {
        val issued = history(first = 1)
        val renewed = history(first = 5)
        val cache = PersonaCache.inMemory(bound = 2, scheme)
        cache.merge(issued.persona, issued.all, presenterAdmitted = true, now = T0)
        cache.merge(renewed.persona, renewed.all, presenterAdmitted = true, now = T0)
        cache.recordPassIssuedTo(issued.persona, notAfter = T0 + HOUR)
        cache.recordPassIssuedTo(renewed.persona, notAfter = T0 + HOUR)
        cache.recordPassIssuedTo(renewed.persona, notAfter = T0 + 3 * HOUR)
        // An older pass recorded after a newer one does not shorten the pin.
        cache.recordPassIssuedTo(renewed.persona, notAfter = T0 + HOUR)

        val atExpiry = cache.flood(4, from = 500, now = T0 + HOUR)
        val keptAtExpiry = cache.graph(issued.persona)
        val justBefore = cache.flood(4, from = 520, now = T0 + HOUR + ALLOWANCE - 1)
        val keptJustBefore = cache.graph(issued.persona)
        val lapsed = cache.flood(4, from = 540, now = T0 + HOUR + ALLOWANCE)
        assertAll(
            { assertTrue(atExpiry && justBefore && lapsed, "the rig: each flood evicted its own first persona") },
            { assertNotNull(keptAtExpiry, "at its notAfter the pass is still pinned: a host clock behind by the allowance would take it") },
            { assertNotNull(keptJustBefore, "and a millisecond short of the allowance") },
            { assertNull(cache.graph(issued.persona), "once the pass has run out by the allowance the pin lapses, and the bound evicts it") },
            { assertNotNull(cache.graph(renewed.persona), "a later pass, recorded before or after an older one, keeps the persona pinned") },
        )
    }

    @Test
    fun aLapsedPassLeavesAStandingRevocationPinned() = runTest {
        val revoked = history(first = 1)
        val control = history(first = 5)
        val cache = PersonaCache.inMemory(bound = 2, scheme)
        cache.merge(revoked.persona, revoked.all, presenterAdmitted = true, now = T0)
        cache.recordPassIssuedTo(revoked.persona, notAfter = T0 + HOUR)
        cache.merge(revoked.persona, listOf(revokeB(revoked, first = 1)), presenterAdmitted = false, now = T0)
        cache.merge(control.persona, control.all, presenterAdmitted = true, now = T0)
        cache.recordPassIssuedTo(control.persona, notAfter = T0 + HOUR)
        val evicted = cache.flood(6, from = 600, now = T0 + 2 * HOUR)
        val kept = cache.graph(revoked.persona)
        val afterStale = kept?.merge(revoked.all, scheme)?.graph
        assertAll(
            { assertTrue(evicted, "the rig: the flood evicted") },
            { assertNull(cache.graph(control.persona), "the control: the same history and pass, with no revocation, is evicted once its pass lapsed") },
            { assertNotNull(kept, "the revocation still pins its persona once the pass has lapsed") },
            { assertEquals(false, afterStale?.isValid(b.id), "and B's stale statements do not make it valid again") },
        )
    }

    /**
     * A revocation of the persona's first key kills no endorsement, since nothing endorsed that key, so
     * the pin cannot rest on the killed endorsements alone: A, trusted, revokes O, and O stays invalid
     * past a flood.
     */
    @Test
    fun aRevocationOfTheFirstKeyPinsItsPersona() = runTest {
        val h = history(first = 1)
        val revokesO = revoke(h.persona, a, device(a, null, listOf(h.ob)), o.id)
        val cache = PersonaCache.inMemory(bound = 2, scheme)
        cache.merge(h.persona, h.all + revokesO, presenterAdmitted = true, now = T0)
        val held = assertNotNull(cache.graph(h.persona))
        val evicted = cache.flood(6, from = 650, now = T0)
        assertAll(
            { assertTrue(revokesO.hash in held.counted && !held.isValid(o.id), "the rig: A's revocation of O stands") },
            { assertTrue(held.killed().isEmpty(), "the rig: and kills no endorsement") },
            { assertTrue(evicted, "the rig: the flood evicted") },
            { assertNotNull(cache.graph(h.persona), "the revocation still pins its persona") },
        )
    }

    /**
     * A refused joiner's news reaches a persona the cache does not hold only while the persona holds a
     * live pass: once it has lapsed nobody can come back on it, and the news caches nothing, as for any
     * stranger.
     */
    @Test
    fun newsFromARefusedJoinerStartsAnEntryOnlyWhileThePassLives() = runTest {
        val h = history(first = 1)
        val rev = revokeB(h, first = 1)
        val live = PersonaCache.inMemory(bound = 2, scheme)
        live.recordPassIssuedTo(h.persona, notAfter = T0 + HOUR)
        val whileLive = live.merge(h.persona, h.all + rev, presenterAdmitted = false, now = T0 + HOUR)
        val lapsed = PersonaCache.inMemory(bound = 2, scheme)
        lapsed.recordPassIssuedTo(h.persona, notAfter = T0 + HOUR)
        val afterLapse = lapsed.merge(h.persona, h.all + rev, presenterAdmitted = false, now = T0 + HOUR + ALLOWANCE)
        assertAll(
            { assertNotNull(whileLive, "while the pass lives, a refused joiner's revocation starts the entry") },
            { assertNull(afterLapse, "once it has lapsed, it caches nothing") },
        )
    }

    /**
     * What a pass pins and until when survives a restart: reopened, the store still pins the persona
     * before its pass lapses, and lets it go after. Both halves are needed to tell a stored notAfter
     * from one read back as never or as already past.
     */
    @Test
    fun thePinsLapseSurvivesReopen() = runTest {
        val h = history(first = 1)
        val store = InMemoryDurableStore()
        val cache = PersonaCache.open(store, bound = 2, scheme)
        cache.merge(h.persona, h.all, presenterAdmitted = true, now = T0)
        cache.recordPassIssuedTo(h.persona, notAfter = T0 + HOUR)
        val before = PersonaCache.open(store, bound = 2, scheme)
        val evictedBefore = before.flood(4, from = 700, now = T0 + HOUR)
        val keptBefore = before.graph(h.persona)
        val after = PersonaCache.open(store, bound = 2, scheme)
        val evictedAfter = after.flood(4, from = 720, now = T0 + HOUR + ALLOWANCE)
        assertAll(
            { assertTrue(evictedBefore && evictedAfter, "the rig: both floods evicted") },
            { assertNotNull(keptBefore, "reopened before the pass lapsed, the persona is still pinned") },
            { assertNull(after.graph(h.persona), "reopened after, it is evicted like any other") },
        )
    }

    /**
     * A cache written before #4159 recorded no pass's notAfter. It still opens, and each persona it
     * pinned stays pinned for good, since nothing says when its pass runs out: the next write stores
     * that as never.
     */
    @Test
    fun aVersionOneCacheOpensWithItsPinsHeld() = runTest {
        val h = history(first = 1)
        val store = InMemoryDurableStore()
        store.write(PersonaCache.DEFAULT_STORE_KEY, versionOne(issued = h.inception, entries = listOf(h.all)))
        val opened = PersonaCache.open(store, bound = 2, scheme)
        val evicted = opened.flood(4, from = 800, now = Long.MAX_VALUE - 1)
        val again = PersonaCache.open(store, bound = 2, scheme)
        val evictedAgain = again.flood(4, from = 820, now = Long.MAX_VALUE - 1)
        assertAll(
            { assertTrue(evicted && evictedAgain, "the rig: both floods evicted") },
            { assertNotNull(opened.graph(h.persona), "a version-1 pin holds however late it is") },
            { assertNotNull(again.graph(h.persona), "and still holds once the cache was written again") },
        )
    }

    /**
     * The bytes a cache holding one pass, good until `T0 + HOUR`, and no entry writes: magic, version,
     * one pass (its hash, then its 8-byte notAfter from offset 40), no entries.
     */
    private suspend fun onePassBytes(): ByteArray {
        val store = InMemoryDurableStore()
        PersonaCache.open(store, bound = 2, scheme).recordPassIssuedTo(incept(1).persona, notAfter = T0 + HOUR)
        return assertNotNull(store.read(PersonaCache.DEFAULT_STORE_KEY), "the rig: the pass was written")
    }

    private suspend fun openOver(bytes: ByteArray): PersonaCache {
        val store = InMemoryDurableStore()
        store.write(PersonaCache.DEFAULT_STORE_KEY, bytes)
        return PersonaCache.open(store, bound = 2, scheme)
    }

    /** A version this build does not know, here `0x04`, is refused, never read as a version it does. */
    @Test
    fun anUnknownLayoutVersionIsRefused() = runTest {
        val bytes = onePassBytes()
        val unknown = bytes.copyOf().also { it[3] = 0x04 }
        val opened = openOver(bytes).graph(incept(1).persona)
        val refused = assertFailsWith<IllegalStateException> { openOver(unknown) }
        assertAll(
            { assertEquals(0x02.toByte(), bytes[3], "the rig: this build writes version 2") },
            { assertNull(opened, "the control: the bytes as written open, holding a pass and no entry") },
            { assertNull(PersonaCacheLayout.decode(unknown), "version 4 does not decode") },
            { assertTrue(refused.message.orEmpty().contains("not a persona cache"), "and the cache refuses to open it: $refused") },
        )
    }

    /** A version-2 cache cut off inside a pass's notAfter is refused, never read as a shorter cache. */
    @Test
    fun aVersionTwoCacheCutInsideANotAfterIsRefused() = runTest {
        val bytes = onePassBytes()
        val cut = bytes.copyOf(44)
        val opened = PersonaCacheLayout.decode(bytes)
        val persona = incept(1).persona
        val refused = assertFailsWith<IllegalStateException> { openOver(cut) }
        assertAll(
            { assertEquals(3 + 1 + 4 + StatementHash.SIZE + 8 + 4, bytes.size, "the rig: one pass and no entries, so offset 44 is inside the notAfter") },
            { assertEquals(mapOf(persona to T0 + HOUR), opened?.passes, "the control: the whole bytes decode to the pass") },
            { assertNull(PersonaCacheLayout.decode(cut), "the cut bytes do not decode") },
            { assertTrue(refused.message.orEmpty().contains("not a persona cache"), "and the cache refuses to open them: $refused") },
        )
    }

    /** The version-1 layout, as the encoder before #4159 wrote it: one issued id and [entries], inception first. */
    private fun versionOne(issued: Inception, entries: List<List<PersonaStatement>>): ByteArray {
        fun u32(v: Int) = ByteArray(4) { (v ushr (8 * (3 - it))).toByte() }
        var out = "KPC".encodeToByteArray() + byteArrayOf(0x01) + u32(1) + issued.persona.hashBytes() + u32(entries.size)
        for (entry in entries) {
            out += u32(entry.size)
            for (s in entry) out += u32(s.wire.size) + s.wire
        }
        return out
    }

    private companion object {
        const val T0 = 1_700_000_000_000L
        const val HOUR = 3_600_000L
        const val ALLOWANCE = GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
    }
}
