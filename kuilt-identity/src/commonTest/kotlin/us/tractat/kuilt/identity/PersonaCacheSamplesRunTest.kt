package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Executes the persona cache sample on every target, on real P-256, so the snippet the cookbook
 * quotes cannot drift from code that runs: an admitted persona's first key speaks for it, and the
 * same statements from a joiner never admitted leave nothing cached.
 */
class PersonaCacheSamplesRunTest {
    @Test
    fun personaCacheSampleRuns() = runTest {
        val first = DeviceKey.generate()
        val inception = Inception.create(first.asStatementSigner(), PersonaSealingKey(first.id.compressedPoint()), recoveryKeys = emptyList())
        val refused = samplePersonaCache(InMemoryDurableStore(), inception.persona, listOf(inception.wire), first.id, admitted = false, now = 1_700_000_000_000L, passNotAfter = 1_700_003_600_000L)
        val admitted = samplePersonaCache(InMemoryDurableStore(), inception.persona, listOf(inception.wire), first.id, admitted = true, now = 1_700_000_000_000L, passNotAfter = 1_700_003_600_000L)
        assertAll(
            { assertTrue(admitted) },
            { assertFalse(refused, "a persona nobody admitted is not cached") },
        )
    }
}
