package us.tractat.kuilt.webrtc

import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.FlushFixture
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.Paced
import kotlin.time.Duration

/**
 * Verifies that [WebRTCPeerLinkFactory] satisfies every invariant in [SeamConformanceSuite]
 * when backed by the in-memory [PairedFacadeFactory] / [PairedSignalingChannels] harness.
 *
 * Two factories share a fixed room name and are wired via paired fakes so open()/join()
 * can proceed concurrently without a real WebRTC environment. The paired fake already
 * drives both roles — it is the same harness used by [WebRTCPeerLinkFactoryTest]. [WebRTCConformanceTest] has the
 * link's features at both ends, and the two below it have an end without them.
 *
 * The suite needs virtual time, so it cannot run over a real `RTCPeerConnection`. [BrowserDataChannelTest] does.
 *
 * **The [ICE_CONNECTED] emissions in [newLoomPair] are load-bearing — do not delete them.** The
 * seam says it `watchesPath`, which selects the AWAITING branch of
 * [SeamConformanceSuite.wovenSeamCapabilityIsHonest], which blocks on
 * `capability.first { it.availability !is Unknown }`, and the ICE observer is the ONLY thing that
 * can satisfy it — there is no static availability seed ([WebRTCPeerLinkFactory]'s static report
 * supplies the ROLES only). [PairedFacadeFactory] starts from a `null` ICE state, so an unseeded
 * seam publishes `Unknown` forever: the await would never complete and the test would die on
 * `runTest`'s wall-clock backstop. [WebRTCPeerLinkCapabilityTest] pins that unseeded-floor
 * behaviour directly, so the claim this comment rests on is asserted rather than merely
 * asserted-about.
 */
abstract class WebRTCConformance internal constructor(
    private val hostSettings: (Duration) -> LinkSettings,
    private val joinerSettings: (Duration) -> LinkSettings,
) : SeamConformanceSuite() {

    /** The paired fake names a largest message, as Chrome does. */
    override fun payloadBudgetGap(): String? = null

    /** The current rig does not inject malformed announcements; these obligations remain unproven (#2561). */
    override fun duplicatePeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)

    override fun blankPeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)

    private companion object {
        /**
         * An ICE agent with a working candidate pair — the reading that folds to
         * [us.tractat.kuilt.core.FabricAvailability.Available]. Published on both paired fakes in
         * [newLoomPair] to drive the #1544 observer loop. Required setup, not decoration.
         */
        val ICE_CONNECTED = IceConnectionState.Connected

        /** Both sides of the 2-peer data channel — what a genuine transport death must sever. */
        const val BOTH_SIDES = 2
    }

    private val room = "conformance-room"

    /**
     * The facade factory backing the current pair, held so [injectMidSessionDeath] can drop the
     * data channel. Either half of the pair would do — both share one remote-close signal pair.
     */
    private var facades: PairedFacadeFactory? = null

    override fun newLoomPair(): Pair<Loom, Loom> {
        val (hostFacFactory, joinerFacFactory) = PairedFacadeFactory.pair()
        facades = hostFacFactory
        val (hostSig, joinerSig) = PairedSignalingChannels.pair()
        // LOAD-BEARING (#1544/#1712): the ICE observer is the only source of a non-Unknown
        // availability, and the suite's watchesPath branch AWAITS one. Delete these and
        // the suite hangs to timeout.
        hostFacFactory.emitIceConnectionState(ICE_CONNECTED)
        joinerFacFactory.emitIceConnectionState(ICE_CONNECTED)
        val host = WebRTCPeerLinkFactory(
            signaling = hostSig,
            room = room,
            iceConfig = IceConfig.NoServers,
            facadeFactory = hostFacFactory,
            linkSettings = hostSettings,
        )
        val joiner = WebRTCPeerLinkFactory(
            signaling = joinerSig,
            room = room,
            iceConfig = IceConfig.NoServers,
            facadeFactory = joinerFacFactory,
            linkSettings = joinerSettings,
        )
        return host.promising(hostSettings) to joiner.promising(joinerSettings)
    }

    /** The browser cannot tell, so it takes a far end that reports what it has read. */
    override fun flushFixture(): FlushFixture =
        if (hostSettings === WITH_ALL && joinerSettings === WITH_ALL) {
            FlushFixture.CannotHold("the browser takes every send at once; PeerMeshFlushByReportConformanceTest holds one over a transport that cannot tell")
        } else {
            FlushFixture.Unsupported(CapabilityGaps.FLUSH)
        }

    /**
     * The joiner's tag. [WebRTCPeerLinkFactory] ignores [Tag.peerKey] and uses its
     * own pinned [room]; [Tag.sessionName] is used only for peer-id labelling.
     */
    override fun joinTag(): Tag = object : Tag {
        override val sessionName = "host"
        override val peerKey = room
    }

    /**
     * Kill the data channel under both seams with no `close()` anywhere, as a browser's `onclose` reports it when the
     * connection dies (#1442).
     *
     * ## Why this returns a count rather than a bare `true`
     *
     * [SeamConformanceSuite.incomingCompletesOnInjectedMidSessionDeath] reads only *terminal* state,
     * so it would pass just as happily on a pair that was already dead — crediting a tear this rig
     * did not cause. Two guards make the injection prove it is the thing being observed: the `check`
     * asserts both seams were live *before* the drop (the `dropBothEnds` pattern in
     * `:kuilt-conformance`), and the fake reports how many sides it **actually** severed (the
     * `FakeNwRadio.dropAllLinks` pattern — a `CompletableDeferred` already completed answers
     * `false`). Anything but both leaves this honestly `false`, so the harness reads as unproven and
     * [midSessionDeathDeclaration] reds — never falsely green.
     */
    override suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean {
        check(host.state.value !is SeamState.Torn && joiner.state.value !is SeamState.Torn) {
            "mid-session-death rig precondition: both seams must be live before the data channel is " +
                "dropped, or the obligation would pass on a tear this rig did not cause; got " +
                "host=${host.state.value}, joiner=${joiner.state.value}"
        }
        return facades?.dropTransport() == BOTH_SIDES
    }

    /** Proven: this harness closes both data channels under a live session, so no gap (#1442). */
    override fun midSessionDeathDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath("the greeting: the joiner reads the host's id off the wire before its seam is made")
}

/** The factory promises what every factory an app can make does. One made without a feature here must not promise it. */
private fun WebRTCPeerLinkFactory.promising(settings: (Duration) -> LinkSettings): Loom = if (settings === WITH_ALL) this else PlainLoom(this)

private class PlainLoom(private val factory: WebRTCPeerLinkFactory) : Loom by factory {
    override fun capability(): TransportCapability =
        factory.capability().copy(features = LinkFeatures.of { FeatureSupport.None("switched off") })
}

private val WITH_ALL: (Duration) -> LinkSettings = ::LinkSettings

@OptIn(CoreInternalApi::class)
private val WITHOUT_PACED: (Duration) -> LinkSettings = { LinkSettings(it).without(Paced) }

class WebRTCConformanceTest : WebRTCConformance(WITH_ALL, WITH_ALL)
class OnlyTheHostPacedWebRTCConformanceTest : WebRTCConformance(WITH_ALL, WITHOUT_PACED)
class OnlyTheJoinerPacedWebRTCConformanceTest : WebRTCConformance(WITHOUT_PACED, WITH_ALL)
