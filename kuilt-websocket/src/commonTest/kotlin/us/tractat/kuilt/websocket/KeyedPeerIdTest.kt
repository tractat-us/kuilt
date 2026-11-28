package us.tractat.kuilt.websocket

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [KeyedPeerId]'s format, and the ids its `init` and [KeyedPeerId.parse] refuse. */
class KeyedPeerIdTest {

    @Test
    fun keyedPeerIdSampleRuns() = runTest { sampleKeyedPeerId() }

    @Test
    fun formatsAsKeySlashLabelAndParsesBack() = runTest {
        val key = DidKey.parse(KEY_A)
        val id = KeyedPeerId(key, "tab-1")
        val parsed = KeyedPeerId.parse(PeerId("$KEY_A/tab-1"))

        assertAll(
            { assertEquals(PeerId("$KEY_A/tab-1"), id.peerId) },
            { assertEquals(id, parsed) },
            { assertEquals(key, parsed.key) },
            { assertEquals("tab-1", parsed.label) },
            { assertEquals(id.hashCode(), parsed.hashCode()) },
        )
    }

    @Test
    fun aLabelMayBeAnyNonEmptyStringWithoutASlash() = runTest {
        val key = DidKey.parse(KEY_A)
        val labels = listOf(" ", "did:key:zDn", "tab 2 — ü", "a:b#c?d")

        val parsed = labels.map { KeyedPeerId.parse(KeyedPeerId(key, it).peerId).label }

        assertEquals(labels, parsed)
    }

    @Test
    fun anEmptyLabelIsRefused() = runTest {
        val key = DidKey.parse(KEY_A)

        val parseRefused = parseRefuses("$KEY_A/")
        val orNull = KeyedPeerId.parseOrNull(PeerId("$KEY_A/"))

        assertAll(
            { assertFailsWith<IllegalArgumentException> { KeyedPeerId(key, "") } },
            { assertTrue(parseRefused, "parse refuses an empty label") },
            { assertNull(orNull) },
        )
    }

    @Test
    fun aLabelContainingASlashIsRefused() = runTest {
        val key = DidKey.parse(KEY_A)

        // The key ends at the FIRST slash, so a second one lands in the label and is refused there.
        val parseRefused = parseRefuses("$KEY_A/tab/1")
        val orNull = KeyedPeerId.parseOrNull(PeerId("$KEY_A/tab/1"))

        assertAll(
            { assertFailsWith<IllegalArgumentException> { KeyedPeerId(key, "tab/1") } },
            { assertFailsWith<IllegalArgumentException> { KeyedPeerId(key, "/") } },
            { assertTrue(parseRefused, "parse refuses a label containing a slash") },
            { assertNull(orNull) },
        )
    }

    @Test
    fun aMalformedDidKeyIsRefused() = runTest {
        val malformed = listOf(
            "alice/tab-1", // not a did:key at all
            "did:key:zDn/tab-1", // the prefix and nothing else
            "${KEY_A.dropLast(1)}/tab-1", // one character short
            "${KEY_A.dropLast(1)}0/tab-1", // `0` is not in the base58 alphabet
            "did:key:z6MkhaXgBZDvotDkL5257faiztiGiC2QtKLGpbnnEGta2doK/tab-1", // an Ed25519 key, not P-256
            "/tab-1", // no key
        )

        val refused = malformed.map { parseRefuses(it) }
        val orNull = malformed.map { KeyedPeerId.parseOrNull(PeerId(it)) }

        assertAll(
            { assertEquals(malformed.map { true }, refused, "parse refuses each of $malformed") },
            { assertEquals(malformed.map { null }, orNull, "parseOrNull answers null for each of $malformed") },
        )
    }

    @Test
    fun anIdWithNoSlashIsNotKeyed() = runTest {
        val bareKeyRefused = parseRefuses(KEY_A)
        val plainOrNull = KeyedPeerId.parseOrNull(PeerId("alice"))

        assertAll(
            { assertTrue(bareKeyRefused, "a bare key has no label") },
            { assertNull(plainOrNull) },
        )
    }

    @Test
    fun twoLabelsUnderOneKeyAreDistinctIds() = runTest {
        val key = DidKey.parse(KEY_A)
        val one = KeyedPeerId(key, "tab-1")
        val two = KeyedPeerId(key, "tab-2")
        val other = KeyedPeerId(DidKey.parse(KEY_B), "tab-1")

        assertAll(
            { assertTrue(one != two && one.peerId != two.peerId) },
            { assertTrue(one != other && one.peerId != other.peerId) },
        )
    }

    /** Whether [KeyedPeerId.parse] refuses [value] with an [IllegalArgumentException]; `parse` suspends, so not in an assertion. */
    private suspend fun parseRefuses(value: String): Boolean =
        try {
            KeyedPeerId.parse(PeerId(value))
            false
        } catch (_: IllegalArgumentException) {
            true
        }
}

internal const val KEY_A: String = "did:key:zDnaerx9CtbPJ1q36T5Ln5wYt3MQYeGRG5ehnPAmxcf5mDZpv"
internal const val KEY_B: String = "did:key:zDnaerDaTF5BXEavCrfRZEk316dpbLsfPDZ3WJ5hRTPFU2169"
