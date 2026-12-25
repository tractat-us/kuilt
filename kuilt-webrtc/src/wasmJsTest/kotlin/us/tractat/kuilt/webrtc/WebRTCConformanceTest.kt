package us.tractat.kuilt.webrtc

import kotlinx.coroutines.flow.first
import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.SeamCapabilities
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag

/**
 * Verifies that [WebRTCPeerLinkFactory] satisfies every invariant in [SeamConformanceSuite]
 * when backed by the in-memory [PairedFacadeFactory] / [PairedSignalingChannels] harness.
 *
 * Two factories share a fixed room name and are wired via paired fakes so open()/join()
 * can proceed concurrently without a real WebRTC environment. The paired fake already
 * drives both roles — it is the same harness used by [WebRTCPeerLinkFactoryTest].
 *
 * Per ADR-001 §Real-loopback-first: a real RTCPeerConnection loopback is possible only
 * if the wasmJs test runner provides WebRTC. The existing paired-fake harness is the
 * correct CI path and is used here.
 *
 * **The [ICE_CONNECTED] emissions in [newLoomPair] are load-bearing — do not delete them.** The
 * `reportsLiveCapability = true` flag selects the AWAITING branch of
 * [SeamConformanceSuite.wovenSeamCapabilityIsHonest], which blocks on
 * `capability.first { it.availability !is Unknown }`, and the ICE observer is the ONLY thing that
 * can satisfy it — there is no static availability seed ([WebRTCPeerLinkFactory]'s static report
 * supplies the ROLES only). [PairedFacadeFactory] starts from a `null` ICE state, so an unseeded
 * seam publishes `Unknown` forever: the await would never complete and the test would die on
 * `runTest`'s wall-clock backstop. [WebRTCPeerLinkCapabilityTest] pins that unseeded-floor
 * behaviour directly, so the claim this comment rests on is asserted rather than merely
 * asserted-about.
 */
class WebRTCConformanceTest : SeamConformanceSuite() {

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
        // availability, and the suite's reportsLiveCapability branch AWAITS one. Delete these and
        // the suite hangs to timeout.
        hostFacFactory.emitIceConnectionState(ICE_CONNECTED)
        joinerFacFactory.emitIceConnectionState(ICE_CONNECTED)
        val host = WebRTCPeerLinkFactory(
            signaling = hostSig,
            room = room,
            iceConfig = IceConfig.NoServers,
            facadeFactory = hostFacFactory,
        )
        val joiner = WebRTCPeerLinkFactory(
            signaling = joinerSig,
            room = room,
            iceConfig = IceConfig.NoServers,
            facadeFactory = joinerFacFactory,
        )
        return meeting(host) to meeting(joiner)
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
     * RTCDataChannel is DTLS-encrypted; meshDelivery is vacuously true (a strictly
     * 2-peer PeerLink, no third peer to relay to — Task 1.8 / #1408 meshEvidence:
     * 2-peer vacuity).
     *
     * `supportsSendTo = true` (#1409): the resolved remote `PeerId` is reconciled into
     * the roster once the ID-exchange completes, and `sendTo` awaits that resolution,
     * so `sendTo(actualPeerId)` delivers to the named peer.
     *
     * `reportsLiveCapability = true` (#1544): [WebRTCPeerLink] drives its
     * [us.tractat.kuilt.core.Seam.capability] from the peer connection's ICE connection state,
     * whose browser binding is a real `oniceconnectionstatechange` observer in `BrowserRtcFacade` —
     * so this fabric is off the [us.tractat.kuilt.core.FabricAvailability.Unknown] floor. What this
     * harness proves is the seam's *reaction* to a signal; that a real `RTCPeerConnection` actually
     * *emits* one is provable only against real ICE.
     *
     * `collapsesPeersOnTear = true` (#1853): **both** tear paths collapse the roster to `{ selfId }`
     * *before* latching [us.tractat.kuilt.core.SeamState.Torn] — the remote data-channel close and
     * the local [us.tractat.kuilt.core.Seam.close] share one teardown. Until #1853 only the remote
     * path did, so a locally-closed link reported its pre-close roster forever.
     */
    override fun capabilities(): SeamCapabilities = SeamCapabilities.FULL

    override fun capabilityGaps(): Map<String, String> = emptyMap()

    /**
     * Kill the data channel under both seams with no `close()` anywhere: [PairedFacadeFactory]
     * completes each side's remote-close signal, which is what a browser reports through
     * `RTCDataChannel.onclose` when the connection dies rather than when the application asks. Each
     * [us.tractat.kuilt.webrtc.internal.WebRTCPeerLink] then tears with
     * [us.tractat.kuilt.core.CloseReason.RemoteRequested] and completes `incoming` (#1442).
     *
     * The missing piece the issue named was exactly this: the paired fake's facade already
     * *observed* a remote close through `awaitDataChannelClose`, but the only thing that could fire
     * it was its own `close()` — the **local**-close path, which also closes the outbound spool and
     * would make this a `close()` obligation the suite already covers elsewhere.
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

    /** #2618: each end starts alone, and only the other's id frame adds it. */
    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath(
            "WebRTCPeerLink opens at { selfId } and Weaving. The far end's first data-channel frame carries its id, " +
                "and resolving that is the only thing that lists it. This harness waits for Woven, so a dead id " +
                "exchange shows as a hang and not as a named failure.",
        )

    /** The suite expects a pair that has met. A weave here returns as soon as the channel is open, a frame earlier. */
    private fun meeting(factory: WebRTCPeerLinkFactory): Loom = object : Loom by factory {
        override suspend fun weave(rendezvous: Rendezvous): Seam =
            factory.weave(rendezvous).also { seam -> seam.state.first { it is SeamState.Woven } }
    }
}
