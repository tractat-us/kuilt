package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The positive controls for [RoomConformanceSuite.twoPersonasOnOneDeviceSendNothingInCommon]
 * (personas Task 6.5): the reference rig with its two personas linked by one thing on purpose must
 * fail the row, and fail it naming that thing.
 *
 * Without these the row has no red anywhere in the tree: the reference sends nothing in common, so a
 * comparison that found nothing for any reason would be green there too. Each rig here is the
 * reference with one link planted. [TwoPersonaLink.SharedDeviceId] rewrites the persona store's bytes
 * so persona B's `localDeviceId` is A's, the state no persona store mints. [TwoPersonaLink.SharedPeerId]
 * has both join with one explicit peer id, which the factory sends as given. [TwoPersonaLink.SharedSalt]
 * mints both from one seed, so both inceptions carry one 16-byte raw salt. None plants a value of
 * exactly [SHARED_RUN_BYTES]: whether a value that short reds depends on its random neighbours.
 *
 * `jvmTest` for [RoomConformanceGapDeclarationTest]'s reason: the suite's methods return `TestResult`,
 * which is `Unit` here but a `Promise` on wasm, where [assertFailsWith] would pass on a body that had
 * not run yet.
 */
class TwoPersonaLinkControlTest {

    @Test
    fun sharedDeviceIdIsCaught() = assertCaught(TwoPersonaLink.SharedDeviceId)

    @Test
    fun sharedPeerIdIsCaught() = assertCaught(TwoPersonaLink.SharedPeerId)

    @Test
    fun sharedSaltIsCaught() = assertCaught(TwoPersonaLink.SharedSalt)

    private fun assertCaught(link: TwoPersonaLink) {
        var built: ReferenceTwoPersonaRig? = null
        val suite = object : RoomConformanceSuite() {
            override fun newReturnHarness(scope: TestScope): ReturnFixture =
                ReturnFixture.Unsupported("https://github.com/tractat-us/kuilt/issues/3955")

            override suspend fun newPersonaHarness(scope: TestScope): PersonaFixture =
                PersonaFixture.Supported(scope.referencePersonaHarness(TwoPersonaCapture.Supported(scope.referenceTwoPersonaRig(link).also { built = it })))
        }
        val failure = assertFailsWith<AssertionError> { suite.twoPersonasOnOneDeviceSendNothingInCommon() }
        val planted = checkNotNull(checkNotNull(built) { "rig: the row built no rig" }.planted) { "rig: $link planted nothing" }
        val message = failure.message.orEmpty()
        // The shape of the red, not just its presence: the comparison is what failed, and it names the
        // planted value. A red from the rig instead (an admission, a frame, an empty capture) names
        // neither.
        assertTrue(
            message.startsWith("two personas on one device sent") && "\"" in message && planted in message,
            "expected the comparison to fail naming the planted $link \"$planted\", got: $message",
        )
    }
}
