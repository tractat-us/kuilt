package us.tractat.kuilt.otel.tap.admit

import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.SingleSeamConformanceSuite
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The end that asks for the code. The other end knows it. */
class TokenVerifierSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = verifier(under, scope)
    override suspend fun wrapBoth(near: Seam, far: Seam, scope: TestScope) = verifier(near, scope) to prover(far, scope)

    override fun absentPeerDeclaration() = ObligationDeclaration.NotApplicable.ContractDiffers(
        "a send to a peer that is not admitted is dropped, whether or not it is there",
    )
}

/** The end that presents the code. */
class TokenProverSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = prover(under, scope)
    override suspend fun wrapBoth(near: Seam, far: Seam, scope: TestScope) = prover(near, scope) to verifier(far, scope)
}

private val CLOCK = object : Clock {
    override fun now(): Instant = Instant.fromEpochSeconds(1_700_000_000)
}
private val TOKEN = LogTapJoinToken.issue(Random(1), CLOCK, ttl = 5.minutes)

private fun verifier(seam: Seam, scope: TestScope): Seam =
    seam.tokenGated(GateRole.Verifier(TOKEN, CLOCK, Random(7)), scope.backgroundScope)

private fun prover(seam: Seam, scope: TestScope): Seam = seam.tokenGated(GateRole.Prover(TOKEN.code), scope.backgroundScope)
