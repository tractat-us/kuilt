@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.fakeKeyStore
import kotlin.test.Test
import kotlin.time.Instant

// TEMPORARY: regenerates ActAsDeviceWireTest's frames. Deleted before the PR is ready.
class TmpCaptureFramesTest {
    private val clock = { Instant.fromEpochMilliseconds(1_000L) }

    @Test
    fun capture() {
        val runs = (1..8).map {
            var sent: List<String> = emptyList()
            runTest {
                sent = deviceRoundTripFrames { loom, scope ->
                    SeamHostRoomFactory(loom, scope.backgroundScope, clock, fakeKeyStore(40), actAs = { ActAs.Device }) to
                        SeamRoomFactory(loom, scope.backgroundScope, clock, fakeKeyStore(41), actAs = { ActAs.Device }, deviceId = { "phone-41" })
                }
            }
            sent
        }
        java.io.File("/private/tmp/claude-501/s/579181580606/scratchpad/w3949/frames.txt").writeText(maskRandomBytes(runs).joinToString("\n"))
    }
}
