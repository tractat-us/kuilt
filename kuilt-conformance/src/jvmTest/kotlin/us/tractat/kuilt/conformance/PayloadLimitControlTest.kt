package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.session.Room
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The positive controls for [RoomConformanceSuite.aPayloadFillingTheBudgetArrivesDirectly] and
 * [RoomConformanceSuite.aPayloadFillingTheBudgetArrivesThroughARelay] (#4630): the reference rig with one
 * thing wrong on purpose must fail the row, on the assertion about that thing.
 *
 * `jvmTest` for [RoomConformanceGapDeclarationTest]'s reason: the suite's methods return `TestResult`,
 * which is `Unit` here but a `Promise` on wasm, where [assertFailsWith] would pass on a body that had
 * not run yet.
 */
class PayloadLimitControlTest {

    /** The fault itself: a room that publishes its fabric's limit, with the relay's wrapping left out. */
    @Test
    fun aBudgetWithoutTheRelaysOverheadFailsTheRelayedRow() = assertCaught(
        "sendTo must accept a payload of exactly maxPayloadBytes ($REFERENCE_FRAME_LIMIT B)",
        rig = { ReferencePayloadLimitRig(it, sendingAs = ::PublishesTheFrameLimit).harness },
    ) { aPayloadFillingTheBudgetArrivesThroughARelay() }

    /** The same room keeps its promise where nothing is wrapped, so only the relayed row can see it. */
    @Test
    fun aBudgetWithoutTheRelaysOverheadPassesTheDirectRow() {
        suiteOver { ReferencePayloadLimitRig(it, sendingAs = ::PublishesTheFrameLimit).harness }.aPayloadFillingTheBudgetArrivesDirectly()
    }

    /** A harness whose fabric publishes twice what it carries fails both rows. */
    @Test
    fun aFabricThatPublishesMoreThanItCarriesFailsTheDirectRow() = assertCaught(
        "sendTo must accept a payload of exactly maxPayloadBytes",
        rig = { ReferencePayloadLimitRig(it, published = 2 * REFERENCE_FRAME_LIMIT).harness },
    ) { aPayloadFillingTheBudgetArrivesDirectly() }

    @Test
    fun aFabricThatPublishesMoreThanItCarriesFailsTheRelayedRow() = assertCaught(
        "sendTo must accept a payload of exactly maxPayloadBytes",
        rig = { ReferencePayloadLimitRig(it, published = 2 * REFERENCE_FRAME_LIMIT).harness },
    ) { aPayloadFillingTheBudgetArrivesThroughARelay() }

    /** A refusal one byte short still adds up to the frame limit, so only filling the number and going one past it finds it. */
    @Test
    fun aRefusalOneByteShortFailsOnExactness() = assertCaught(
        "one byte past the refusal's budgetBytes",
        rig = { ReferencePayloadLimitRig(it, sendingAs = ::RefusesOneByteShort).harness },
    ) { aPayloadFillingTheBudgetArrivesThroughARelay() }

    /** A direct route handed over as the relayed one would pass with the relay's fault in place, so the row refuses it. */
    @Test
    fun aDirectRouteOfferedAsTheRelayedOneFailsAsTheRigsFault() = assertCaught(
        "rig: the sender's fabric reaches the receiver itself only on a direct route",
        rig = { scope -> ReferencePayloadLimitRig(scope).let { PayloadLimitHarness(it::direct, RelayedRoute.Supported(it::direct)) } },
    ) { aPayloadFillingTheBudgetArrivesThroughARelay() }

    private fun assertCaught(expected: String, rig: (TestScope) -> PayloadLimitHarness, row: RoomConformanceSuite.() -> TestResult) {
        val failure = assertFailsWith<AssertionError> { suiteOver(rig).row() }
        val message = failure.message.orEmpty()
        assertTrue(expected in message, "expected the row to fail on \"$expected\", got: $message")
    }

    private fun suiteOver(rig: (TestScope) -> PayloadLimitHarness): RoomConformanceSuite = object : RoomConformanceSuite() {
        override fun newReturnHarness(scope: TestScope): ReturnFixture = ReturnFixture.Unsupported(UNUSED)

        override suspend fun newPersonaHarness(scope: TestScope): PersonaFixture = PersonaFixture.Unsupported(UNUSED)

        override fun newPayloadLimitHarness(scope: TestScope): PayloadLimitFixture = PayloadLimitFixture.Supported(rig(scope))
    }

    private class PublishesTheFrameLimit(private val room: Room) : Room by room {
        override val maxPayloadBytes: Int get() = REFERENCE_FRAME_LIMIT
    }

    private class RefusesOneByteShort(private val room: Room) : Room by room {
        override suspend fun sendTo(peer: PeerId, bytes: ByteArray) {
            try {
                room.sendTo(peer, bytes)
            } catch (refused: PayloadTooLarge) {
                throw PayloadTooLarge(refused.payloadBytes, refused.budgetBytes - 1, refused.reservedBytes + 1)
            }
        }
    }

    private companion object {
        /** For the fixtures these controls never run. */
        const val UNUSED = "https://github.com/tractat-us/kuilt/issues/4630"
    }
}
