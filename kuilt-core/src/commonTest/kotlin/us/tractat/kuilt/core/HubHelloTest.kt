@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

// not wire vectors: frames for a hub, whose bytes are vectors in the companion object and in HubRoomIdWireCompatTest

/**
 * The hub link's HELLO (protocol 16, #3954): `[00][01][capability bitset]`, both ways, once per link.
 *
 * Every wire byte a test sends or expects is hand-encoded, never this build's encoder, so a change to
 * the encoder cannot move both sides of an assertion at once. A raw link ([Hub.link]) is a client that
 * sends exactly the bytes a test hands it: an older peer, a later one, or a hostile one.
 *
 * Every arm that asserts the hub ignored a frame first waits for the hub to have read it
 * ([MuxServerLoom.framesReadForTest]), so a frame the hub never reached cannot pass as one it ignored.
 */
class HubHelloTest {

    private class Hub(private val scope: TestScope) {
        val dispatcher = requireNotNull(scope.coroutineContext[ContinuationInterceptor])
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(
            source = source,
            scope = scope.backgroundScope,
            selfId = SERVER,
            authorizer = RoomAuthorizer.AllowAll,
            dispatcher = dispatcher,
            random = Random(13L),
        )
        val table = scope.async { loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing))) }
        val lobby = scope.async { loom.weave(Rendezvous.New(Pattern(LOBBY))) }

        /** A client's raw link to this hub, its server end passed through [serverEnd] first. */
        suspend fun link(client: PeerId, seed: Long, serverEnd: (Connection) -> Connection = { it }): Seam {
            val (server, clientEnd) = connectionPair()
            source.offer(serverEnd(server))
            return hubMesh(LinkMemory(client), listOf(clientEnd), dispatcher, Random(seed))
        }

        /** Wait until the hub has read [n] frames, on every link together. */
        suspend fun read(n: Int) = within("the hub to read $n frames") { loom.framesReadForTest.first { it >= n } }
    }

    // ── An older peer ────────────────────────────────────────────────────────────────────────────

    /**
     * A peer on the 0.7.8 wire (protocol 9) sends no HELLO. It is admitted to a room hosted as the
     * link's id exactly as before, and the link carries it no control frame: its first two frames are
     * the room's. A room hosted as a chosen id refuses it, and the room it was admitted to stays live
     * on the same link: its next frame there arrives. A link close would end both.
     */
    @Test
    fun anOldPeerIsAdmittedAsBeforeAndToldNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val hub = Hub(this)
        val lobby = hub.lobby.await()
        val table = hub.table.await()
        val atLobby = async { lobby.incoming.take(2).toList() }
        val old = hub.link(ADA, seed = 1L)
        val atOld = async { old.incoming.take(2).toList() }

        old.broadcast(hex(LOBBY_FRAME_1))
        old.broadcast(hex(TABLE_FRAME_1))
        old.broadcast(hex(LOBBY_FRAME_2))
        hub.read(3)
        val lobbyGot = within("the lobby's two frames") { atLobby.await() }
        lobby.broadcast(byteArrayOf(7))
        lobby.broadcast(byteArrayOf(8))
        val oldGot = within("two frames at the old peer") { atOld.await() }

        assertAll(
            { assertEquals(setOf(SERVER, ADA), lobby.peers.value, "the link-id room admits it") },
            { assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2)), lobbyGot.map { it.toByteArray().toList() }) },
            { assertEquals(setOf(CHOSEN), table.peers.value, "the chosen-id room refuses it") },
            {
                assertEquals(
                    listOf("056c6f62627907", "056c6f62627908"),
                    oldGot.map { it.toByteArray().hex() },
                    "the link carries the room's frames and no control frame",
                )
            },
        )
    }

    // ── A client and a hub that never answers ────────────────────────────────────────────────────

    /**
     * A 16 client never waits for the hub's HELLO. Against a hub that never sends one, its first frame
     * goes out at once, and the room's id and frames are taken, with no virtual time elapsed.
     */
    @Test
    fun aClientIsNotKeptWaitingByAHubThatNeverAnswers() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, SERVER))
        val table = NamedMux(base, backgroundScope, HubLinkFraming).channel(TABLE)

        within("the first frame to go out") { table.broadcast(byteArrayOf(1)) }
        base.deliver(SERVER, hex(ROOM_ID_TABLE))
        base.deliver(SERVER, hex(TABLE_FRAME_5))
        val fromHub = within("the room's frame") { table.incoming.first() }

        assertAll(
            { assertEquals(0L, currentTime, "no virtual time elapsed") },
            { assertEquals(listOf(HELLO_16, "077461626c652d3701"), base.broadcasts.map { it.hex() }) },
            { assertEquals(CHOSEN, fromHub.sender, "the room's frame is credited to its id") },
        )
    }

    // ── A later peer, both directions ────────────────────────────────────────────────────────────

    /** A v17 client's HELLO: unknown bits, and two bytes this build does not read. */
    @Test
    fun aLaterClientsHelloIsAnsweredAndAdmitted() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        laterClientArm(hex("0001ffff07"))
    }

    /** A HELLO with a 64 KiB body, every bit set, bit 0 among them. */
    @Test
    fun aClientHelloWithA64KiBBodyIsAnsweredAndAdmitted() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        laterClientArm(byteArrayOf(0x00, 0x01) + ByteArray(64 * 1024) { 0xFF.toByte() })
    }

    private suspend fun TestScope.laterClientArm(hello: ByteArray) {
        val hub = Hub(this)
        val table = hub.table.await()
        val link = hub.link(ADA, seed = 2L)
        val atLink = async { link.incoming.take(2).toList() }

        link.broadcast(hello)
        link.broadcast(hex(TABLE_FRAME_1))
        within("the chosen-id room to admit it") { table.peers.first { ADA in it } }

        assertEquals(
            listOf(HELLO_16, ROOM_ID_TABLE),
            within("two frames at the client") { atLink.await() }.map { it.toByteArray().hex() },
            "the hub answers with its own HELLO, then tells the room's id",
        )
    }

    /**
     * A later hub's HELLO, with bits this build does not know, and two control types it does not know
     * (`0x7F`, and `0x81` with its high bit set). The 16 client skips all three and sends nothing back,
     * and the link and its room stay live: the room's id and its next frame are taken.
     */
    @Test
    fun aLaterHubsHelloAndUnknownTypesAreSkipped() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, SERVER))
        val table = NamedMux(base, backgroundScope, HubLinkFraming).channel(TABLE)
        table.broadcast(byteArrayOf(1))

        base.deliver(SERVER, hex("0001ffff07"))
        base.deliver(SERVER, hex("007faabb"))
        base.deliver(SERVER, hex("0081ccdd"))
        base.deliver(SERVER, hex(ROOM_ID_TABLE))
        base.deliver(SERVER, hex(TABLE_FRAME_5))
        val fromHub = within("the room's frame") { table.incoming.first() }
        runCurrent()
        val sentBeforeReply = base.broadcasts.size + base.directed.size
        table.broadcast(byteArrayOf(2))

        assertAll(
            { assertEquals(2, sentBeforeReply, "the HELLO and the first frame, nothing in reply") },
            { assertEquals(listOf<Byte>(5), fromHub.toByteArray().toList()) },
            { assertEquals(CHOSEN, fromHub.sender, "the room's id is taken after the unknown frames") },
            { assertEquals(SeamState.Woven, table.state.value, "the channel stays live") },
            { assertEquals(3, base.broadcasts.size, "and still sends") },
        )
    }

    // ── Ordering ─────────────────────────────────────────────────────────────────────────────────

    /**
     * The hub's HELLO is the first frame it sends a client, ahead of every room's id and every room
     * frame, while two channels send their first frames at once and both rooms broadcast as soon as
     * they admit the client. It is sent once.
     */
    @Test
    fun theHubsHelloIsTheFirstFrameItSendsAClient() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val hub = Hub(this)
        val table = hub.table.await()
        val lobby = hub.lobby.await()
        val tap = Tap(hub.link(ADA, seed = 3L))
        val mux = NamedMux(tap, backgroundScope, HubLinkFraming)
        val atTable = mux.channel(TABLE)
        val atLobby = mux.channel(LOBBY)

        launch { table.peers.first { ADA in it }; table.broadcast(byteArrayOf(3)) }
        launch { lobby.peers.first { ADA in it }; lobby.broadcast(byteArrayOf(4)) }
        launch { atTable.broadcast(byteArrayOf(1)) }
        launch { atLobby.broadcast(byteArrayOf(2)) }
        val seen = within("five frames at the client") { tap.seen.first { it.size >= 5 } }

        assertAll(
            { assertEquals(HELLO_16, seen.first(), "the HELLO is first, got $seen") },
            { assertEquals(1, seen.count { it == HELLO_16 }, "and sent once") },
            { assertTrue(seen.indexOf(ROOM_ID_TABLE) < seen.indexOf("077461626c652d3703"), "the table's id before its frame") },
            { assertTrue(seen.indexOf(ROOM_ID_LOBBY) < seen.indexOf("056c6f62627904"), "the lobby's id before its frame") },
            { assertEquals(5, seen.size, "the HELLO, two ids and two room frames, got $seen") },
        )
    }

    // ── Hostile input ────────────────────────────────────────────────────────────────────────────

    /** A HELLO after a room frame is ignored: no answer, and the chosen-id room still refuses. */
    @Test
    fun aHelloAfterARoomFrameIsIgnored() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcome = hostileArm(LOBBY_FRAME_1, HELLO_16, TABLE_FRAME_1)
        assertAll(
            { assertEquals(emptyList(), outcome.controls, "the hub sent nothing ahead of the lobby's frame") },
            { assertEquals(setOf(CHOSEN), outcome.tablePeers, "the chosen-id room refuses it") },
        )
    }

    /** A second HELLO claiming nothing does not undo the first. */
    @Test
    fun aSecondHelloClaimingLessChangesNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcome = hostileArm(HELLO_16, HELLO_EMPTY, TABLE_FRAME_1, LOBBY_FRAME_1)
        assertAll(
            { assertEquals(listOf(HELLO_16, ROOM_ID_TABLE, ROOM_ID_LOBBY), outcome.controls, "one answer") },
            { assertEquals(setOf(CHOSEN, ADA), outcome.tablePeers, "the chosen-id room admits it") },
        )
    }

    /** A second HELLO claiming more does not undo the first. */
    @Test
    fun aSecondHelloClaimingMoreChangesNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcome = hostileArm(HELLO_EMPTY, HELLO_16, TABLE_FRAME_1, LOBBY_FRAME_1)
        assertAll(
            { assertEquals(listOf(HELLO_16), outcome.controls, "one answer, and no room's id") },
            { assertEquals(setOf(CHOSEN), outcome.tablePeers, "the chosen-id room refuses it") },
        )
    }

    /** An empty HELLO claims nothing: it is answered, and the client is treated as one older than 16. */
    @Test
    fun anEmptyHelloIsTreatedAsAnOlderClient() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcome = hostileArm(HELLO_EMPTY, TABLE_FRAME_1, LOBBY_FRAME_1)
        assertAll(
            { assertEquals(listOf(HELLO_16), outcome.controls, "answered, and told no room's id") },
            { assertEquals(setOf(CHOSEN), outcome.tablePeers, "the chosen-id room refuses it") },
        )
    }

    /** A truncated control frame, `00`, is skipped with no reply, and takes the HELLO's first place. */
    @Test
    fun aTruncatedControlFrameIsSkipped() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val outcome = hostileArm("00", HELLO_16, TABLE_FRAME_1)
        assertAll(
            { assertEquals(emptyList(), outcome.controls, "no reply to either") },
            { assertEquals(setOf(CHOSEN), outcome.tablePeers, "the HELLO came second, so the chosen-id room refuses it") },
        )
    }

    private class Outcome(val controls: List<String>, val tablePeers: Set<PeerId>)

    /**
     * Send [frames] on a raw link, wait for the hub to read them all and for the lobby to admit the
     * link, then have the lobby broadcast. [Outcome.controls] is every frame the link carried ahead of
     * that broadcast.
     */
    private suspend fun TestScope.hostileArm(vararg frames: String): Outcome {
        val hub = Hub(this)
        val table = hub.table.await()
        val lobby = hub.lobby.await()
        val link = hub.link(ADA, seed = 4L)
        val seen = mutableListOf<String>()
        val untilARoomFrame = async {
            link.incoming.first { frame ->
                seen += frame.toByteArray().hex()
                !HubControl.isControl(frame)
            }
        }

        val toSend = if (LOBBY_FRAME_1 in frames) frames.toList() else frames.toList() + LOBBY_FRAME_1
        toSend.forEach { link.broadcast(hex(it)) }
        hub.read(toSend.size)
        within("the lobby to admit it") { lobby.peers.first { ADA in it } }
        lobby.broadcast(byteArrayOf(9))
        within("the lobby's frame at the link") { untilARoomFrame.await() }

        return Outcome(controls = seen.dropLast(1), tablePeers = table.peers.value)
    }

    // ── A link tearing as the hub answers ────────────────────────────────────────────────────────

    /**
     * The link fails as the hub writes its HELLO answer. The read loop survives it, with no uncaught
     * exception (which `runTest` would report, and which on Kotlin/Native ends the process), and the
     * loom goes on accepting: a second client is answered and admitted.
     */
    @Test
    fun aLinkTearingAsTheHubAnswersLeavesTheLoomAccepting() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val hub = Hub(this)
        val table = hub.table.await()
        var tore = 0
        val doomed = hub.link(ADA, seed = 5L) { server ->
            object : Connection by server {
                override suspend fun send(frame: ByteArray) {
                    // Behind the mesh's type byte and the piece's tag.
                    if (frame.size == 5 && frame.copyOfRange(2, 5).hex() == HELLO_16) {
                        tore++
                        server.close()
                        error("the link tore as the hub answered")
                    }
                    server.send(frame)
                }
            }
        }
        doomed.broadcast(hex(HELLO_16))
        hub.read(1)
        runCurrent()

        val next = hub.link(BOB, seed = 6L)
        val atNext = async { next.incoming.first() }
        next.broadcast(hex(HELLO_16))
        next.broadcast(hex(TABLE_FRAME_1))
        within("the chosen-id room to admit the second client") { table.peers.first { BOB in it } }
        val answer = within("the second client's answer") { atNext.await() }

        assertAll(
            { assertEquals(1, tore, "rig: the answer's send failed once") },
            { assertEquals(HELLO_16, answer.toByteArray().hex()) },
            { assertEquals(setOf(CHOSEN, BOB), table.peers.value) },
        )
    }

    // ── The client's HELLO sent twice ────────────────────────────────────────────────────────────

    /**
     * A first send cancelled after its HELLO left but before the mux marked it sent: the next send
     * puts the HELLO out again. The hub reads two HELLOs, ignores the second, answers once, and
     * admits the client to the chosen-id room as the first HELLO said it may.
     */
    @Test
    fun aHelloSentAgainAfterACancelChangesNothingAtTheHub() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val hub = Hub(this)
        val table = hub.table.await()
        val link = StallFirstBroadcast(Tap(hub.link(ADA, seed = 7L)))
        val channel = NamedMux(link, backgroundScope, HubLinkFraming).channel(TABLE)

        val first = launch { channel.broadcast(byteArrayOf(1)) }
        runCurrent()
        val stalled = link.stalled
        first.cancel()
        first.join()
        channel.broadcast(byteArrayOf(2))
        hub.read(3)
        within("the chosen-id room to admit it") { table.peers.first { ADA in it } }
        val seen = within("the hub's answer and the room's id") { link.tap.seen.first { it.size >= 2 } }

        assertAll(
            { assertTrue(stalled, "rig: the first HELLO left and its send stalled") },
            { assertEquals(listOf(HELLO_16, HELLO_16, "077461626c652d3702"), link.sent, "the hub read two HELLOs") },
            { assertEquals(listOf(HELLO_16, ROOM_ID_TABLE), seen, "one answer, then the room's id") },
            { assertEquals(setOf(CHOSEN, ADA), table.peers.value) },
        )
    }

    /** Records, in order, every frame [base] delivers, before the one collector of [incoming] sees it. */
    private class Tap(private val base: Seam) : Seam by base {
        val seen = MutableStateFlow(listOf<String>())
        override val incoming: Flow<Swatch> = base.incoming.onEach { frame -> seen.update { it + frame.toByteArray().hex() } }
    }

    /** Passes its first broadcast to the link, then never returns from it; later ones pass as usual. */
    private class StallFirstBroadcast(val tap: Tap) : Seam by tap {
        val sent = mutableListOf<String>()
        var stalled = false
            private set

        override suspend fun broadcast(payload: ByteArray) {
            sent += payload.hex()
            tap.broadcast(payload)
            if (!stalled) {
                stalled = true
                awaitCancellation()
            }
        }
    }

    private companion object {
        val WAIT = 5.seconds
        val SERVER = PeerId("server")
        val CHOSEN = PeerId("kp-room-7")
        val ADA = PeerId("ada")
        val BOB = PeerId("bob")
        const val TABLE = "table-7"
        const val LOBBY = "lobby"

        // wire vectors: the frames of a hub and a client
        /** `00 01 01`: the empty name, type 1, bit 0. Both ends' HELLO at 16. */
        const val HELLO_16 = "000101"

        /** `00 01`: a HELLO that claims nothing. */
        const val HELLO_EMPTY = "0001"

        /** `ROOM_ID` naming `table-7` as `kp-room-7`: `00 02 [7]["table-7"] [00 00 00 09]["kp-room-7"]`. */
        const val ROOM_ID_TABLE = "0002" + "07" + "7461626c652d37" + "00000009" + "6b702d726f6f6d2d37"

        /** `ROOM_ID` naming `lobby` as `server`. */
        const val ROOM_ID_LOBBY = "0002" + "05" + "6c6f626279" + "00000006" + "736572766572"

        const val TABLE_FRAME_1 = "077461626c652d3701"
        const val TABLE_FRAME_5 = "077461626c652d3705"
        const val LOBBY_FRAME_1 = "056c6f62627901"
        const val LOBBY_FRAME_2 = "056c6f62627902"
        // not wire vectors: frames for a hub, whose bytes are vectors in the companion object and in HubRoomIdWireCompatTest

        fun hex(s: String): ByteArray = ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

        fun ByteArray.hex(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

        suspend fun <T> within(what: String, block: suspend () -> T): T =
            withTimeoutOrNull(WAIT) { block() } ?: fail("waited $WAIT of virtual time for $what")
    }
}
