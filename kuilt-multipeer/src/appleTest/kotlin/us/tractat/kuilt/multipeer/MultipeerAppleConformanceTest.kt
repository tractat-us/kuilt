package us.tractat.kuilt.multipeer

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KLoggingEventBuilder
import io.github.oshai.kotlinlogging.Level
import io.github.oshai.kotlinlogging.Marker
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import platform.MultipeerConnectivity.MCPeerID
import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.SeamCapabilities
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.multipeer.internal.MCSessionLink
import us.tractat.kuilt.multipeer.internal.MultipeerPeerId
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Verifies the Apple `MCSessionLink` satisfies the shared [SeamConformanceSuite].
 *
 * ## Why this harness exists (#2441)
 *
 * `MultipeerConformanceTest` is a `jvmTest`, so it resolves the `jvmMain` `BridgePeerLink` and has
 * never touched the link that actually ships to iPhones. Everything holding `MCSessionLink` to the
 * seam contract was inspection plus two single-behaviour `appleTest`s
 * (`MCSessionLinkTearCollapseTest`, `MultipeerPeerLinkFactoryTerminalDropTest`, #2430/#2435).
 * `docs/seam-harness-coverage.md` recorded it as "the real Apple transport is unharnessed"; this
 * is the first conformance coverage it has had.
 *
 * The first run found two obligations it fails, and both are the same story: a hardening fix that
 * landed on the JVM half of this fabric and never crossed to the Apple half, because no harness
 * could see it (see [capabilities] and the self-dial note below).
 *
 * ## Shape of the harness
 *
 * **Role-split: two distinct Looms.** MultipeerConnectivity is architecturally role-split — one
 * device advertises and auto-accepts, another browses and invites — and one `MCSession` is one
 * device's view, so an in-process `loom to loom` would have to hand back the same link twice and
 * could not model a second peer at all. Each Loom here mints its own `MCPeerID` and its own
 * `MCSessionLink`, wired to the other through one [FakeMCSessionBus]. This mirrors
 * `MultipeerConformanceTest`'s two-factory shape, one layer lower: the JVM harness fakes the JNA
 * boundary, this one fakes the `MCSession` itself, which is the only injection point `appleMain`
 * has.
 *
 * The joiner's weave awaits the host's, then completes the virtual handshake — so the ordering
 * does not depend on how [SeamConformanceSuite.connectedPair]'s two `async` bodies interleave.
 *
 * ## Honest limit
 *
 * [FakeMCSessionBus] calls the link's delegate **inline**, where real MC fires it on the
 * framework's private queue. So this proves the link's logic, not its behaviour under a genuinely
 * concurrent delegate — the same limit the JVM delivering fake has, and the price of running
 * under `runTest`'s virtual clock at all.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)
class MultipeerAppleConformanceTest : SeamConformanceSuite() {

    /** Retained so [injectMidSessionDeath] can drop the transport under a live pair. */
    private var pair: MCSessionLinkLoomPair? = null

    override fun newLoomPair(): Pair<Loom, Loom> =
        MCSessionLinkLoomPair(testScope = null).let { it.hostLoom to it.joinerLoom }

    override fun newLoomPair(testScope: TestScope): Pair<Loom, Loom> =
        MCSessionLinkLoomPair(testScope).also { pair = it }.let { it.hostLoom to it.joinerLoom }

    /**
     * `securesTransport = false`: a **harness** declaration, not a fabric one. Real MC sessions are
     * built `MCEncryptionRequired` and the production link inherits that, but this suite runs over
     * [FakeMCSessionBus], which is an in-process route with nothing on a wire — and the flag's own
     * KDoc says the only thing that can hold a fabric to it is a harness running the suite over a
     * genuinely encrypted link, so the whole suite passing *is* the evidence. It cannot be here.
     * (Precedent: `NwConformanceTest` declares `false` for a fabric whose real transport is
     * TLS-PSK, because the radio under its harness is a plaintext fake. The sibling
     * `MultipeerConformanceTest` declares `true` over an equally plaintext JVM fake; that predates
     * #2304's tightening of what this flag means and is worth revisiting.)
     *
     * `reportsLiveCapability = false`: `MCSessionLink` overrides no
     * [us.tractat.kuilt.core.Seam.capability], so it sits on the honest
     * [us.tractat.kuilt.core.FabricAvailability.Unknown] floor (#1712/#1542).
     *
     * `throwsOnSendToTorn` is **not** declared here any more: #2444 gave `MCSessionLink` the
     * `check(state !is Torn)` guard `BridgePeerLink` has carried since #1390, so the link now
     * satisfies the obligation and inherits `SeamCapabilities.FULL`'s `true`. Note what this arm of
     * the suite can and cannot see on this fabric: `PeerNotConnected` **is** an
     * `IllegalStateException`, so the obligation's `sendTo` assertion would be satisfied by the
     * pre-fix behaviour too. [MCSessionLinkTornSendTest] is what actually pins the addressed path,
     * by asserting the refusal is the torn guard rather than a missing-peer report, and by re-arming
     * the bus so a send would otherwise succeed.
     *
     * `meshDelivery = true` is the fabric's own topology — MC is a true N≤8 peer-to-peer mesh with
     * no relay hop, the same claim `MultipeerConformanceTest` makes. Evidence: the fabric's
     * topology, plus the fact that this bus is 2-endpoint, so the claim is **vacuous under this
     * harness** and rests on the fabric rather than on anything asserted here. A
     * `MeshConformanceSuite` subclass stays deprioritised while `:kuilt-nw` is slated to replace
     * this module (#1403).
     *
     * `collapsesPeersOnTear = true` is a real pass rather than an untested default: it is the
     * #1851 fix, and until now `MCSessionLinkTearCollapseTest` was the only thing asserting it.
     */
    override fun capabilities(): SeamCapabilities = SeamCapabilities.FULL.copy(
        securesTransport = false,
        reportsLiveCapability = false,
    )

    override fun capabilityGaps(): Map<String, String> = mapOf(
        "securesTransport" to CapabilityGaps.SECURES_TRANSPORT,
        "reportsLiveCapability" to CapabilityGaps.LIVE_CAPABILITY,
    )

    /** #2591: the joiner starts at `{ selfId }` and grows only through the join path. */
    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath(
            "the Apple session link's roster opens at { selfId } and grows only on MCSessionStateConnected, " +
            "so a joiner that mishandled that event reds. Honest weakness: the shared fake session bus fires " +
            "both ends' state callbacks, so this proves the joiner PROCESSES its event, not that a real " +
            "MultipeerConnectivity negotiation happened.",
        )

    /**
     * Kill the transport under both ends with no `close()` anywhere: the bus simply tells each link
     * its remote went `MCSessionStateNotConnected`, which is how a real `MCSession` dies when the
     * radio drops rather than when the application asks. Both links then reach their last-peer
     * self-drop path, latch [us.tractat.kuilt.core.SeamState.Torn] and complete `incoming` — the
     * remote-disconnect half of the `incoming`-completes-on-`Torn` contract, which no `appleTest`
     * covered before.
     */
    override suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean =
        pair?.bus?.dropTransport() ?: false

    /** Proven: this harness kills the transport under a live session, so no gap. */
    override fun midSessionDeathDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /**
     * Hand **each end** a connection whose remote identity is its own `MCPeerID` — the #1466
     * self-dial, now at both ends (#2601). Both run `MCSessionLink`, so the joiner arm pins that the
     * guard is reached on the joining device's path rather than that two guards agree.
     * [FakeMCSessionBus.injectSelfDial] both fires the `MCSessionStateConnected` callback and adds
     * the sighting to the session's `connectedPeers`, because on this fabric the delegate's roster
     * and the send targets are decoupled and only the second reaches the loopback.
     *
     * Declared as a gap until #2445: `MCSessionLink` had neither the `if (peerId == selfId) return`
     * that `BridgePeerLink` has carried since #1494, nor a self-filter on the `connectedPeers` the
     * send paths read, and this obligation reded on the live-self-loopback arm. Note what this arm
     * of the suite can and cannot see: the roster assertion is **structurally blind** on this
     * fabric — the delegate republishes `registry.peers + selfId`, so `peers` is identical whether
     * or not self was bound. [MCSessionLinkSelfDialTest] is what pins the delegate guard, via the
     * `state` a lone self-dialled link must not move.
     */
    override suspend fun injectSelfDial(host: Seam, joiner: Seam): Boolean = pair?.injectSelfDial() ?: false

    override suspend fun injectDuplicatePeerId(host: Seam, joiner: Seam): Boolean =
        pair?.injectIdentity(host, joiner, blank = false) ?: false

    override suspend fun injectBlankPeerId(host: Seam, joiner: Seam): Boolean =
        pair?.injectIdentity(host, joiner, blank = true) ?: false

    override fun duplicatePeerIdDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    override fun blankPeerIdDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /**
     * Multipeer does not honour a chosen [us.tractat.kuilt.core.Rendezvous.selfId]: a joiner invites
     * from the browser that discovered its host, and that browser carries the loom's own id. The
     * module is being removed rather than moved (#4187).
     */
    override fun chosenSelfIdGap(): String = CapabilityGaps.CHOSEN_SELF_ID

    /** Proven: this harness offers each end a connection to its own identity, so no gap. */
    override fun selfDialDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven
}

/**
 * A test-local [Loom] pair binding `MCSessionLink` to [SeamConformanceSuite] over one
 * [FakeMCSessionBus].
 *
 * [hostLoom] mints the host's `MCPeerID`, session and link; [joinerLoom] awaits that, mints its
 * own, and then completes the virtual MC handshake so both ends reach
 * [us.tractat.kuilt.core.SeamState.Woven] before the suite's `connectedPair` hands them to a test.
 *
 * The display names carry an identity suffix (`name#id`) because that is what a real
 * `MultipeerPeerLinkFactory` advertises — `MultipeerPeerId.decorate` bakes the peer's `selfId` into
 * the name before the `MCPeerID` exists, and the wire [us.tractat.kuilt.core.PeerId] is the part
 * after the last `#`. Using undecorated names here would test an identity shape production never
 * produces.
 *
 * @param testScope owns the links' delivery-drain dispatcher. `null` permits construction
 *   through the scope-free `newLoomPair()`; weaving requires a scope.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class)
internal class MCSessionLinkLoomPair(private val testScope: TestScope?) {

    val bus: FakeMCSessionBus = FakeMCSessionBus()
    private val refusals = IdentityRefusalLogger()

    private val hostPeer = MCPeerID(displayName = HOST)
    private val joinerPeer = MCPeerID(displayName = JOINER)

    /** Released once the host link exists, so the joiner's weave can complete the handshake. */
    private val hostWoven = CompletableDeferred<Unit>()

    val hostLoom: Loom = object : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam =
            link(hostPeer).also { hostWoven.complete(Unit) }
    }

    val joinerLoom: Loom = object : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam {
            hostWoven.await()
            return link(joinerPeer).also { bus.connect() }
        }
    }

    /**
     * Offer **each** endpoint a connection to its own identity; `false` unless both landed (#2601).
     *
     * The two calls are made unconditionally rather than `&&`-chained: short-circuiting would leave
     * the joiner undialled whenever the host's endpoint was missing, and the caller would still be
     * told `false`, so the only thing the chain could buy is a silently half-applied injection.
     */
    fun injectSelfDial(): Boolean {
        val onHost = bus.injectSelfDial(hostPeer)
        val onJoiner = bus.injectSelfDial(joinerPeer)
        return onHost && onJoiner
    }

    /** Count refusal events from the production branch, not offered callbacks or final roster size. */
    fun injectIdentity(host: Seam, joiner: Seam, blank: Boolean): Boolean {
        fun inject(local: MCPeerID, incumbent: MCPeerID, seam: Seam): Boolean {
            // A nonempty MC display name with a whitespace identity suffix reaches the blank guard.
            val newcomer = MCPeerID(displayName = if (blank) "newcomer# " else incumbent.displayName)
            assertNotEquals(incumbent, newcomer, "precondition: newcomer is a distinct device")
            val id = MultipeerPeerId.peerId(newcomer.displayName)
            if (blank) assertTrue(id.value.isBlank(), "precondition: announcement is blank")
            else assertEquals(MultipeerPeerId.peerId(incumbent.displayName), id)
            val roster = seam.peers.value
            assertTrue(MultipeerPeerId.peerId(incumbent.displayName) in roster)
            val event = if (blank) "mc.session.blank-id" else "mc.session.collision"
            val before = refusals.count(event, seam.selfId.value)
            return bus.injectIdentity(local, newcomer) {
                assertEquals(before + 1, refusals.count(event, seam.selfId.value),
                    "rig must observe an actual $event refusal")
                assertEquals(roster, seam.peers.value, "roster must remain unchanged before newcomer disconnect")
            }
        }
        val onHost = inject(hostPeer, joinerPeer, host)
        val onJoiner = inject(joinerPeer, hostPeer, joiner)
        return onHost && onJoiner
    }

    /**
     * Build one link over a bus endpoint and install its delegate, exactly as
     * `MultipeerPeerLinkFactory.openSession`/`joinSession` do with a real `MCSession`.
     *
     * The drain dispatcher is an [UnconfinedTestDispatcher] over the test scheduler: the link owns
     * its own `SupervisorJob` scope for the delegate→spool drain coroutine, and the production
     * default is `Dispatchers.Default`, which would run that drain off the virtual clock.
     */
    private fun link(peer: MCPeerID): MCSessionLink {
        val scope = requireNotNull(testScope) {
            "MCSessionLinkLoomPair.weave needs a TestScope — use newLoomPair(testScope)"
        }
        val session = bus.session(peer)
        val link = MCSessionLink(
            localPeerId = peer,
            session = session,
            dispatcher = UnconfinedTestDispatcher(scope.testScheduler),
            log = refusals,
        )
        session.delegate = link.delegate
        return link
    }

    private companion object {
        const val HOST = "conformance-host#aaaaaaaa"
        const val JOINER = "conformance-joiner#bbbbbbbb"
    }
}

/** Per-fixture logger: avoids global logging configuration and native logger initialization order. */
private class IdentityRefusalLogger : KLogger {
    override val name: String = "identity-refusal-rig"
    private val messages = mutableListOf<String>()

    override fun isLoggingEnabledFor(level: Level, marker: Marker?): Boolean = true

    override fun at(level: Level, marker: Marker?, block: KLoggingEventBuilder.() -> Unit) {
        KLoggingEventBuilder().apply(block).message?.let { messages += it }
    }

    fun count(event: String, localId: String): Int =
        messages.count { it.startsWith("$event localPeer=$localId ") }
}
