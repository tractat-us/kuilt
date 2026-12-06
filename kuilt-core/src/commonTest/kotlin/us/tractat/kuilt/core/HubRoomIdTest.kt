@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * A [MuxServerLoom] room hosted as a chosen id, and the clients it does and does not admit
 * (protocol 16, #3954). The wire's byte layouts are pinned in [HubRoomIdWireCompatTest].
 */
class HubRoomIdTest {

    private class Hub(scope: TestScope, authorizer: RoomAuthorizer = RoomAuthorizer.AllowAll) {
        val dispatcher = requireNotNull(scope.coroutineContext[ContinuationInterceptor])
        val source = InMemoryConnectionSource()
        val loom = MuxServerLoom(
            source = source,
            scope = scope.backgroundScope,
            selfId = SERVER,
            authorizer = authorizer,
            dispatcher = dispatcher,
            random = Random(13L),
        )

        /** A client's raw link to this hub: no mux, so it sends exactly the bytes a test hands it. */
        suspend fun link(client: PeerId, seed: Long): Seam {
            val (serverEnd, clientEnd) = connectionPair()
            source.offer(serverEnd)
            return hubMesh(client, listOf(clientEnd), dispatcher, Random(seed))
        }
    }

    @Test
    fun aRoomHostedAsAChosenIdIsPresentedUnderItAtTheClient() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val room = hub.loom.weave(Rendezvous.New(Pattern(TABLE), selfId = CHOSEN))
            val client = NamedMux(hub.link(ADA, seed = 1L), backgroundScope).channel(TABLE)

            client.broadcast(byteArrayOf(9))
            room.peers.first { ADA in it }
            client.peers.first { CHOSEN in it }
            val atClient = async { client.incoming.first() }
            room.broadcast(byteArrayOf(1))
            val fromHub = atClient.await()
            val atHub = async { room.incoming.first { it.toByteArray().contentEquals(byteArrayOf(2)) } }
            client.sendTo(CHOSEN, byteArrayOf(2))
            val fromClient = atHub.await()

            assertAll(
                { assertEquals(CHOSEN, room.selfId, "the hub presents the id its rendezvous chose") },
                { assertEquals(setOf(ADA, CHOSEN), client.peers.value, "the client lists the room's id, not the server's") },
                { assertEquals(CHOSEN, fromHub.sender, "the client credits the hub's broadcast to the room's id") },
                { assertEquals(ADA, fromClient.sender, "a send to the room's id reaches the hub, from the client") },
            )
        }

    /**
     * A client that never says it reads a room's id, as no client older than 16 can, is refused by a
     * room hosted as a chosen id. The same link joins a room hosted as the server's own id, so the
     * refusal is the chosen id's and not a dead link's.
     */
    @Test
    fun aClientThatCannotReadARoomsIdIsRefusedOnlyByARoomHostedAsOne() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val chosenRoom = hub.loom.weave(Rendezvous.New(Pattern(TABLE), selfId = CHOSEN))
            val ownRoom = hub.loom.weave(Rendezvous.New(Pattern(LOBBY)))
            val legacy = hub.link(ADA, seed = 2L)

            legacy.broadcast(NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1)))
            legacy.broadcast(NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(1)))
            ownRoom.peers.first { ADA in it }

            assertAll(
                { assertEquals(setOf(SERVER, ADA), ownRoom.peers.value, "the server's own room admits it, as before 16") },
                { assertEquals(setOf(CHOSEN), chosenRoom.peers.value, "the chosen-id room refuses it") },
            )
        }

    /**
     * A room's chosen id is told only to a client its authorizer admits. The client here says it
     * reads room ids, is refused by the chosen-id room's authorizer, then joins the server's own
     * room: if the refused room had told it the id, that word would be on the link ahead of the own
     * room's first frame.
     */
    @Test
    fun aRoomsIdIsNotToldToAClientItsAuthorizerRefuses() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this, authorizer = { _, room -> room != TABLE })
            val chosenRoom = hub.loom.weave(Rendezvous.New(Pattern(TABLE), selfId = CHOSEN))
            val ownRoom = hub.loom.weave(Rendezvous.New(Pattern(LOBBY)))
            val link = hub.link(ADA, seed = 4L)

            link.broadcast(HubControl.encode(HubControl.ReadsRoomIds))
            link.broadcast(NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1)))
            link.broadcast(NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(1)))
            ownRoom.peers.first { ADA in it }
            val atClient = async { link.incoming.first() }
            ownRoom.broadcast(byteArrayOf(2))
            val first = atClient.await()

            assertAll(
                { assertEquals(setOf(CHOSEN), chosenRoom.peers.value, "the authorizer refused it") },
                {
                    assertEquals(
                        NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(2)).toList(),
                        first.toByteArray().toList(),
                        "nothing about the refused room reached the link first",
                    )
                },
            )
        }

    @Test
    fun aRoomHostedAsTheServersOwnIdSendsNoControlFrame() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            val room = hub.loom.weave(Rendezvous.New(Pattern(TABLE)))
            val legacy = hub.link(ADA, seed = 3L)

            legacy.broadcast(NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf()))
            room.peers.first { ADA in it }
            val atClient = async { legacy.incoming.first() }
            room.broadcast(byteArrayOf(1, 2))

            assertEquals(
                NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1, 2)).toList(),
                atClient.await().toByteArray().toList(),
                "the first frame the link carries is the room's own, as before 16",
            )
        }

    @Test
    fun aRoomOpenAsOneIdCannotBeHostedAsAnother() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val hub = Hub(this)
            hub.loom.weave(Rendezvous.New(Pattern(TABLE), selfId = CHOSEN))

            assertFailsWith<IllegalStateException> { hub.loom.weave(Rendezvous.New(Pattern(TABLE))) }
            val again = hub.loom.weave(Rendezvous.New(Pattern(TABLE), selfId = CHOSEN))

            assertEquals(CHOSEN, again.selfId, "hosting it as the same id is still idempotent")
        }

    /**
     * A peer may present as an id it chooses, as it may dial as one, but not as an id that is already
     * somebody's on the base: over a mesh, that would let one peer's frames pass as another's. The
     * lobby is the control: the same peer presenting as a fresh id there is taken.
     */
    @Test
    fun aPeerCannotPresentAsAnotherPeersId() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, BOB, MALLORY))
            val mux = NamedMux(base, backgroundScope)
            val table = mux.channel(TABLE)
            val lobby = mux.channel(LOBBY)

            base.deliver(MALLORY, HubControl.encode(HubControl.RoomId(TABLE, BOB)))
            base.deliver(MALLORY, NamedFrame.encode(TABLE.encodeToByteArray(), byteArrayOf(1)))
            base.deliver(MALLORY, HubControl.encode(HubControl.RoomId(LOBBY, CHOSEN)))
            base.deliver(MALLORY, NamedFrame.encode(LOBBY.encodeToByteArray(), byteArrayOf(2)))
            val atTable = table.incoming.first()
            val atLobby = lobby.incoming.first()

            assertAll(
                { assertEquals(MALLORY, atTable.sender, "the table frame stays Mallory's") },
                { assertEquals(setOf(ADA, BOB, MALLORY), table.peers.value) },
                { assertEquals(CHOSEN, atLobby.sender, "control: a fresh id is taken") },
                { assertEquals(setOf(ADA, BOB, CHOSEN), lobby.peers.value) },
            )
        }

    /** The preamble goes out once, ahead of the first channel frame, whichever channel sends first. */
    @Test
    fun theMuxSaysItReadsRoomIdsOnceBeforeItsFirstFrame() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val base = FakeSeam(selfId = ADA, initialPeers = setOf(ADA, BOB))
            val mux = NamedMux(base, backgroundScope)

            mux.channel(TABLE).broadcast(byteArrayOf(1))
            mux.channel(LOBBY).broadcast(byteArrayOf(2))

            val sent = base.broadcasts.map { it.toList() }
            assertAll(
                { assertEquals(3, sent.size, "one preamble and two frames, got $sent") },
                { assertEquals(HubControl.encode(HubControl.ReadsRoomIds).toList(), sent[0]) },
                { assertFalse(sent.drop(1).any { it == sent[0] }, "the preamble is sent once") },
            )
        }

    private companion object {
        val SERVER = PeerId("server")
        val CHOSEN = PeerId("kp-room-7")
        val ADA = PeerId("ada")
        val BOB = PeerId("bob")
        val MALLORY = PeerId("mallory")
        const val TABLE = "table-7"
        const val LOBBY = "lobby"
    }
}
