package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.test.testCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CapabilityMatrixTest {

    @Test
    fun aRowSaysWhatTheFabricPromisesAndWhyNotOtherwise() {
        val radio = testCapability(encrypted = Claim.Yes, confirmsFlush = Claim.Yes, watchesPath = Claim.Yes)
        val relay = testCapability(
            encrypted = Claim.No("plain | clear"),
            confirmsFlush = Claim.No("queued"),
            watchesPath = Claim.No("deaf"),
            reach = Reach.ROUTED,
        )
        assertEquals(
            """
            | Fabric | encrypted | confirmsFlush | watchesPath | reach | mesh evidence |
            | --- | --- | --- | --- | --- | --- |
            | Radio | ✓ | ✓ | ✓ | DIRECT | two peers at most |
            | Relay | – plain \| clear | – queued | – deaf | ROUTED |  |
            """.trimIndent(),
            renderMatrix(listOf(MatrixEntry("Radio", radio, "two peers at most"), MatrixEntry("Relay", relay))),
        )
    }

    @Test
    fun aFabricThatSaysDirectMustSayWhyThatIsBelieved() {
        for (evidence in listOf(null, "  ")) {
            assertFailsWith<IllegalArgumentException> {
                renderMatrix(listOf(MatrixEntry("Mesh", testCapability(reach = Reach.DIRECT), evidence)))
            }
        }
    }
}
