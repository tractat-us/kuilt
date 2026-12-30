package us.tractat.kuilt.conformance

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random

/**
 * Verifies the `RoomHubSeam` that `MuxServerLoom.host` returns satisfies the shared
 * [SeamConformanceSuite].
 *
 * ## Why this harness exists (#1871)
 *
 * `MuxServerLoom` **is** a [Loom] and `:kuilt-conformance` already wires it — for a *different*
 * suite ([MuxServerLoomFanoutIsolationTest]). What it never had was a [SeamConformanceSuite]
 * subclass, so the `RoomHubSeam` behind `host()` was never driven through the seam contract at
 * all. It shipped a `peers`-collapse bug (#1869) that #1859's blast-radius matrix reported as
 * fully covered, because the matrix enumerates *harnesses*, not *seams*. This binds the missing
 * one.
 *
 * ## Shape of the harness
 *
 * Role-split, because `MuxServerLoom` is server-only (`join` throws): `.first` is the server
 * loom whose `host(Pattern("host"))` returns the room hub under test; `.second` is a client
 * loom that dials a fresh in-memory connection, muxes the room's channel over it, and returns
 * that channel view.
 *
 * **The joiner announces itself.** A hub admits a connection on its *first frame* on that room's
 * channel (authorization then registration), so a client that merely connects is not yet a
 * member and the hub's roster would still be `{ selfId }`. The client loom therefore sends one
 * empty frame and awaits its own registration before returning, exactly as a real client does
 * and exactly as [RoomFanoutIsolationConformanceSuite] drives it. Waiting on the hub's observable
 * roster (rather than advancing virtual time) keeps `join()` deterministic.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MuxServerLoomConformanceTest : SeamConformanceSuite() {

    /** The current rig does not inject malformed announcements; these obligations remain unproven (#2561). */
    override fun duplicatePeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)

    override fun blankPeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)


    /** The joiner is a view of a mesh, which waits for its queue. A hub cannot ask its spokes. */
    override fun flushFixture(): FlushFixture = FlushFixture.HostUnsupported(CapabilityGaps.FLUSH)

    /** Retained so [injectMembershipDrain] can tear the client's transport out from under the hub. */
    private var pair: RoomHubLoomPair? = null

    override fun newLoomPair(): Pair<Loom, Loom> =
        RoomHubLoomPair(testScope = null).let { it.serverLoom to it.clientLoom }

    override fun newLoomPair(testScope: TestScope): Pair<Loom, Loom> =
        RoomHubLoomPair(testScope).also { pair = it }.let { it.serverLoom to it.clientLoom }

    /**
     * The joiner must route to the room the suite hosts, and a client picks its room by the
     * rendezvous **session name** — so this has to be `Pattern("host")`'s name, not the default
     * `"joiner"`.
     */
    override fun joinTag(): Tag = InMemoryTag(ROOM)

    /**
     * The joiner seam is one channel, and closing it sends nothing, so the hub is never told. The hub does notice when
     * the client's own link goes: [injectMembershipDrain] closes that one.
     */
    override fun peerLossDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap("https://github.com/tractat-us/kuilt/issues/2665")

    /**
     * One: [RoomHubLoomPair]'s client announces itself with `channel.broadcast(byteArrayOf())`
     * because a hub admits a connection on its **first frame** for a room. That empty frame is a
     * real delivery and it is sitting at the head of the hub's `incoming` before any test body
     * starts — so #2601's joiner→host delivery rows would otherwise read it as the joiner's payload
     * and red with `Got []` on a fabric doing exactly what it should.
     *
     * The count is self-checking in both directions ([joinHandshakeFramesAtHost]): raise it and the
     * rows eat the frame the test sent, lower it and they read the announce frame again.
     */
    override fun joinHandshakeFramesAtHost(): Int = 1

    /**
     * `null`: both ends of the link name a frame limit, so the hub and the joiner publish a budget and are held to it by
     * [payloadOfExactlyTheBudgetIsCarried] and [overBudgetAddressedSendIsRefusedNotLeaked]. Over a link with no
     * limit both pass without checking anything, and a hub that dropped an oversized frame in silence did (#4523).
     * The joiner is a mux channel view, whose refusal has to be in its own numbers (#2642).
     */
    override fun payloadBudgetGap(): String? = null

    /** #2591: the joiner starts at `{ selfId }` and grows only through the join path. */
    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath(
            "the mux hub's mesh Hello: the client seam's roster opens without the host and is grown by the " +
            "handshake the client itself performed over the shared in-memory room fabric.",
        )

    /**
     * Drain the client from the hub without tearing the hub: closing the client's **underlying
     * connection seam** (not the channel view) completes the server's per-connection read loop,
     * whose teardown deregisters the peer from every room it joined. The hub keeps every other
     * spoke and stays [us.tractat.kuilt.core.SeamState.Woven] — a hub cannot die of one link — so
     * this is a genuine membership drain rather than a transport tear.
     */
    override suspend fun injectMembershipDrain(host: Seam, joiner: Seam): Boolean {
        val base = pair?.clientBase ?: return false
        base.close()
        return true
    }

    /** Proven: this harness drains a peer without tearing the survivor, so no gap. */
    override fun membershipDrainDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /**
     * **Not a gap — the event is not constructible here (#2568).** A room hub does not die of one
     * link: killing the client's base seam deregisters that spoke and leaves the hub
     * [us.tractat.kuilt.core.SeamState.Woven] with every other spoke intact, which is precisely why
     * that same injection is this harness's [injectMembershipDrain] directly above. The obligation
     * needs *both* ends to latch `Torn`, and the survivor here structurally cannot — a fact about the
     * star's topology, so it is unaffected by what the joiner does.
     *
     * [midSessionDeathDeclarationIsHonest] refutes that claim's cheap failure mode rather than
     * believing it; [ObligationDeclaration] states what the arm still cannot detect.
     */
    /**
     * Depart the client by closing its **base seam**, not the `MuxClientLoom` channel this harness
     * hands back as the joiner — the stimulus [midSessionDeathDeclaration]'s reason actually names,
     * and the same one [injectMembershipDrain] performs.
     *
     * **Without this override the refutation is vacuous here, and that nearly shipped (#2568 review).**
     * A per-channel close is a local unsubscribe with **no wire representation**: since #2372 it does
     * latch the view's own `Torn` and collapse the view's own roster, but nothing leaves the machine,
     * so the base connection carries on and the hub deregisters nobody (#2665). The default
     * `joiner.close()` therefore departs nobody, the hub stays `Woven` because *nothing reached it*,
     * and the arm's no-tear conclusion would have been green by absence rather than by topology.
     * Closing the base seam is a real departure: the hub deregisters the spoke from every room it
     * joined.
     */
    override suspend fun departCounterpart(host: Seam, joiner: Seam): Boolean {
        val base = pair?.clientBase ?: return false
        base.close()
        return true
    }

    override fun midSessionDeathDeclaration(): ObligationDeclaration =
        ObligationDeclaration.NotApplicable.NotConstructible(
            "a room hub does not die of one link: killing the client's base seam deregisters that " +
                "spoke and leaves the hub Woven with every other spoke intact, so the survivor " +
                "cannot latch Torn. That same injection is this harness's membership drain, which " +
                "this harness proves. The claim is about the star's topology alone, so it holds " +
                "whatever the joiner does: the obligation needs BOTH ends to latch Torn and the " +
                "star's survivor never can. Stated that way deliberately - it used to also name " +
                "#2372 (the channel view not reaching Torn on its own close), and that half is now " +
                "fixed without the declaration needing to change",
        )

    private companion object {
        /** Must match the `Pattern` [SeamConformanceSuite.connectedPair] hosts with. */
        const val ROOM = "host"
    }
}

