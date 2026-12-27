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
class TokenVerifierSingleSeamConformanceTest : TokenGateConformance() {
    override suspend fun wrapBoth(near: Seam, far: Seam, scope: TestScope) = verifier(near, scope) to prover(far, scope)

    override fun refusalDeclaration() = ObligationDeclaration.NotApplicable.ContractDiffers(
        "a send to a peer that is not admitted is dropped, so that nobody learns who is there",
    )
}

/** The end that presents the code. */
class TokenProverSingleSeamConformanceTest : TokenGateConformance() {
    override suspend fun wrapBoth(near: Seam, far: Seam, scope: TestScope) = prover(near, scope) to verifier(far, scope)
}

abstract class TokenGateConformance : SingleSeamConformanceSuite() {
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1_700_000_000)
    }
    private val token = LogTapJoinToken.issue(Random(1), clock, ttl = 5.minutes)

    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = prover(under, scope)

    protected fun verifier(seam: Seam, scope: TestScope): Seam =
        seam.tokenGated(GateRole.Verifier(token, clock, Random(7)), scope.backgroundScope)

    protected fun prover(seam: Seam, scope: TestScope): Seam = seam.tokenGated(GateRole.Prover(token.code), scope.backgroundScope)
}
