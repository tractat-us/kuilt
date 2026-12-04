package us.tractat.kuilt.websocket

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlin.test.Test

/**
 * Executes the documentation samples on every target, so the snippets the cookbook quotes verbatim
 * cannot drift from code that runs. Their `check`s are the assertions: a dialer fetches a nonce per
 * dial, signs for the origin and path dialled under the device's own key, and presents its pass.
 */
class WebSocketSamplesRunTest {
    @Test
    fun deviceProofDialerSampleRuns(): TestResult = runTest { sampleDeviceProofDialer() }

    @Test
    fun personaHubDialSampleRuns(): TestResult = runTest { samplePersonaHubDial() }
}
