@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * **An id held under one principal is never taken over under another while its link lives; the same
 * principal may always reconnect** (#3790), over the real mux-hub path.
 *
 * Every link here announces the id `alice`. Two of them are open at once unless a test closes one,
 * so the hub always has a live holder to protect. A refusal is silent, so each test that asserts one
 * also shows the hub read the refused link's frame: [Hub.say] fails unless the hub's own count of
 * frames read moved. [RoomHubSeamUnattestedClaimTest] holds the unattested claimant's half (#2357).
 */
class HubHeldIdTest {

    @Test
    fun anotherPrincipalCannotTakeAnIdItsHoldersLinkStillHolds() = hubTest {
        val room = room("table-7")
        val holder = link(ADA)
        holder.say("table-7", "ada-1")
        val claimant = link(MALLORY)

        claimant.say("table-7", "mallory-1")
        room.seam.sendTo(ALICE, "to-alice".encodeToByteArray())
        room.seam.broadcast("to-all".encodeToByteArray())
        test.runCurrent()

        assertAll(
            { assertEquals(mapOf(ALICE to ADA), room.principals, "the roster still names the holder's principal") },
            { assertEquals(setOf("to-alice", "to-all"), holder.heard("table-7"), "the id's traffic still reaches the holder") },
            { assertEquals(emptySet(), claimant.heard("table-7"), "and none of it reaches the claimant") },
            { assertEquals(setOf("ada-1"), room.heard.value, "the claimant's frame is not delivered as the holder's") },
        )
    }

    /** The hold is the hub's, not one room's: the holder need not have joined the room first. */
    @Test
    fun aHeldIdIsRefusedInARoomItsHolderHasNotJoined() = hubTest {
        val other = room("table-9")
        val holder = link(ADA)
        val attestedClaimant = link(MALLORY)
        val unattestedClaimant = link(null)

        attestedClaimant.say("table-9", "mallory-1")
        unattestedClaimant.say("table-9", "nobody-1")
        val beforeTheHolderJoined = other.seam.peers.value
        holder.say("table-9", "ada-1")

        assertAll(
            { assertEquals(setOf(HUB), beforeTheHolderJoined, "neither claimant joins as alice") },
            { assertEquals(setOf("ada-1"), other.heard.value, "only the holder's frame is delivered") },
            { assertEquals(mapOf(ALICE to ADA), other.principals, "and the holder joins as itself") },
        )
    }

    /** A refused link that leaves takes nothing with it: the hub still lists the holder as connected. */
    @Test
    fun aRefusedLinkLeavingDoesNotDisconnectTheHolder() = hubTest {
        val room = room("table-7")
        val holder = link(ADA)
        holder.say("table-7", "ada-1")
        val claimant = link(MALLORY)
        claimant.say("table-7", "mallory-1")

        claimant.close()

        assertAll(
            { assertEquals(setOf(ALICE), loom.connectedPeers.value, "the holder is still connected") },
            { assertEquals(setOf(HUB, ALICE), room.seam.peers.value, "and still in the room") },
        )
    }

    /** The hold ends with the link. The refused link was never closed, so its next frame is enough. */
    @Test
    fun anotherPrincipalTakesTheIdOnceTheHoldersLinkEnded() = hubTest {
        val room = room("table-7")
        val holder = link(ADA)
        holder.say("table-7", "ada-1")
        val claimant = link(MALLORY)
        claimant.say("table-7", "mallory-1")
        val whileHeld = room.principals

        holder.close()
        claimant.say("table-7", "mallory-2")

        assertAll(
            { assertEquals(mapOf(ALICE to ADA), whileHeld, "rig: the claimant was refused while the holder's link lived") },
            { assertEquals(mapOf(ALICE to MALLORY), room.principals, "the id is free once the holder's link ended") },
            { assertEquals(setOf("ada-1", "mallory-2"), room.heard.value, "and the frame that claimed it is delivered") },
            { assertEquals(setOf(ALICE), loom.connectedPeers.value, "the claimant's link is the connected one now") },
        )
    }

    /**
     * The old link is open throughout, which is what a dead link nobody has noticed yet looks like to
     * the hub. The new one takes over on its first frame, and the old one's end does not evict it.
     */
    @Test
    fun theSamePrincipalReplacesItsOwnLinkAtOnce() = hubTest {
        val room = room("table-7")
        val old = link(ADA)
        old.say("table-7", "old-1")
        val fresh = link(ADA)

        fresh.say("table-7", "fresh-1")
        room.seam.sendTo(ALICE, "while-both-live".encodeToByteArray())
        test.runCurrent()
        old.close()
        room.seam.sendTo(ALICE, "after-the-old-ended".encodeToByteArray())
        test.runCurrent()

        assertAll(
            { assertEquals(setOf("old-1", "fresh-1"), room.heard.value, "the new link is heard at once") },
            { assertEquals(setOf("while-both-live", "after-the-old-ended"), fresh.heard("table-7"), "and the id reaches it from then on") },
            { assertEquals(emptySet(), old.heard("table-7"), "the replaced link hears nothing more") },
            { assertEquals(mapOf(ALICE to ADA), room.principals, "under the same principal") },
            { assertEquals(setOf(ALICE), loom.connectedPeers.value, "and the old link's end does not disconnect the id") },
        )
    }

    /** Every live link the hub accepted holds the id, so a newer one ending does not free it. */
    @Test
    fun anOlderLinkOfTheSamePrincipalGoesOnHoldingTheId() = hubTest {
        val room = room("table-7")
        val older = link(ADA)
        older.say("table-7", "older-1")
        val newer = link(ADA)
        newer.say("table-7", "newer-1")
        newer.close()

        val claimant = link(MALLORY)
        claimant.say("table-7", "mallory-1")
        val afterTheClaim = room.principals
        older.say("table-7", "older-2")

        assertAll(
            { assertEquals(emptyMap(), afterTheClaim, "the claimant did not take the id") },
            { assertEquals(setOf("older-1", "newer-1", "older-2"), room.heard.value, "and the older link is heard again") },
            { assertEquals(mapOf(ALICE to ADA), room.principals, "as the holder") },
            { assertEquals(setOf(ALICE), loom.connectedPeers.value, "which stayed connected throughout") },
        )
    }

    /** An unattested link holds nothing against an attested one, so the attested one still takes over. */
    @Test
    fun anAttestedLinkStillReplacesAnUnattestedHolder() = hubTest {
        val room = room("table-7")
        val holder = link(null)
        holder.say("table-7", "nobody-1")
        val claimant = link(ADA)

        claimant.say("table-7", "ada-1")
        holder.say("table-7", "nobody-2")
        room.seam.sendTo(ALICE, "to-alice".encodeToByteArray())
        test.runCurrent()

        assertAll(
            { assertEquals(mapOf(ALICE to ADA), room.principals, "the attested link takes the id") },
            { assertEquals(setOf("nobody-1", "ada-1"), room.heard.value, "and the unattested one is refused from then on") },
            { assertEquals(setOf("to-alice"), claimant.heard("table-7"), "the id reaches the attested link") },
            { assertEquals(emptySet(), holder.heard("table-7"), "and no longer the unattested one") },
        )
    }

    /** The room refuses by itself, with no loom in front of it, and tells the claimant nothing. */
    @Test
    fun aRoomRefusesAnotherPrincipalByItself() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val hub = RoomHubSeam("table-7", HUB, RoomAuthorizer.AllowAll)
        val heard = backgroundScope.bodies(hub)
        val toHolder = mutableListOf<String>()
        val toClaimant = mutableListOf<String>()
        val holder = OutboundSender { toHolder += it.decodeToString() }
        val claimant = OutboundSender { toClaimant += it.decodeToString() }

        hub.deliver(ALICE, Swatch("ada-1".encodeToByteArray()), holder, ADA)
        hub.deliver(ALICE, Swatch("mallory-1".encodeToByteArray()), claimant, MALLORY)
        hub.sendTo(ALICE, "to-alice".encodeToByteArray())
        runCurrent()
        val whileHeld = hub.attestedPrincipals.value
        hub.deregister(ALICE, holder)
        hub.deliver(ALICE, Swatch("mallory-2".encodeToByteArray()), claimant, MALLORY)
        runCurrent()

        assertAll(
            { assertEquals(mapOf(ALICE to ADA), whileHeld, "the roster names the holder while its link lives") },
            { assertEquals(listOf("to-alice"), toHolder, "and so does the route") },
            { assertEquals(emptyList(), toClaimant, "the claimant is sent nothing") },
            { assertEquals(setOf("ada-1", "mallory-2"), heard.value, "its frame counts only once the holder has gone") },
            { assertEquals(mapOf(ALICE to MALLORY), hub.attestedPrincipals.value, "when the id is its to take") },
        )
    }

    /** One hub, its rooms, and links that all announce [ALICE]. */
    private class Hub(val test: TestScope, private val fabric: InMemoryRoomFabric) {
        val loom = fabric.serverLoom as MuxServerLoom
        private var seed = 1L

        suspend fun room(name: String): HostedRoom {
            val seam = loom.host(Pattern(name))
            return HostedRoom(seam, test.backgroundScope.bodies(seam))
        }

        /** Open a link as [ALICE], attested as [principal], and let the hub take it. */
        suspend fun link(principal: Principal?): Link {
            val seam = fabric.clientSeam(ALICE, Random(seed++), principal)
            test.runCurrent()
            return Link(this, seam)
        }
    }

    private class HostedRoom(val seam: Seam, val heard: StateFlow<Set<String>>) {
        val principals: Map<PeerId, Principal> get() = (seam as PrincipalRoster).attestedPrincipals.value
    }

    private class Link(private val hub: Hub, private val seam: Seam) {
        private val mux = NamedMux(seam, hub.test.backgroundScope)
        private val heard = mutableMapOf<String, StateFlow<Set<String>>>()

        /** Send [body] on [room]'s channel, and check the hub read it, whatever it then made of it. */
        suspend fun say(room: String, body: String) {
            heard.getOrPut(room) { hub.test.backgroundScope.bodies(mux.channel(room)) }
            hub.test.runCurrent()
            val before = hub.loom.framesReadForTest.value
            mux.channel(room).broadcast(body.encodeToByteArray())
            hub.test.runCurrent()
            assertEquals(before + 1, hub.loom.framesReadForTest.value, "rig: the hub read \"$body\"")
        }

        fun heard(room: String): Set<String> = heard.getValue(room).value

        suspend fun close() {
            seam.close()
            hub.test.runCurrent()
        }
    }

    private companion object {
        val HUB = PeerId("server")
        val ALICE = PeerId("alice")
        val ADA = Principal("account-ada")
        val MALLORY = Principal("account-mallory")

        fun hubTest(body: suspend Hub.() -> Unit) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor])
            Hub(this, InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0))).body()
        }

        /** Collect [seam]'s inbound frame bodies into a set that only grows, so no assertion can hang. */
        fun CoroutineScope.bodies(seam: Seam): StateFlow<Set<String>> {
            val seen = MutableStateFlow(emptySet<String>())
            launch { seam.incoming.collect { frame -> seen.update { it + frame.decodeToString() } } }
            return seen.asStateFlow()
        }
    }
}