/**
 * A test-local [Loom] pair binding `MuxServerLoom`'s room hub to [SeamConformanceSuite].
 *
 * [serverLoom] is a `MuxServerLoom`; its `host(pattern)` returns the `RoomHubSeam` under test.
 * [clientLoom] connects one client over a fresh in-memory connection, dials it through a
 * `MuxClientLoom`, announces on the room's channel so the hub admits it, and returns that channel view.
 *
 * Wired by hand rather than by `InMemoryRoomFabric`, whose links name no frame limit.
 *
 * @param testScope owns the server's accept pump, per-connection read loops, and the client's mux
 *   collectors. `null` permits construction through the scope-free `newLoomPair()`; weaving
 *   requires a scope.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class RoomHubLoomPair(private val testScope: TestScope?) {

    private val source = InMemoryConnectionSource()
    private var server: Loom? = null

    /**
     * The hubs [serverLoom] wove, by room name, so the joiner waits on the very hub the suite hosted.
     * Hosting the name again would not do: a room hosted as a chosen id refuses a host as any other.
     */
    private val hosted = mutableMapOf<String, Seam>()

    /**
     * The client's raw multi-channel seam — the transport *under* the returned channel view.
     * Closing it is how the harness injects a membership drain; the channel view's own `close`
     * is per-channel and invisible to the server.
     */
    var clientBase: Seam? = null
        private set

    val serverLoom: Loom = object : Loom {
        override fun capability(): TransportCapability = server().capability()

        override suspend fun weave(rendezvous: Rendezvous): Seam =
            server().weave(rendezvous).also { hosted[rendezvousName(rendezvous)] = it }
    }

    val clientLoom: Loom = object : Loom {
        /** Its link is a mesh's, which paces as the hub's does. So the suite holds both ends to that, and to counting what arrives. */
        override fun capability(): TransportCapability = testCapability(features = LinkFeatures.of { FeatureSupport.Shared })

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            val scope = requireNotNull(testScope) {
                "RoomHubLoomPair.weave needs a TestScope — use newLoomPair(testScope)"
            }
            val name = rendezvousName(rendezvous)
            // The SAME RoomHubSeam the suite's own `host()` returned, the hub whose roster we wait on
            // below. A suite that never hosted it gets it from `host`, which is idempotent per name.
            val room = hosted[name] ?: server().host(Pattern(name))

            val clientId = rendezvous.selfId ?: CLIENT
            // A MuxClientLoom over this one link, as a real client of the hub is: its mux reads the
            // id a room hosted as a chosen id presents as, which a plain NamedMux does not.
            val link = object : Loom {
                override fun capability(): TransportCapability = testCapability()

                override suspend fun weave(rendezvous: Rendezvous): Seam =
                    dial(clientId, dispatcherOf(scope)).also { clientBase = it }
            }
            val channel = MuxClientLoom(link, rendezvous, scope.backgroundScope) { name }.weave(rendezvous)
            // A hub admits a connection on its FIRST frame for that room. Announce, then wait on
            // the hub's observable roster so `join()` returns a genuinely-admitted member.
            channel.broadcast(byteArrayOf())
            room.peers.first { clientId in it }
            return channel
        }
    }

    /** Both ends name a limit, and keep to it: a frame over it that gets there is an error. */
    private suspend fun dial(clientId: PeerId, dispatcher: ContinuationInterceptor): Seam {
        val (serverEnd, clientEnd) = connectionPair(maxFrameBytes = LINK_LIMIT, enforcesFrameCeiling = true)
        source.offer(serverEnd)
        return peerMesh(clientId, listOf(clientEnd), dispatcher, Random(99L))
    }

    private fun server(): Loom = server ?: run {
        val scope = requireNotNull(testScope) {
            "RoomHubLoomPair.weave needs a TestScope — use newLoomPair(testScope)"
        }
        MuxServerLoom(
            source = source,
            scope = scope.backgroundScope,
            selfId = PeerId("server"),
            authorizer = RoomAuthorizer.AllowAll,
            dispatcher = dispatcherOf(scope),
            random = Random(4242L),
        ).also { server = it }
    }

    private fun dispatcherOf(scope: TestScope): ContinuationInterceptor =
        requireNotNull(scope.coroutineContext[ContinuationInterceptor]) {
            "TestScope has no dispatcher (ContinuationInterceptor)"
        }

    private fun rendezvousName(rendezvous: Rendezvous): String = when (rendezvous) {
        is Rendezvous.New -> rendezvous.pattern.sessionName
        is Rendezvous.Existing -> rendezvous.tag.sessionName
    }

    private companion object {
        val CLIENT = PeerId("conformance-client")

        /** Above every frame the suite sends of its own choosing. */
        const val LINK_LIMIT = 4096
    }
}
