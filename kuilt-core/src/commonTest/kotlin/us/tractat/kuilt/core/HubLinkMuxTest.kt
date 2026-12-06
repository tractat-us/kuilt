@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * What a client's mux takes from a hub link's control frames (protocol 16, #3954), and what a mesh's
 * mux does not.
 *
 * Only the mux a [MuxClientLoom] builds ([HubLinkFraming]) says it reads a room's id and takes a
 * peer's word for the id it presents as on a channel. A plain [NamedMux] does neither, so a peer on
 * a mesh cannot rename itself. And the hub-link mux checks a word against every roster the base
 * publishes after it, not only the one it arrived under.
 */
class HubLinkMuxTest {

    private fun TestScope.hubLinkMux(base: Seam) = NamedMux(base, backgroundScope, HubLinkFraming)

    /**
     * A hub link has exactly one far side, so a word is honoured only over a base with one. Over a
     * base with several, a mesh, Mallory's word for the lobby is ignored, as is a HELLO, and the mux
     * answers neither. The control is the same word over a base whose one far side is Mallory.
     */
    @Test
    fun aWordOverABaseWithSeveralFarSidesIsIgnored() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val mesh = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, BOB, MALLORY))
        val lobby = hubLinkMux(mesh).channel(LOBBY)
        val link = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, MALLORY))
        val control = hubLinkMux(link).channel(LOBBY)

        listOf(mesh, link).forEach { base ->
            base.deliver(MALLORY, HELLO_16.toByteArray())
            base.deliver(MALLORY, HubControl.encode(HubControl.RoomId(LOBBY, CHOSEN)))
            base.deliver(MALLORY, NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(2)))
        }
        val atLobby = within("Mallory's frame over the mesh") { lobby.incoming.first() }
        val atControl = within("Mallory's frame over the link") { control.incoming.first() }

        assertAll(
            { assertEquals(MALLORY, atLobby.sender, "over a mesh the frame stays Mallory's") },
            { assertEquals(setOf(ADA, BOB, MALLORY), lobby.peers.value, "and the roster names her") },
            { assertEquals(0, mesh.broadcasts.size + mesh.directed.size, "nothing is sent back over the mesh") },
            { assertEquals(CHOSEN, atControl.sender, "control: over one far side the word is taken") },
            { assertEquals(setOf(ADA, CHOSEN), control.peers.value) },
        )
    }

    /**
     * The far side may present as an id it chooses, as it may dial as one, but not as this end's.
     * The lobby is the control: the same far side presenting as a fresh id there is taken.
     */
    @Test
    fun theFarSideCannotPresentAsThisEndsId() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, HUB))
        val mux = hubLinkMux(base)
        val table = mux.channel(TABLE)
        val lobby = mux.channel(LOBBY)

        base.deliver(HUB, HubControl.encode(HubControl.RoomId(TABLE, ADA)))
        base.deliver(HUB, NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1)))
        base.deliver(HUB, HubControl.encode(HubControl.RoomId(LOBBY, CHOSEN)))
        base.deliver(HUB, NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(2)))
        val atTable = within("the hub's table frame") { table.incoming.first() }
        val atLobby = within("the hub's lobby frame") { lobby.incoming.first() }

        assertAll(
            { assertEquals(HUB, atTable.sender, "the table frame stays the hub's") },
            { assertEquals(setOf(ADA, HUB), table.peers.value) },
            { assertEquals(CHOSEN, atLobby.sender, "control: a fresh id is taken") },
            { assertEquals(setOf(ADA, CHOSEN), lobby.peers.value) },
        )
    }

    /**
     * A mesh's mux takes no peer's word for its id: Mallory names a fresh id for the lobby, which the
     * hub-link mux would take, and stays Mallory. Nor does it say anything on the base but its
     * channel's frame.
     */
    @Test
    fun aPlainMuxTakesNoPeersWordAndSaysNothingFirst() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, MALLORY))
        val lobby = NamedMux(base, backgroundScope).channel(LOBBY)

        base.deliver(MALLORY, HubControl.encode(HubControl.RoomId(LOBBY, CHOSEN)))
        base.deliver(MALLORY, NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(2)))
        val atLobby = within("Mallory's lobby frame") { lobby.incoming.first() }
        lobby.broadcast(byteArrayOf(3))

        assertAll(
            { assertEquals(MALLORY, atLobby.sender, "the frame stays Mallory's") },
            { assertEquals(setOf(ADA, MALLORY), lobby.peers.value, "the roster names Mallory") },
            {
                assertEquals(
                    listOf(NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(3)).toList()),
                    base.broadcasts.map { it.toList() },
                    "the base carries the channel's frame and nothing before it",
                )
            },
        )
    }

    /**
     * A word naming an id nobody holds is taken, and dropped when a peer with that id joins the base:
     * from then on the id is that peer's, in the roster and as a send target, and the peer that named
     * it is itself again. Checked once, on arrival, the word would hand the newcomer's traffic to it.
     * The newcomer gives the base a second far side, so the one-far-side rule is what drops it.
     */
    @Test
    fun aWordIsDroppedWhenItsIdJoinsTheBase() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, MALLORY))
        val lobby = hubLinkMux(base).channel(LOBBY)

        base.deliver(MALLORY, HubControl.encode(HubControl.RoomId(LOBBY, CHOSEN)))
        within("the lobby to list the word's id") { lobby.peers.first { CHOSEN in it } }
        val rigTook = lobby.peers.value == setOf(ADA, CHOSEN)
        base.addPeer(CHOSEN)
        within("the lobby to list both peers") { lobby.peers.first { MALLORY in it && CHOSEN in it } }
        base.deliver(MALLORY, NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(1)))
        val fromMallory = within("Mallory's frame") { lobby.incoming.first() }
        lobby.sendTo(CHOSEN, byteArrayOf(2))

        assertAll(
            { assertTrue(rigTook, "rig: the word was taken before the id joined") },
            { assertEquals(setOf(ADA, MALLORY, CHOSEN), lobby.peers.value, "both are listed under their own ids") },
            { assertEquals(MALLORY, fromMallory.sender, "Mallory's frame is Mallory's again") },
            { assertEquals(listOf(CHOSEN), base.directed.map { it.first }, "a send to the id reaches the peer that holds it") },
        )
    }

    /**
     * A word is dropped when the peer that said it leaves the base. When a peer of that base id comes
     * back, it is listed and credited under its own id until it says otherwise.
     */
    @Test
    fun aWordIsDroppedWhenItsPeerLeaves() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, MALLORY))
        val lobby = hubLinkMux(base).channel(LOBBY)

        base.deliver(MALLORY, HubControl.encode(HubControl.RoomId(LOBBY, CHOSEN)))
        within("the lobby to list the word's id") { lobby.peers.first { CHOSEN in it } }
        base.removePeer(MALLORY)
        within("the lobby to drop the word's id") { lobby.peers.first { CHOSEN !in it } }
        base.addPeer(MALLORY)
        within("the lobby to list Mallory again") { lobby.peers.first { MALLORY in it } }
        base.deliver(MALLORY, NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(1)))
        val fromMallory = within("Mallory's frame") { lobby.incoming.first() }

        assertAll(
            { assertEquals(setOf(ADA, MALLORY), lobby.peers.value, "Mallory is listed under her own id") },
            { assertEquals(MALLORY, fromMallory.sender, "and credited under it") },
        )
    }

    // ── A word carried onto a fresh base (#4179) ────────────────────────────────

    /**
     * The lobby's view over [HUB] after the hub said the lobby presents as [CHOSEN], and its base then
     * torn: the shape a [MuxClientLoom] generation is in when the next weave resumes from it.
     */
    private suspend fun TestScope.tornGenerationThatHeard(word: PeerId): NamedMux {
        val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, HUB))
        val mux = hubLinkMux(base)
        val lobby = mux.channel(LOBBY)
        base.deliver(HUB, HubControl.encode(HubControl.RoomId(LOBBY, word)))
        within("the lobby to list the word's id") { lobby.peers.first { word in it } }
        base.tear()
        within("the torn lobby to collapse") { lobby.peers.first { it == setOf(ADA) } }
        return mux
    }

    /**
     * A base can publish its far side after it is woven, so a carried word waits for one rather than
     * being dropped for the empty roster. Once the hub shows, it is listed as the word's id.
     */
    @Test
    fun aCarriedWordWaitsForTheFreshBasesFarSide() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val previous = tornGenerationThatHeard(CHOSEN)
        val fresh = FakeSeam(selfId = ADA, initialPeers = setOf(ADA))
        val lobby = hubLinkMux(fresh).resumedChannel(LOBBY, previous)
        runCurrent()
        val beforeTheHub = lobby.peers.value
        fresh.addPeer(HUB)
        within("the resumed lobby to list the word's id") { lobby.peers.first { CHOSEN in it } }

        assertAll(
            { assertEquals(setOf(ADA), beforeTheHub, "rig: the fresh base had no far side yet") },
            { assertEquals(setOf(ADA, CHOSEN), lobby.peers.value, "the hub is listed as the carried id") },
        )
    }

    /**
     * A carried word is dropped over a fresh base with two far sides, and for good: a third
     * generation resumed from that one, over a base whose one far side is the hub again, carries
     * nothing. The control is the same third generation resumed from the first, which does carry it.
     */
    @Test
    fun aCarriedWordIsDroppedForGoodOverABaseWithSeveralFarSides() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val first = tornGenerationThatHeard(CHOSEN)
            val meshBase = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, HUB, MALLORY))
            val mesh = hubLinkMux(meshBase)
            val overMesh = mesh.resumedChannel(LOBBY, first)
            runCurrent()
            val listedOverMesh = overMesh.peers.value
            meshBase.tear()
            runCurrent()
            val fromMesh = hubLinkMux(FakeSeam(selfId = ADA, initialPeers = setOf(ADA, HUB))).resumedChannel(LOBBY, mesh)
            val fromFirst = hubLinkMux(FakeSeam(selfId = ADA, initialPeers = setOf(ADA, HUB))).resumedChannel(LOBBY, first)
            runCurrent()

            assertAll(
                { assertEquals(setOf(ADA, HUB, MALLORY), listedOverMesh, "over the mesh every far side is itself") },
                { assertEquals(setOf(ADA, HUB), fromMesh.peers.value, "a word the mesh dropped is not carried on") },
                { assertEquals(setOf(ADA, CHOSEN), fromFirst.peers.value, "control: the first generation's word is") },
            )
        }

    /** The preamble goes out once, ahead of the first channel frame, whichever channel sends first. */
    @Test
    fun theMuxSendsItsHelloOnceBeforeItsFirstFrame() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, BOB))
        val mux = hubLinkMux(base)

        mux.channel(TABLE).broadcast(byteArrayOf(1))
        mux.channel(LOBBY).broadcast(byteArrayOf(2))

        val sent = base.broadcasts.map { it.toList() }
        assertAll(
            { assertEquals(3, sent.size, "one preamble and two frames, got $sent") },
            { assertEquals(PREAMBLE, sent[0]) },
            { assertEquals(1, sent.count { it == PREAMBLE }, "the preamble is sent once") },
        )
    }

    /**
     * A second channel's first frame waits for the preamble another channel is still sending. The
     * base holds its first write, the preamble, on [GatedBase.gate], and records each write as it
     * completes; channel B sends while A is held there.
     */
    @Test
    fun aSecondChannelsBroadcastWaitsForThePreambleInFlight() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        concurrentFirstSends(sendFromA = { broadcast(byteArrayOf(1)) }, sendFromB = { broadcast(byteArrayOf(2)) })
    }

    /** As [aSecondChannelsBroadcastWaitsForThePreambleInFlight], with each channel's first send a [Seam.sendTo]. */
    @Test
    fun aSecondChannelsSendToWaitsForThePreambleInFlight() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        concurrentFirstSends(sendFromA = { sendTo(BOB, byteArrayOf(1)) }, sendFromB = { sendTo(BOB, byteArrayOf(2)) })
    }

    private suspend fun TestScope.concurrentFirstSends(
        sendFromA: suspend Seam.() -> Unit,
        sendFromB: suspend Seam.() -> Unit,
    ) {
        val base = GatedBase(FakeSeam(selfId = ADA, initialPeers = setOf(ADA, BOB)))
        val mux = hubLinkMux(base)
        val a = mux.channel(TABLE)
        val b = mux.channel(LOBBY)

        val sendA = launch { a.sendFromA() }
        runCurrent()
        val aHeldInPreamble = base.held && base.written.isEmpty()
        val sendB = launch { b.sendFromB() }
        runCurrent()
        val beforeGate = base.written.toList()
        val bWaiting = sendB.isActive
        base.gate.complete(Unit)
        sendA.join()
        sendB.join()
        val written = base.written.toList()

        assertAll(
            { assertTrue(aHeldInPreamble, "rig: A's preamble was held on the base") },
            { assertTrue(bWaiting, "B's send waited while A's preamble was held") },
            { assertEquals(emptyList(), beforeGate, "nothing of B's reached the base before the preamble") },
            { assertEquals(PREAMBLE, written.firstOrNull(), "the preamble is the base's first write, got $written") },
            { assertEquals(1, written.count { it == PREAMBLE }, "the preamble is written once, got $written") },
            { assertEquals(3, written.size, "the preamble and both frames, got $written") },
        )
    }

    /**
     * A base that holds its first write on [gate] and records each write once it completes, by
     * [broadcast] and [sendTo] alike, in one order.
     */
    private class GatedBase(private val fake: FakeSeam) : Seam by fake {
        val gate = CompletableDeferred<Unit>()
        val written = mutableListOf<List<Byte>>()
        var held = false
            private set
        private var calls = 0

        private suspend fun write(payload: ByteArray) {
            if (calls++ == 0) {
                held = true
                gate.await()
            }
            written += payload.toList()
        }

        override suspend fun broadcast(payload: ByteArray) {
            write(payload)
            fake.broadcast(payload)
        }

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            write(payload)
            fake.sendTo(peer, payload)
        }
    }

    private suspend fun <T> within(what: String, block: suspend () -> T): T =
        withTimeoutOrNull(WAIT) { block() } ?: fail("waited $WAIT of virtual time for $what")

    private companion object {
        val WAIT = 5.seconds
        /** A 16 client's HELLO, hand-encoded: `00 01 01`, the empty name, type 1, bit 0. */
        val HELLO_16: List<Byte> = listOf(0x00, 0x01, 0x01)
        val PREAMBLE: List<Byte> = HELLO_16
        val HUB = PeerId("server")
        val CHOSEN = PeerId("kp-room-7")
        val ADA = PeerId("ada")
        val BOB = PeerId("bob")
        val MALLORY = PeerId("mallory")
        const val TABLE = "table-7"
        const val LOBBY = "lobby"
    }
}
