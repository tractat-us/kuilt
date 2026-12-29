package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.FaultySeam
import us.tractat.kuilt.test.FlakyLifecycleSeam

/** A mux channel view, whose header is one tag byte. Closing it ends the view alone. */
class MuxChannelSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override val framingBytes = 1
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = MuxSeam(under, scope.backgroundScope).channel(7)
}

/** A named mux channel view, whose header is the length of the name and the name. */
class NamedMuxChannelSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    private val name = "a-channel"
    override val framingBytes = 1 + name.length
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = NamedMux(under, scope.backgroundScope).channel(name)
}

/** The fault injector with no fault set, which should be the seam it wraps. */
class FaultySeamSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = FaultySeam(under, scope.backgroundScope)

    override fun arrivedDeclaration() = ObligationDeclaration.NotApplicable.ContractDiffers(
        "a frame that it drops or holds has come underneath, and a detector over it must not see that",
    )
}

/** The lifecycle fault injector, before any fault. */
class FlakyLifecycleSeamSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = FlakyLifecycleSeam(under, scope.backgroundScope)

    override fun tearDeclaration() = ObligationDeclaration.NotApplicable.ContractDiffers(
        "a test drives its lifecycle by hand, so the state underneath is not passed on",
    )

    override fun tornSendDeclaration() = ObligationDeclaration.NotApplicable.ContractDiffers(
        "it stays up over a torn seam and finds nobody there, so a broadcast is dropped and a send is PeerNotConnected",
    )
}
