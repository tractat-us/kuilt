package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * What the persona cache and the passes a device keeps look like in a store, and the keys they are under (#4572). The
 * stored personas and the revocation list have their bytes in `PersonaStoreLayoutGoldenTest` and
 * `RevocationListPersistenceTest`. These were written by hand from the encoders' layout, and not by them.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. A device's next version has to read what this one stored, so a new layout gets a
 * version byte of its own.
 */
class StoredLayoutsGoldenVectorTest {

    // wire vectors: the names of what a device keeps
    @Test
    fun theKeys() = assertAll(
        { assertEquals("kuilt.identity.personas", PersonaStore.DEFAULT_STORE_KEY.name) },
        { assertEquals("kuilt.identity.persona-cache", PersonaCache.DEFAULT_STORE_KEY.name) },
        { assertEquals("kuilt.identity.revocations", RevocationList.DEFAULT_STORE_KEY.name) },
    )
    // end of wire vectors

    // wire vectors: the stored persona cache
    @Test
    fun aCacheWithNothingHeard() = assertBothWays(
        "4b5043" + "02" + // "KPC", version 2
            "00000001" + ONES + "0000018bcfe56800" + // one pass: a persona's hash, and until when
            "00000001" + "00000002" + "00000002" + "aabb" + "00000001" + "cc", // one entry of two statements
        heard = emptyMap(),
    )

    @Test
    fun aCacheWithWhatItHeard() = assertBothWays(
        "4b5043" + "03" + // version 3
            "00000001" + ONES + "0000018bcfe56800" +
            "00000001" + "00000002" + "00000002" + "aabb" + "00000001" + "cc" +
            "00000001" + ONES + "01" + // one person, heard
            "00000001" + TWOS + "0000000000000007", // one agent, and since when it does not count
        heard = mapOf(one to HeardState(isHeard = true, cutoffs = mapOf(two to 7L))),
    )

    /** No build writes version 1 any more. It had no dates. */
    @Test
    fun aCacheOfVersion1() {
        val read = assertNotNull(PersonaCacheLayout.decode(("4b5043" + "01" + "00000001" + ONES + "00000000").hexToByteArray()))
        assertEquals(mapOf(one to Grant.NO_EXPIRY), read.passes)
    }
    // end of wire vectors

    /** A version byte, then each pass after its length. `GrantTest` has the bytes of a pass. */
    @Test
    fun thePassesADeviceKeeps() = runTest {
        val grant = Grant.issue(DeviceKey.generate(), DeviceKey.generate().id, GrantScope.AnyRoomOfIssuer, 1_000L, Grant.NO_EXPIRY)
        val wire = grant.wire.toHexString()
        val length = grant.wire.size.toHexString()
        assertAll(
            // wire vectors: the passes a device keeps
            { assertEquals("01" + length + wire, StoredGrants.encode(listOf(grant)).toHexString()) },
            { assertEquals("01", StoredGrants.encode(emptyList()).toHexString()) },
            // end of wire vectors
            { assertEquals(listOf(grant), StoredGrants.decode(StoredGrants.encode(listOf(grant)))?.grants) },
        )
    }

    private fun assertBothWays(hex: String, heard: Map<PersonaId, HeardState>) {
        val passes = mapOf(one to 1_700_000_000_000L)
        val entries = listOf(listOf("aabb".hexToByteArray(), "cc".hexToByteArray()))
        val read = assertNotNull(PersonaCacheLayout.decode(hex.hexToByteArray()))
        assertAll(
            { assertEquals(hex, PersonaCacheLayout.encode(passes, entries, heard).toHexString()) },
            { assertEquals(passes, read.passes) },
            { assertEquals(listOf(listOf("aabb", "cc")), read.entries.map { entry -> entry.map { it.toHexString() } }) },
            { assertEquals(heard, read.heard) },
        )
    }

    private val one = PersonaId.of(StatementHash(ONES.hexToByteArray()))
    private val two = PersonaId.of(StatementHash(TWOS.hexToByteArray()))

    private companion object {
        val ONES = "11".repeat(32)
        val TWOS = "22".repeat(32)
    }
}
