@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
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
 * Version `0x03` of the persona cache's stored layout: what was heard of each person, after the
 * entries. Every damaged form is refused beside the bytes as written, which open.
 */
class PersonaCacheHeardLayoutTest {
    /** A cache holding one person, H (its inception alone), that heard H's list naming one agent. */
    private suspend fun heardBytes(): ByteArray {
        val h = incept(1)
        val store = InMemoryDurableStore()
        val cache = PersonaCache.open(store, bound = 2, scheme)
        assertNotNull(cache.merge(h.persona, listOf(h), presenterAdmitted = true, now = NOW), "rig: H admitted")
        val list = PublishedRevocations.issue(key(1), GrantAuthority.Persona(h.persona, key(1).id), mapOf(incept(11).persona to NOW)).wire
        assertEquals(HearOutcome.Heard, cache.hear(list, GrantPresenter.PersonaKey(key(1).id, h.persona), listOf(h)), "rig: heard")
        return assertNotNull(store.read(PersonaCache.DEFAULT_STORE_KEY))
    }

    private suspend fun openOver(bytes: ByteArray): PersonaCache {
        val store = InMemoryDurableStore()
        store.write(PersonaCache.DEFAULT_STORE_KEY, bytes)
        return PersonaCache.open(store, bound = 2, scheme)
    }

    @Test
    fun theHeardSectionDecodesAndADamagedOneDoesNot() = runTest {
        val bytes = heardBytes()
        // The trailing section: a count, H's hash, the heard flag, a count, one agent's hash and cutoff.
        val section = 4 + StatementHash.SIZE + 1 + 4 + StatementHash.SIZE + 8
        val flag = bytes.size - section + 4 + StatementHash.SIZE
        val decoded = PersonaCacheLayout.decode(bytes)
        val cut = bytes.copyOf(bytes.size - 1)
        val badFlag = bytes.copyOf().also { it[flag] = 0x02 }
        val asVersionTwo = bytes.copyOf().also { it[3] = 0x02 }
        val h = incept(1).persona
        val expected = mapOf(h to HeardState(true, mapOf(incept(11).persona to NOW)))
        val opened = openOver(bytes).heardOf(h)?.isHeard == true
        assertAll(
            { assertEquals(0x03.toByte(), bytes[3], "rig: written as version 3") },
            { assertEquals(0x01.toByte(), bytes[flag], "rig: the flag is where the layout puts it") },
            { assertEquals(expected, decoded?.heard, "control: the bytes as written") },
            { assertTrue(opened, "control: and they open, H heard") },
            { assertNull(PersonaCacheLayout.decode(cut), "cut inside the last cutoff") },
            { assertNull(PersonaCacheLayout.decode(badFlag), "a flag neither 0 nor 1") },
            { assertNull(PersonaCacheLayout.decode(asVersionTwo), "version 2 with a heard section after it") },
        )
    }

    @Test
    fun aHeardRecordThatSaysNothingOrNamesNoEntryIsRefused() = runTest {
        val h = incept(1)
        val entry = listOf(listOf(h.wire))
        val good = PersonaCacheLayout.encode(emptyMap(), entry, mapOf(h.persona to HeardState(true, emptyMap())))
        val orphan = PersonaCacheLayout.encode(emptyMap(), emptyList(), mapOf(h.persona to HeardState(true, emptyMap())))
        val opened = openOver(good).heardOf(h.persona)?.isHeard == true
        val refused = assertFailsWith<IllegalStateException> { openOver(orphan) }
        val saysNothing = assertFailsWith<IllegalStateException> {
            PersonaCacheLayout.encode(emptyMap(), entry, mapOf(h.persona to HeardState(false, emptyMap())))
        }
        assertAll(
            { assertTrue(opened, "control: a heard record beside its entry") },
            { assertTrue(refused.message.orEmpty().contains("without its entry"), "a heard record with no entry: $refused") },
            { assertTrue(saysNothing.message.orEmpty().contains("says nothing"), "not heard and no cutoffs is not written: $saysNothing") },
        )
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
    }
}
