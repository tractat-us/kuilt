@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.websocket

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.store.InMemoryDurableStore
import kotlin.test.Test

/**
 * Executes the documentation samples on every target, so the snippets the cookbook quotes verbatim
 * cannot drift from code that runs. Their `check`s are the assertions: a dialer fetches a nonce per
 * dial, signs for the origin and path dialled under the device's own key, and presents its pass.
 */
class WebSocketSamplesRunTest {
    @Test
    fun deviceProofDialerSampleRuns(): TestResult = runTest { sampleDeviceProofDialer() }

    /** The sample is handed its stores: opening a [PersonaStore] names a [KeyScheme], which is behind an opt-in. */
    @Test
    fun personaHubDialSampleRuns(): TestResult = runTest {
        val store = InMemoryDeviceKeyStore()
        samplePersonaHubDial(store, PersonaStore.open(InMemoryDurableStore(), store, KeyScheme.P256))
    }
}
