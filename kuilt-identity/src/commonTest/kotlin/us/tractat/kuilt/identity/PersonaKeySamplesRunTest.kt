package us.tractat.kuilt.identity

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * Executes the persona key store sample on every target, so the snippet the cookbook quotes verbatim
 * cannot drift from code that runs. Its `check`s are the assertions: a new key has no head, a signed
 * statement becomes the head, a handle reads back to the same key and head, and a forgotten handle
 * names nothing.
 */
class PersonaKeySamplesRunTest {
    @Test
    fun personaKeyStoreSampleRuns(): TestResult = runTest { samplePersonaKeyStore() }
}
