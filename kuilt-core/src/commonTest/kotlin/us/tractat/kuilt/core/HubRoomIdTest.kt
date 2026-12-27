@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A [MuxServerLoom] room hosted as a chosen id, and the clients it does and does not admit
 * (protocol 16, #3954). The wire's byte layouts are pinned in [HubRoomIdWireCompatTest]; what a hub
 * room tells one spoke, and when, in [HubRoomIdAdmissionTest]; what a client's mux takes from it, in
 * [HubLinkMuxTest].
 *
 * Every wait is bounded on the test's virtual clock ([within]), so a client that never takes the
 * room's id fails by the name of what it waited for rather than wedging to the backstop.
 */
class HubRoomIdTest {

    private class Hub(
        private val scope: TestScope,
        authorizer: RoomAuthorizer = RoomAuthorizer.AllowAll,
        selfId: PeerId = SERVER,
    ) {
        val dispatcher = requireNotNull(scope.coroutineContext[ContinuationInterceptor])
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(
            source = source,
            scope = scope.backgroundScope,
            selfId = selfId,
            authorizer = authorizer,
            dispatcher = dispatcher,
            random = Random(13L),
        )

        /** A client's raw link to this hub: no mux, so it sends exactly the bytes a test hands it. */
        suspend fun link(client: PeerId, seed: Long): Seam {
            val (serverEnd, clientEnd) = connectionPair()
            source.offer(serverEnd)
            return hubMesh(LinkMemory(client), listOf(clientEnd), dispatcher, Random(seed))
        }

        /** A 16 client's mux over its link: the one [MuxClientLoom] builds. */
        suspend fun client(client: PeerId, seed: Long): NamedMux =
            NamedMux(link(client, seed), scope.backgroundScope, HubLinkFraming)
    }

    /**
     * A [MuxClientLoom] as [ADA] whose every base weave dials a fresh link to the hub [dial] names
     * then, so [MuxClientLoom.closeBase] is the socket dropping and the next weave the reconnect.
     */
    private fun TestScope.resumableClient(dial: () -> Hub): MuxClientLoom {
        var seed = 20L
        val base = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = dial().link(ADA, seed++)
        }
        return MuxClientLoom(base, Rendezvous.New(Pattern("base")), backgroundScope) { rv ->
            when (rv) {
                is Rendezvous.New -> rv.pattern.sessionName
                is Rendezvous.Existing -> rv.tag.sessionName
            }
        }
    }

    // ── A base tear (#4179) ─────────────────────────────────────────────────────

    /**
     * A handle resumed over a fresh base still reaches a room hosted as a chosen id before the hub has
     * said the id again. The hub says it only in answer to a frame, and a resuming joiner sends its
     * first one to the room's id, so a resumed handle that forgot the id could send nothing at all.
     */
    @Test
    fun aResumedHandleReachesARoomHostedAsAChosenIdBeforeTheHubSaysItAgain() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val room = hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))
            val loom = resumableClient { hub }
            val handle = loom.join(InMemoryTag(TABLE))
            handle.broadcast(byteArrayOf(1))
            within("the room to admit the client") { room.peers.first { ADA in it } }
            within("the client to list the room's id") { handle.peers.first { CHOSEN in it } }

            loom.closeBase()
            within("the room to let the torn link go") { room.peers.first { ADA !in it } }
            val resumed = loom.join(InMemoryTag(TABLE))
            val listedOnResume = resumed.peers.value
            val atHub = async { room.incoming.first { it.toByteArray().contentEquals(byteArrayOf(2)) } }
            resumed.sendTo(CHOSEN, byteArrayOf(2))
            val fromClient = within("the resumed send to the room's id at the hub") { atHub.await() }
            val atClient = async { resumed.incoming.first() }
            room.broadcast(byteArrayOf(3))
            val fromHub = within("the room's broadcast at the resumed client") { atClient.await() }

            assertAll(
                { assertSame(handle, resumed, "rig: the resume heals the same handle") },
                { assertEquals(setOf(ADA, CHOSEN), listedOnResume, "the resumed handle lists the room's id before any frame") },
                { assertEquals(ADA, fromClient.sender, "a send to the room's id reaches the hub over the fresh link") },
                { assertEquals(CHOSEN, fromHub.sender, "the room's frame is credited to its id") },
            )
        }

    /**
     * The hub's next word replaces a carried id. Here the room was closed and hosted again as the
     * server's own id while the link was down, so the id the handle carried belongs to no room: the
     * re-hosted room says so ahead of admitting the client, and the handle lists the server again.
     */
    @Test
    fun theHubsNextWordReplacesACarriedRoomId() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val chosenRoom = hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))
            val loom = resumableClient { hub }
            val handle = loom.join(InMemoryTag(TABLE))
            handle.broadcast(byteArrayOf(1))
            within("the client to list the room's id") { handle.peers.first { CHOSEN in it } }

            loom.closeBase()
            chosenRoom.close()
            val ownRoom = hub.loom.weave(Rendezvous.New(Pattern(TABLE)))
            loom.join(InMemoryTag(TABLE))
            val carried = handle.peers.value
            handle.broadcast(byteArrayOf(2))
            within("the re-hosted room to admit the client") { ownRoom.peers.first { ADA in it } }
            within("the client to list the server again") { handle.peers.first { SERVER in it } }

            assertAll(
                { assertEquals(setOf(ADA, CHOSEN), carried, "rig: the handle carried the room's old id") },
                { assertEquals(setOf(ADA, SERVER), handle.peers.value, "the hub's word replaced it") },
            )
        }

    /**
     * A fresh base that reaches a hub of another id drops the carried id, and for good: it was said by
     * the old hub, and only the base peer that said a word can present as it. Over the other hub the
     * word could change nothing anyway, so what shows the drop is the next resume, back to the first
     * hub: the handle lists that hub as itself, carrying nothing from before the other hub, until the
     * room says its id again.
     */
    @Test
    fun aCarriedRoomIdIsDroppedForGoodWhenTheFreshBaseReachesAnotherHub() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val first = Hub(this)
            val second = Hub(this, selfId = OTHER_HUB)
            val room = first.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))
            var dials = 0
            val loom = resumableClient { if (dials++ == 1) second else first }
            val handle = loom.join(InMemoryTag(TABLE))
            handle.broadcast(byteArrayOf(1))
            within("the first room to admit the client") { room.peers.first { ADA in it } }
            within("the client to list the room's id") { handle.peers.first { CHOSEN in it } }

            loom.closeBase()
            loom.join(InMemoryTag(TABLE))
            val overTheOtherHub = handle.peers.value
            loom.closeBase()
            loom.join(InMemoryTag(TABLE))

            assertAll(
                { assertEquals(3, dials, "rig: the resumes dialled the other hub, then the first") },
                { assertEquals(setOf(ADA, OTHER_HUB), overTheOtherHub, "the other hub is listed as itself") },
                { assertEquals(setOf(ADA, SERVER), handle.peers.value, "back on the first hub, the id is not carried") },
            )
        }

    @Test
    fun aRoomHostedAsAChosenIdIsPresentedUnderItAtTheClient() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val room = hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))
            val client = hub.client(ADA, seed = 1L).channel(TABLE)

            client.broadcast(byteArrayOf(9))
            within("the room to admit the client") { room.peers.first { ADA in it } }
            within("the client to list the room's id") { client.peers.first { CHOSEN in it } }
            val atClient = async { client.incoming.first() }
            room.broadcast(byteArrayOf(1))
            val fromHub = within("the room's broadcast at the client") { atClient.await() }
            val atHub = async { room.incoming.first { it.toByteArray().contentEquals(byteArrayOf(2)) } }
            client.sendTo(CHOSEN, byteArrayOf(2))
            val fromClient = within("the client's send to the room's id at the hub") { atHub.await() }

            assertAll(
                { assertEquals(CHOSEN, room.selfId, "the hub presents the id its rendezvous chose") },
                { assertEquals(setOf(ADA, CHOSEN), client.peers.value, "the client lists the room's id, not the server's") },
                { assertEquals(CHOSEN, fromHub.sender, "the client credits the hub's broadcast to the room's id") },
                { assertEquals(ADA, fromClient.sender, "a send to the room's id reaches the hub, from the client") },
            )
        }

    /**
     * A client that never says it reads a room's id is refused by a room hosted as a chosen id: a raw
     * link, as no client older than 16 can say it, and a plain [NamedMux], the mux of a mesh, which
     * does not. The same links join a room hosted as the server's own id, so the refusal is the
     * chosen id's and not a dead link's.
     */
    @Test
    fun aClientThatCannotReadARoomsIdIsRefusedOnlyByARoomHostedAsOne() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val chosenRoom = hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))
            val ownRoom = hub.loom.weave(Rendezvous.New(Pattern(LOBBY)))
            val legacy = hub.link(ADA, seed = 2L)
            val plain = NamedMux(hub.link(BOB, seed = 5L), backgroundScope)

            legacy.broadcast(NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1)))
            legacy.broadcast(NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(1)))
            plain.channel(TABLE).broadcast(byteArrayOf(1))
            plain.channel(LOBBY).broadcast(byteArrayOf(1))
            within("the server's own room to admit both") { ownRoom.peers.first { ADA in it && BOB in it } }

            assertAll(
                { assertEquals(setOf(SERVER, ADA, BOB), ownRoom.peers.value, "the server's own room admits both, as before 16") },
                { assertEquals(setOf(CHOSEN), chosenRoom.peers.value, "the chosen-id room refuses both") },
            )
        }

    /**
     * An old client refused by a room hosted as a chosen id is sent that id's refusal on the room's
     * channel, once, while the same link joins a room hosted as the server's own id and stays up. The
     * link sends on the chosen room twice, so a second refusal would show; every frame the link
     * receives up to the own room's broadcast is read, so a refusal on another channel would too.
     */
    @Test
    fun anOldClientIsSentTheRefusalOnTheRoomsChannelOnceAndKeepsItsOtherRooms() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val chosenRoom = hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.Refuse(REFUSAL))))
            val ownRoom = hub.loom.weave(Rendezvous.New(Pattern(LOBBY)))
            val legacy = hub.link(ADA, seed = 7L)
            val received = async { legacy.incoming.takeUntilRoomFrame(LOBBY) }

            repeat(2) { legacy.broadcast(NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1))) }
            legacy.broadcast(NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(1)))
            within("the server's own room to admit it") { ownRoom.peers.first { ADA in it } }
            ownRoom.broadcast(byteArrayOf(2))
            val frames = within("the own room's frame at the client") { received.await() }

            assertAll(
                {
                    assertEquals(
                        listOf(
                            NamedFrame.encode(TABLE.encodeToByteArray(), REFUSAL).toList(),
                            NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(2)).toList(),
                        ),
                        frames,
                        "one refusal, on the chosen room's channel, then the own room's frame",
                    )
                },
                { assertEquals(setOf(CHOSEN), chosenRoom.peers.value, "the chosen-id room refused it") },
                { assertEquals(SeamState.Woven, legacy.state.value, "the link is not closed") },
            )
        }

    /**
     * A room's chosen id is told only to a client its authorizer admits. The client here says it
     * reads room ids, is refused by the chosen-id room's authorizer, then joins the server's own
     * room. Every frame its link carries up to the own room's first is read: the own room's id is
     * among them, and the refused room's is not.
     */
    @Test
    fun aRoomsIdIsNotToldToAClientItsAuthorizerRefuses() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this, authorizer = { _, room -> room != TABLE })
            val chosenRoom = hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))
            val ownRoom = hub.loom.weave(Rendezvous.New(Pattern(LOBBY)))
            val link = hub.link(ADA, seed = 4L)

            link.broadcast(HELLO_16)
            link.broadcast(NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1)))
            link.broadcast(NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(1)))
            within("the server's own room to admit it") { ownRoom.peers.first { ADA in it } }
            val words = async { controlWordsUntilARoomFrame(link) }
            ownRoom.broadcast(byteArrayOf(2))
            val told = within("the own room's frame at the client") { words.await() }

            assertAll(
                { assertEquals(setOf(CHOSEN), chosenRoom.peers.value, "the authorizer refused it") },
                { assertEquals(listOf(HubControl.RoomId(LOBBY, SERVER)), told, "only the room it joined told it an id") },
            )
        }

    /** A client that does not read room ids is told nothing by a room hosted as the server's own id. */
    @Test
    fun aRoomHostedAsTheServersOwnIdSendsALegacyClientNoControlFrame() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val room = hub.loom.weave(Rendezvous.New(Pattern(TABLE)))
            val legacy = hub.link(ADA, seed = 3L)

            legacy.broadcast(NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf()))
            within("the room to admit it") { room.peers.first { ADA in it } }
            val atClient = async { legacy.incoming.first() }
            room.broadcast(byteArrayOf(1, 2))

            assertEquals(
                NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1, 2)).toList(),
                within("the room's frame at the client") { atClient.await() }.toByteArray().toList(),
                "the first frame the link carries is the room's own, as before 16",
            )
        }

    /**
     * A room closed while hosted as a chosen id and hosted again under the server's own id is
     * presented under the server's id again. The second room tells the client its id too, which
     * undoes the first room's word on the same link; without it the client would go on crediting
     * the server's frames to an id no room holds.
     */
    @Test
    fun aRoomHostedAgainAsTheServersOwnIdIsPresentedUnderItAgain() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val chosenRoom = hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))
            val client = hub.client(ADA, seed = 6L).channel(TABLE)
            client.broadcast(byteArrayOf(1))
            within("the chosen-id room to admit the client") { chosenRoom.peers.first { ADA in it } }
            within("the client to list the chosen id") { client.peers.first { CHOSEN in it } }

            chosenRoom.close()
            val ownRoom = hub.loom.weave(Rendezvous.New(Pattern(TABLE)))
            client.broadcast(byteArrayOf(2))
            within("the server's own room to admit the client") { ownRoom.peers.first { ADA in it } }
            within("the client to list the server's id again") { client.peers.first { SERVER in it } }
            val atClient = async { client.incoming.first() }
            ownRoom.broadcast(byteArrayOf(3))
            val fromHub = within("the own room's broadcast at the client") { atClient.await() }

            assertAll(
                { assertEquals(setOf(ADA, SERVER), client.peers.value, "the chosen id is gone from the client's roster") },
                { assertEquals(SERVER, fromHub.sender, "the client credits the room's frame to the server's id") },
            )
        }

    @Test
    fun aRoomOpenAsOneIdCannotBeHostedAsAnother() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))

            assertFailsWith<IllegalStateException> { hub.loom.weave(Rendezvous.New(Pattern(TABLE))) }
            val again = hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))

            assertEquals(CHOSEN, again.selfId, "hosting it as the same id is still idempotent")
        }

    /**
     * A room open as a chosen id cannot be hosted again telling old clients something else: it would
     * keep the first answer and quietly break the second host's. A room hosted as the server's own id
     * refuses no client, so its repeat host may say anything; that arm is the control.
     */
    @Test
    fun aRoomOpenAsAChosenIdCannotBeHostedTellingOldClientsSomethingElse() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val refusing = ChosenHostId(CHOSEN, ChosenHostId.OldClients.Refuse(REFUSAL))
            hub.loom.weave(Rendezvous.New(Pattern(TABLE), refusing))
            hub.loom.weave(Rendezvous.New(Pattern(LOBBY)))

            // Sequential rather than in `assertAll`: a weave suspends, and `assertAll`'s arms cannot.
            assertFailsWith<IllegalStateException> {
                hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing)))
            }
            assertFailsWith<IllegalStateException> {
                hub.loom.weave(Rendezvous.New(Pattern(TABLE), ChosenHostId(CHOSEN, ChosenHostId.OldClients.Refuse(byteArrayOf(9)))))
            }
            val again = hub.loom.weave(Rendezvous.New(Pattern(TABLE), refusing.copy(oldClients = ChosenHostId.OldClients.Refuse(REFUSAL.copyOf()))))
            val own = hub.loom.weave(Rendezvous.New(Pattern(LOBBY), ChosenHostId(SERVER, ChosenHostId.OldClients.Refuse(REFUSAL))))

            assertAll(
                { assertEquals(CHOSEN, again.selfId, "the same refusal, by content, is still idempotent") },
                { assertEquals(SERVER, own.selfId, "a room hosted as the server's own id ignores what old clients are told") },
            )
        }

    /**
     * An empty session name is the hub link's control frames' own, and no [NamedMux] channel can
     * carry it or one past 255 bytes, so neither can be hosted. Refused at host, for a room hosted as
     * the server's own id as for one hosted as a chosen id; a valid name is the control.
     */
    @Test
    fun aRoomNoClientCouldReachCannotBeHosted() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val tooLong = "r".repeat(NamedFrame.MAX_NAME_BYTES + 1)

            // Sequential rather than in `assertAll`: a weave suspends, and `assertAll`'s arms cannot.
            assertFailsWith<IllegalArgumentException> { hub.loom.weave(Rendezvous.New(Pattern(""))) }
            assertFailsWith<IllegalArgumentException> { hub.loom.weave(Rendezvous.New(Pattern(""), ChosenHostId(CHOSEN, ChosenHostId.OldClients.TellNothing))) }
            assertFailsWith<IllegalArgumentException> { hub.loom.weave(Rendezvous.New(Pattern(tooLong))) }
            assertEquals(SERVER, hub.loom.weave(Rendezvous.New(Pattern(TABLE))).selfId, "control: a valid name is hosted")
        }

    private suspend fun <T> within(what: String, block: suspend () -> T): T =
        withTimeoutOrNull(WAIT) { block() } ?: fail("waited $WAIT of virtual time for $what")

    /** The [HubControl.RoomId]s [link] receives, in order, up to its first frame that is not a control frame. */
    private suspend fun controlWordsUntilARoomFrame(link: Seam): List<HubControl.RoomId> {
        val words = mutableListOf<HubControl.RoomId>()
        link.incoming.first { frame ->
            (HubControl.decode(frame) as? HubControl.RoomId)?.let { words += it }
            !HubControl.isControl(frame)
        }
        return words
    }

    /** Every frame, as bytes, up to and including the first on [room]'s channel. */
    private suspend fun kotlinx.coroutines.flow.Flow<Swatch>.takeUntilRoomFrame(room: String): List<List<Byte>> {
        val frames = mutableListOf<List<Byte>>()
        first { frame ->
            frames += frame.toByteArray().toList()
            NamedFrame.decodeName(frame) == room
        }
        return frames
    }

    private companion object {
        /** What the chosen-id room tells an old client: any bytes a room frame is not. */
        val REFUSAL = byteArrayOf(0x61, 0x72, 0x65, 0x66)

        /** A 16 client's HELLO, hand-encoded: `00 01 01`, the empty name, type 1, bit 0. */
        val HELLO_16 = byteArrayOf(0x00, 0x01, 0x01)
        val WAIT = 5.seconds
        val SERVER = PeerId("server")
        val OTHER_HUB = PeerId("other-server")
        val CHOSEN = PeerId("kp-room-7")
        val ADA = PeerId("ada")
        val BOB = PeerId("bob")
        const val TABLE = "table-7"
        const val LOBBY = "lobby"
    }
}
