@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What one [RoomHubSeam] tells a spoke about its id, and when (protocol 16, #3954): driven by hand,
 * one [RoomHubSeam.deliver] at a time, so each arm reaches the exact interleaving it names.
 *
 * A room tells its id only to a spoke it then admits, and it refuses before telling anything, so
 * every arm reads the spoke's [Spoke.told] beside whether the spoke was admitted. Admission is read
 * off a [RoomHubSeam.broadcast]: a registered spoke is sent it, a refused one is not.
 */
class HubRoomIdAdmissionTest {

    /** A spoke's link, recording what the room told it and sent it. */
    private class Spoke(readsRoomIds: Boolean = true, private val gate: CompletableDeferred<Unit>? = null) : OutboundSender {
        val told = mutableListOf<HubControl.RoomId>()
        val sent = mutableListOf<List<Byte>>()

        /** Whether the room registered this spoke: a room broadcast reached it. Read after one. */
        val admitted: Boolean get() = ROOM_FRAME in sent

        /** How many times the room sent this spoke [REFUSAL]. */
        val refusals: Int get() = sent.count { it == REFUSAL.toList() }

        override suspend fun send(payload: ByteArray) {
            sent += payload.toList()
        }

        override val wire: SpokeWire =
            if (readsRoomIds) {
                SpokeWire.ReadsRoomIds { word ->
                    gate?.await()
                    told += word
                }
            } else {
                SpokeWire.Legacy
            }
    }

    private fun room(
        id: PeerId,
        authorizer: RoomAuthorizer = RoomAuthorizer.AllowAll,
        oldClients: ChosenHostId.OldClients = ChosenHostId.OldClients.TellNothing,
    ) = RoomHubSeam(HubControl.RoomId(TABLE, id), linkId = SERVER, oldClients = oldClients, authorizer = authorizer, onClose = {})

    private fun frame(from: PeerId) = Swatch(byteArrayOf(1), sender = from)

    private val refuse = ChosenHostId.OldClients.Refuse(REFUSAL)

    /**
     * A spoke dialing as the room's own chosen id would be listed as the room, and its mux would
     * refuse the room's word as naming its own id. It is refused before it is told anything. A spoke
     * with another id, delivered the same way, is the control.
     */
    @Test
    fun aSpokeDialingAsTheRoomsIdIsRefusedAndToldNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(CHOSEN)
        val impostor = Spoke()
        val ada = Spoke()

        room.deliver(CHOSEN, frame(CHOSEN), impostor, principal = null)
        room.deliver(ADA, frame(ADA), ada, principal = null)

        room.broadcast(byteArrayOf(7))

        assertAll(
            { assertEquals(emptyList(), impostor.told, "the spoke dialing as the room's id was told nothing") },
            { assertEquals(false, impostor.admitted, "and is not registered") },
            { assertEquals(listOf(HubControl.RoomId(TABLE, CHOSEN)), ada.told, "control: another spoke is told the id") },
            { assertEquals(true, ada.admitted, "control: and is registered") },
        )
    }

    /**
     * A link the hub verified as nothing, or as someone else, may not take a peer id an attested link
     * holds (#2357, #3790), and it is not told the room's id on the way to that refusal.
     */
    @Test
    fun aSpokeTheDispossessionGuardRefusesIsToldNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(CHOSEN)
        val ada = Spoke()
        val claimant = Spoke()
        val attestedClaimant = Spoke()

        room.deliver(ADA, frame(ADA), ada, Principal("verified-ada"))
        room.deliver(ADA, frame(ADA), claimant, principal = null)
        room.deliver(ADA, frame(ADA), attestedClaimant, Principal("verified-mallory"))

        room.broadcast(byteArrayOf(7))

        assertAll(
            { assertEquals(listOf(HubControl.RoomId(TABLE, CHOSEN)), ada.told, "control: the attested spoke is told the id") },
            { assertEquals(emptyList(), claimant.told, "the unattested claimant is told nothing") },
            { assertEquals(false, claimant.admitted, "and is not registered") },
            { assertEquals(emptyList(), attestedClaimant.told, "nor is the claimant attested as someone else") },
            { assertEquals(false, attestedClaimant.admitted, "which is not registered either") },
        )
    }

    /**
     * A room that closes while it asks its authorizer about a spoke tells that spoke nothing. The
     * authorizer waits on [gate], so the close lands inside that window; the rig asserts it did.
     */
    @Test
    fun aRoomThatClosesWhileItAuthorizesASpokeTellsItNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val gate = CompletableDeferred<Unit>()
        var asked = 0
        val room = room(CHOSEN, authorizer = { _, _ ->
            asked++
            gate.await()
            true
        })
        val ada = Spoke()

        val delivery = launch { room.deliver(ADA, frame(ADA), ada, principal = null) }
        runCurrent()
        val closedMidAuthorization = asked == 1 && delivery.isActive
        room.close()
        gate.complete(Unit)
        delivery.join()

        assertAll(
            { assertTrue(closedMidAuthorization, "rig: the close landed while the authorizer was asked") },
            { assertEquals(emptyList(), ada.told, "the closed room told the spoke nothing") },
            { assertEquals(setOf(CHOSEN), room.peers.value, "and did not register it") },
        )
    }

    /**
     * A room that closes while it tells a spoke its id does not then register the spoke: the checks
     * run again under the registration lock. The announcement waits on [gate]; the rig asserts the
     * close landed inside it.
     */
    @Test
    fun aRoomThatClosesWhileItTellsASpokeItsIdDoesNotRegisterIt() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val gate = CompletableDeferred<Unit>()
        val room = room(CHOSEN)
        val ada = Spoke(gate = gate)

        val delivery = launch { room.deliver(ADA, frame(ADA), ada, principal = null) }
        runCurrent()
        val closedMidAnnouncement = ada.told.isEmpty() && delivery.isActive
        room.close()
        gate.complete(Unit)
        delivery.join()

        assertAll(
            { assertTrue(closedMidAnnouncement, "rig: the close landed while the room told the spoke its id") },
            { assertEquals(setOf(CHOSEN), room.peers.value, "the closed room did not register it") },
        )
    }

    /**
     * A room hosted as the id its spokes' links know the hub by tells a spoke that reads ids that id
     * too, so a word an earlier room of its name left on the link is undone. A spoke that reads none
     * is admitted and told nothing, as before 16.
     */
    @Test
    fun aRoomHostedAsTheLinksIdTellsOnlyASpokeThatReadsIds() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(SERVER)
        val ada = Spoke()
        val legacy = Spoke(readsRoomIds = false)

        room.deliver(ADA, frame(ADA), ada, principal = null)
        room.deliver(BOB, frame(BOB), legacy, principal = null)

        room.broadcast(byteArrayOf(7))

        assertAll(
            { assertEquals(listOf(HubControl.RoomId(TABLE, SERVER)), ada.told, "a spoke that reads ids is told the room's") },
            { assertEquals(true, ada.admitted) },
            { assertEquals(true, legacy.admitted, "a spoke that reads none is admitted, as before 16") },
        )
    }

    /** A room hosted as a chosen id refuses a spoke that reads no ids; the same spoke's peer with ids is the control. */
    @Test
    fun aRoomHostedAsAChosenIdRefusesASpokeThatReadsNoIds() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(CHOSEN)
        val legacy = Spoke(readsRoomIds = false)
        val ada = Spoke()

        room.deliver(BOB, frame(BOB), legacy, principal = null)
        room.deliver(ADA, frame(ADA), ada, principal = null)

        room.broadcast(byteArrayOf(7))

        assertAll(
            { assertEquals(false, legacy.admitted, "the spoke that reads no ids is refused") },
            { assertEquals(true, ada.admitted, "control: a spoke that reads them is admitted") },
        )
    }

    /**
     * A spoke that reads no ids, refused by a room hosted as a chosen id, is sent the room's refusal
     * once, through its own sender, however many frames its link sends; it is not registered. A spoke
     * that reads ids is admitted and is never sent the refusal.
     */
    @Test
    fun anOldSpokeIsSentTheRefusalOncePerLink() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(CHOSEN, oldClients = refuse)
        val legacy = Spoke(readsRoomIds = false)
        val ada = Spoke()

        repeat(3) { room.deliver(BOB, frame(BOB), legacy, principal = null) }
        room.deliver(ADA, frame(ADA), ada, principal = null)
        room.broadcast(ROOM_FRAME.toByteArray())

        assertAll(
            { assertEquals(listOf(REFUSAL.toList()), legacy.sent, "three frames, one refusal, and nothing else") },
            { assertEquals(false, legacy.admitted, "the refused spoke is not registered") },
            { assertEquals(listOf(ROOM_FRAME), ada.sent, "control: a spoke that reads ids is sent the room's frame only") },
        )
    }

    /**
     * The refusal goes once per link, not once per peer id: a link that tears and comes back as the
     * same id is a new link, and is told again.
     */
    @Test
    fun aNewLinkForTheSameIdIsSentTheRefusalAgain() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(CHOSEN, oldClients = refuse)
        val first = Spoke(readsRoomIds = false)
        val second = Spoke(readsRoomIds = false)

        repeat(2) { room.deliver(BOB, frame(BOB), first, principal = null) }
        room.deregister(BOB, first)
        repeat(2) { room.deliver(BOB, frame(BOB), second, principal = null) }

        assertAll(
            { assertEquals(1, first.refusals, "the first link was told once") },
            { assertEquals(1, second.refusals, "the link after it is told once too") },
        )
    }

    /**
     * A room forgets a link's refusal at that link's [RoomHubSeam.deregister], so the set of refused
     * links does not grow with every old client that ever dialled. From outside, the one trace of
     * the forgetting is the same handle, delivering again after its deregister, being told again;
     * [aNewLinkForTheSameIdIsSentTheRefusalAgain] cannot show it, since its second link is a new
     * handle the room never told. A handle that was never deregistered is the control.
     */
    @Test
    fun aDeregisteredLinksRefusalIsForgotten() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(CHOSEN, oldClients = refuse)
        val torn = Spoke(readsRoomIds = false)
        val kept = Spoke(readsRoomIds = false)

        room.deliver(BOB, frame(BOB), torn, principal = null)
        room.deliver(CAROL, frame(CAROL), kept, principal = null)
        room.deregister(BOB, torn)
        room.deliver(BOB, frame(BOB), torn, principal = null)
        room.deliver(CAROL, frame(CAROL), kept, principal = null)

        assertAll(
            { assertEquals(2, torn.refusals, "the deregistered handle was forgotten, so told again") },
            { assertEquals(1, kept.refusals, "control: a handle still on its link is told once") },
        )
    }

    /** A room whose chosen id tells old clients nothing refuses an old spoke in silence. */
    @Test
    fun aRoomThatTellsOldClientsNothingRefusesInSilence() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(CHOSEN, oldClients = ChosenHostId.OldClients.TellNothing)
        val legacy = Spoke(readsRoomIds = false)

        room.deliver(BOB, frame(BOB), legacy, principal = null)
        room.broadcast(ROOM_FRAME.toByteArray())

        assertAll(
            { assertEquals(emptyList(), legacy.sent, "nothing was sent to the refused spoke") },
            { assertEquals(setOf(CHOSEN), room.peers.value, "and it is not registered") },
        )
    }

    /**
     * The refusal is the last word: a spoke any other check refuses is sent nothing. Here the
     * authorizer refuses one old spoke, another dials as the room's own id, and a third, unattested,
     * claims an id an attested link holds. An old spoke every check admits is the control.
     */
    @Test
    fun anOldSpokeIsSentTheRefusalOnlyOnceEveryOtherCheckHasPassed() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(CHOSEN, authorizer = { peer, _ -> peer != BOB }, oldClients = refuse)
        val unauthorized = Spoke(readsRoomIds = false)
        val impostor = Spoke(readsRoomIds = false)
        val ada = Spoke()
        val claimant = Spoke(readsRoomIds = false)
        val carol = Spoke(readsRoomIds = false)

        room.deliver(BOB, frame(BOB), unauthorized, principal = null)
        room.deliver(CHOSEN, frame(CHOSEN), impostor, principal = null)
        room.deliver(ADA, frame(ADA), ada, Principal("verified-ada"))
        room.deliver(ADA, frame(ADA), claimant, principal = null)
        room.deliver(CAROL, frame(CAROL), carol, principal = null)

        assertAll(
            { assertEquals(emptyList(), unauthorized.sent, "the authorizer refused it first") },
            { assertEquals(emptyList(), impostor.sent, "the room's own id was refused first") },
            { assertEquals(emptyList(), claimant.sent, "the dispossession guard refused it first") },
            { assertEquals(1, carol.refusals, "control: an old spoke past every check is sent the refusal") },
        )
    }

    /**
     * A room that closes while it asks its authorizer about an old spoke sends it nothing. The
     * authorizer waits on [gate], so the close lands inside that window; the rig asserts it did.
     */
    @Test
    fun aRoomThatClosesWhileItAuthorizesAnOldSpokeSendsItNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val gate = CompletableDeferred<Unit>()
        var asked = 0
        val room = room(
            CHOSEN,
            authorizer = { _, _ ->
                asked++
                gate.await()
                true
            },
            oldClients = refuse,
        )
        val legacy = Spoke(readsRoomIds = false)

        val delivery = launch { room.deliver(BOB, frame(BOB), legacy, principal = null) }
        runCurrent()
        val closedMidAuthorization = asked == 1 && delivery.isActive
        room.close()
        gate.complete(Unit)
        delivery.join()

        assertAll(
            { assertTrue(closedMidAuthorization, "rig: the close landed while the authorizer was asked") },
            { assertEquals(emptyList(), legacy.sent, "the closed room sent the spoke nothing") },
        )
    }

    /**
     * A room presenting as the id its spokes' links know the hub by admits an old spoke, so it has
     * nothing to refuse, whatever its chosen id says to old clients.
     */
    @Test
    fun aRoomHostedAsTheLinksIdSendsAnOldSpokeNoRefusal() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val room = room(SERVER, oldClients = refuse)
        val legacy = Spoke(readsRoomIds = false)

        room.deliver(BOB, frame(BOB), legacy, principal = null)
        room.broadcast(ROOM_FRAME.toByteArray())

        assertEquals(listOf(ROOM_FRAME), legacy.sent, "admitted as before 16, and sent only the room's frame")
    }

    private companion object {
        val SERVER = PeerId("server")
        val CHOSEN = PeerId("kp-room-7")
        val ADA = PeerId("ada")
        val BOB = PeerId("bob")
        val CAROL = PeerId("carol")
        const val TABLE = "table-7"

        /** The frame every arm's room broadcasts, so a spoke's admission is read off it. */
        val ROOM_FRAME: List<Byte> = listOf(7)

        /** What a chosen-id room in these arms tells an old spoke: any bytes but [ROOM_FRAME]. */
        val REFUSAL = byteArrayOf(0x61, 0x72, 0x65, 0x66)
    }
}
