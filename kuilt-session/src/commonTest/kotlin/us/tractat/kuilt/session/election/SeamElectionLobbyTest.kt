@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.SeamReader
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.SessionRole
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAbortsOnMidHandshakeCollapse
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class SeamElectionLobbyTest {
    /** The number the next fake device gets: every store made in a test is a new device, so no two
     * rooms share a key unless a test hands one store to both. */
    private var nextDevice = 0

    private fun factory(loom: InMemoryLoom, scope: CoroutineScope) =
        SeamRoomFactory(loom, scope, clock = { kotlin.time.Instant.fromEpochMilliseconds(0L) }, deviceKeyStore = fakeKeyStore(nextDevice++), actAs = { ActAs.Device }, deviceId = { "test-device" })

    private fun lobby(seam: Seam, loom: InMemoryLoom, scope: CoroutineScope) =
        SeamElectionLobby(reader = SeamReader(seam, scope), factory = factory(loom, scope), scope = scope,
            clock = { kotlin.time.Instant.fromEpochMilliseconds(0L) }, roomKey = null,
            actAs = ActAs.Device, priority = 0,)

    /** A lobby whose only reader failed would hear nothing again, so it lets go of its seam and says why (#4340). */
    @Test
    fun `a lobby whose reader fails tears its seam with the failure as the reason`() = runTest {
        val fake = FakeSeam(selfId = PeerId("peer-1"), initialPeers = setOf(PeerId("peer-1"), PeerId("peer-2")))
        val seam = object : Seam by fake {
            override val incoming: Flow<Swatch> = flow { throw IllegalStateException("stream broke") }
        }
        val l = lobby(seam, InMemoryLoom(), backgroundScope)
        runCurrent()

        val reason = (l.state.value as? SeamState.Torn)?.reason
        assertTrue(
            reason is CloseReason.Error && reason.throwable.message == "stream broke",
            "the lobby's seam tore, carrying the failure: ${l.state.value}",
        )
    }

    @Test
    fun `all peers elect the same lowest-id host`() =
        runTest {
            val loom = InMemoryLoom()
            val s1 = loom.weave(Rendezvous.New(Pattern("g")))
            val s2 = loom.weave(Rendezvous.Existing(InMemoryTag("g")))
            val l1 = lobby(s1, loom, backgroundScope)
            val l2 = lobby(s2, loom, backgroundScope)

            // Both see 2 peers; both elect min(peers). Peer ids are "peer-1","peer-2" (InMemoryLoom).
            val h1 = l1.host.first()
            val h2 = l2.host.first { l2.peers.value.size == 2 }
            assertAll(
                { assertEquals(h1, h2) },
                { assertEquals(electHost(l1.peers.value), h1) },
                { assertEquals(2, l1.peers.value.size) },
            )
            l1.leave(); l2.leave()
        }

    @Test
    fun `host updates when a lower-id peer joins`() =
        runTest {
            val loom = InMemoryLoom()
            val s1 = loom.weave(Rendezvous.New(Pattern("g")))
            val l1 = lobby(s1, loom, backgroundScope)
            assertEquals(s1.selfId, l1.host.first()) // alone → self is host

            val s2 = loom.weave(Rendezvous.Existing(InMemoryTag("g")))
            val l2 = lobby(s2, loom, backgroundScope)
            // host is now min of both; assert both agree once the second peer is visible.
            val settled = l1.host.first { l1.peers.value.size == 2 }
            assertEquals(electHost(setOf(s1.selfId, s2.selfId)), settled)
            l1.leave(); l2.leave()
        }

    @Test
    fun `host start and member awaitRoom form a session with correct roles`() =
        runTest {
            val loom = InMemoryLoom()
            val s1 = loom.weave(Rendezvous.New(Pattern("g")))
            val s2 = loom.weave(Rendezvous.Existing(InMemoryTag("g")))
            val l1 = lobby(s1, loom, backgroundScope)
            val l2 = lobby(s2, loom, backgroundScope)

            // Wait until both see the full 2-peer roster and agree on the host.
            val electedHost = l1.host.first { l1.peers.value.size == 2 }
            l2.host.first { l2.peers.value.size == 2 }

            // The elected host calls start(); the other calls awaitRoom(). Determine which is which.
            val hostLobby = if (l1.selfId == electedHost) l1 else l2
            val memberLobby = if (l1.selfId == electedHost) l2 else l1

            val memberRoomDeferred = async { memberLobby.awaitRoom(memberName = "Member") }
            val hostRoom = hostLobby.start(memberName = "Host", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            val memberRoom = assertIs<ElectionOutcome.Adopted>(memberRoomDeferred.await()).room

            // Both rooms complete their admit handshake: one member each.
            hostRoom.roster.first { it.size == 1 }
            memberRoom.roster.first { it.size == 1 }

            assertAll(
                { assertEquals(SessionRole.Host, hostRoom.role.value) },
                { assertEquals(SessionRole.Joiner, memberRoom.role.value) },
            )
            memberRoom.leave(); hostRoom.leave()
        }

    @Test
    fun `three-peer freeze round admits both members with correct roles`() =
        runTest {
            val loom = InMemoryLoom()
            val s1 = loom.weave(Rendezvous.New(Pattern("g")))
            val s2 = loom.weave(Rendezvous.Existing(InMemoryTag("g")))
            val s3 = loom.weave(Rendezvous.Existing(InMemoryTag("g")))
            val lobbies = listOf(s1, s2, s3).map { lobby(it, loom, backgroundScope) }

            // All three see the full 3-peer roster and elect the same lowest-id host.
            val electedHost = lobbies[0].host.first { lobbies[0].peers.value.size == 3 }
            lobbies.forEach { it.host.first { _ -> it.peers.value.size == 3 } }

            val hostLobby = lobbies.first { it.selfId == electedHost }
            val memberLobbies = lobbies.filter { it.selfId != electedHost }

            // Both members await concurrently; the host runs the freeze round. The Commit must reach
            // BOTH members (the multi-member path the single-member test cannot exercise).
            val memberRooms = memberLobbies.map { async { it.awaitRoom(memberName = it.selfId.value) } }
            val hostRoom = hostLobby.start(memberName = "Host", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            val rooms = memberRooms.map { assertIs<ElectionOutcome.Adopted>(it.await()).room }

            // Host admits both members; each member sees host + the other member.
            hostRoom.roster.first { it.size == 2 }
            rooms.forEach { it.roster.first { r -> r.size == 2 } }

            assertAll(
                { assertEquals(SessionRole.Host, hostRoom.role.value) },
                { assertEquals(SessionRole.Joiner, rooms[0].role.value) },
                { assertEquals(SessionRole.Joiner, rooms[1].role.value) },
            )
            rooms.forEach { it.leave() }
            hostRoom.leave()
        }

    @Test
    fun `start from a non-host peer throws`() =
        runTest {
            val loom = InMemoryLoom()
            val s1 = loom.weave(Rendezvous.New(Pattern("g")))
            val s2 = loom.weave(Rendezvous.Existing(InMemoryTag("g")))
            val l1 = lobby(s1, loom, backgroundScope)
            val l2 = lobby(s2, loom, backgroundScope)

            val electedHost = l1.host.first { l1.peers.value.size == 2 }
            l2.host.first { l2.peers.value.size == 2 }
            val nonHost = if (l1.selfId == electedHost) l2 else l1
            assertFailsWith<NotElectedHostException> { nonHost.start(admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())) }
            l1.leave(); l2.leave()
        }

    @Test
    fun `member awaitRoom reports Torn when the seam tears mid-2PC`() =
        runTest {
            // self is the member (higher id); "peer-a" is the elected host (lower id).
            val self = PeerId("peer-b")
            val hostId = PeerId("peer-a")
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, hostId))
            val l = lobby(seam, InMemoryLoom(), backgroundScope)
            assertEquals(hostId, l.host.first()) // self is a member, so awaitRoom is the right call

            // Capture awaitRoom's outcome via a caught launch so a thrown exception is delivered
            // through [outcome] rather than propagating to (and cancelling) the test scope.
            val outcome = CompletableDeferred<ElectionOutcome>()
            val driver = launch {
                try {
                    outcome.complete(l.awaitRoom(memberName = "Member"))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    outcome.completeExceptionally(e)
                }
            }
            runCurrent() // let awaitRoom subscribe to lobbyMessages before we deliver the Freeze

            // Drive to mid-2PC: deliver the host's Freeze; the member acks and awaits the Commit.
            seam.deliver(hostId, LobbyMessage.encode(LobbyMessage.Freeze(hostId.value, setOf(hostId.value, self.value), 1L)))
            runCurrent()

            // The co-elector vanishes mid-handshake: a 2-peer peerMesh latches Torn when its last link
            // drops. awaitRoom must surface that terminally, not suspend past the commit timeout forever.
            seam.removePeer(hostId)
            seam.tear(CloseReason.Unreachable)

            assertIs<ElectionOutcome.Torn>(withTimeout(5.seconds) { outcome.await() })
            driver.cancel()
        }

    @Test
    fun `host start throws LobbyTornException when the seam tears mid-2PC`() =
        runTest {
            // self is the elected host (lower id); "peer-z" is the awaited member (higher id).
            val self = PeerId("peer-a")
            val memberId = PeerId("peer-z")
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, memberId))
            val l = lobby(seam, InMemoryLoom(), backgroundScope)
            assertEquals(self, l.host.first()) // self is the elected host, so start is the right call

            val room = CompletableDeferred<Room>()
            val driver = launch {
                try {
                    room.complete(l.start(memberName = "Host", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    room.completeExceptionally(e)
                }
            }
            runCurrent() // let start broadcast the Freeze and await the member's FreezeAck

            // The only member vanishes mid-freeze-round: the seam tears rather than the host silently
            // committing a solo room (matchmaking has no game with one peer).
            seam.removePeer(memberId)
            seam.tear(CloseReason.Unreachable)

            assertFailsWith<LobbyTornException> { withTimeout(5.seconds) { room.await() } }
            driver.cancel()
        }

    // The hardware failure (#1466): membership drains but the seam stays Woven — peers drops to
    // {self} and host.value recomputes to self, yet state never latches Torn. This is DISTINCT from
    // a transport tear (which latches Torn under both ends). FakeSeam.removePeer models the drain
    // exactly (drops _peers, leaves state Woven; NO tear). Both cases are expressed through the
    // reusable `assertAbortsOnMidHandshakeCollapse` invariant (kuilt-test): launch the establishment
    // await, drain the co-elector mid-handshake, and assert it throws LobbyTornException within a
    // bound — never suspends forever. That is the net #1466 shipped past.

    @Test
    fun `member awaitRoom aborts on a mid-handshake membership drain without a seam tear`() =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val self = PeerId("peer-z")
            val hostId = PeerId("peer-a")
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, hostId))
            val l = lobby(seam, InMemoryLoom(), backgroundScope)
            assertEquals(hostId, l.host.first()) // self is a member, so awaitRoom is the right call

            // awaitRoom RETURNS the collapse (ElectionOutcome.Torn) rather than throwing it (#1483),
            // so re-express it as the throw the shared invariant asserts. The property under test is
            // unchanged: it must resolve within the bound, never suspend forever.
            assertAbortsOnMidHandshakeCollapse<LobbyTornException>(seam, drainedPeer = hostId) {
                val outcome = l.awaitRoom(memberName = "Member")
                if (outcome is ElectionOutcome.Torn) throw LobbyTornException(outcome.reason)
            }
        }

    @Test
    fun `host start aborts on a mid-handshake membership drain without a seam tear`() =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            // The host must surface a retryable signal, not silently commit a solo room (the #1468
            // host bug, which a transport-tear test masks because nw publishes peers→{self} before
            // any Torn latch — here there is no Torn at all).
            val self = PeerId("peer-a")
            val memberId = PeerId("peer-z")
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, memberId))
            val l = lobby(seam, InMemoryLoom(), backgroundScope)
            assertEquals(self, l.host.first()) // self is the elected host, so start is the right call

            assertAbortsOnMidHandshakeCollapse<LobbyTornException>(seam, drainedPeer = memberId) {
                l.start(memberName = "Host", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            }
        }

    // The #1478/#1480 silent-dead-peer condition: a co-elector goes UNREACHABLE-BUT-PRESENT — it
    // stops answering heartbeat pings, yet `seam.peers` never drops it and `seam.state` never latches
    // Torn (a path-lost `waiting` nw connection that fires no close). Every set-based abort (the Torn
    // watcher, the membership-drain signals) is structurally blind: the member waits for a Freeze
    // forever. Only the lobby-layer heartbeat detector catches silence. Assert awaitRoom aborts with
    // LobbyTornException INSIDE the freeze/commit window rather than hanging.
    @Test
    fun `member awaitRoom aborts via heartbeat when the elected host goes silent but stays present`() =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val self = PeerId("peer-z")
            val hostId = PeerId("peer-a")
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, hostId))
            // Virtual-time clock so the detector's silence accounting advances under runTest.
            val clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
            val l = SeamElectionLobby(
                reader = SeamReader(seam, backgroundScope),
                factory = SeamRoomFactory(InMemoryLoom(), backgroundScope, clock = clock, deviceKeyStore = fakeKeyStore(nextDevice++), actAs = { ActAs.Device }, deviceId = { "test-device" }),
                scope = backgroundScope,
                clock = clock,
                roomKey = null,
                actAs = ActAs.Device,
                priority = 0,
            )
            assertEquals(hostId, l.host.first()) // self is a member → awaitRoom is the right call

            // Capture awaitRoom's outcome via a caught launch so a thrown exception is delivered
            // through [outcome] rather than cancelling the test scope.
            val outcome = CompletableDeferred<ElectionOutcome>()
            val driver = launch {
                try {
                    outcome.complete(l.awaitRoom(memberName = "Member"))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    outcome.completeExceptionally(e)
                }
            }

            // Never deliver a Freeze and never answer a heartbeat ping — the host is present-but-silent.
            // peers stays {self, host}; state stays Woven. The detector accumulates silence and fires
            // PeerLost, mapped onto the existing collapse abort.
            assertIs<ElectionOutcome.Torn>(outcome.await())
            assertTrue(
                testScheduler.currentTime in 3_000..9_999,
                "heartbeat abort must land past a transient blip and inside the 10s freeze/commit " +
                    "window, was ${testScheduler.currentTime}ms",
            )
            driver.cancel()
        }

    @Test
    fun `awaitRoom monitors the replacement host until it goes silent`() = runTest {
        val self = PeerId("peer-z")
        val oldHost = PeerId("peer-a")
        val newHost = PeerId("peer-b")
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, oldHost, newHost))
        val clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        val l = SeamElectionLobby(SeamReader(seam, backgroundScope), factory(InMemoryLoom(), backgroundScope), backgroundScope, clock, null, actAs = ActAs.Device, priority = 0)
        val outcome = backgroundScope.async { l.awaitRoom() }
        runCurrent()
        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(seam.directed.any { it.first == oldHost }, "old host detector must be running")

        seam.removePeer(oldHost)
        runCurrent()
        assertEquals(newHost, l.host.value)
        // Keep the replacement alive past the retired detector's reconnect window. A stale
        // detector would report the departed host lost even though this host is healthy.
        repeat(7) {
            seam.deliver(newHost, byteArrayOf(0))
            runCurrent()
            advanceTimeBy(1.seconds)
            runCurrent()
        }
        assertAll(
            { assertFalse(outcome.isCompleted, "departed host must not abort the replacement's election") },
            { assertTrue(seam.directed.any { it.first == newHost }, "replacement host must be monitored") },
        )

        // Now withhold all traffic while keeping the replacement in the Woven roster.
        advanceTimeBy(7.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(self, newHost), seam.peers.value) },
            { assertEquals(SeamState.Woven, seam.state.value) },
            { assertTrue(outcome.isCompleted, "silent replacement host must end awaitRoom") },
        )
        assertEquals(ElectionOutcome.Torn(CloseReason.Unreachable), outcome.await())
    }

    @Test
    fun `awaitRoom entered as self host monitors a later lower-id host`() = runTest {
        val self = PeerId("peer-z")
        val laterHost = PeerId("peer-a")
        val seam = FakeSeam(selfId = self)
        val clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        val l = SeamElectionLobby(SeamReader(seam, backgroundScope), factory(InMemoryLoom(), backgroundScope), backgroundScope, clock, null, actAs = ActAs.Device, priority = 0)
        val outcome = backgroundScope.async { l.awaitRoom() }
        runCurrent()
        advanceTimeBy(7.seconds)
        runCurrent()
        assertAll(
            { assertFalse(outcome.isCompleted, "initial self host must keep waiting without a deadline") },
            { assertTrue(seam.directed.isEmpty(), "self must not get a heartbeat detector") },
        )

        seam.addPeer(laterHost)
        runCurrent()
        assertEquals(laterHost, l.host.value)
        advanceTimeBy(7.seconds)
        runCurrent()
        assertAll(
            { assertEquals(SeamState.Woven, seam.state.value) },
            { assertTrue(outcome.isCompleted, "later silent host must end awaitRoom") },
        )
        assertEquals(ElectionOutcome.Torn(CloseReason.Unreachable), outcome.await())
    }

    @Test
    fun `awaitRoom retires old host detectors and cancellation stops the current detector`() = runTest {
        val self = PeerId("peer-z")
        val oldHost = PeerId("peer-b")
        val newHost = PeerId("peer-a")
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, oldHost))
        val clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        val l = SeamElectionLobby(SeamReader(seam, backgroundScope), factory(InMemoryLoom(), backgroundScope), backgroundScope, clock, null, actAs = ActAs.Device, priority = 0)
        val outcome = backgroundScope.async { l.awaitRoom() }
        runCurrent()
        advanceTimeBy(1.seconds)
        runCurrent()
        assertTrue(seam.directed.any { it.first == oldHost }, "old host detector must be running")

        // Leave the old host present: a leaked detector could still send to it and answer pings. The
        // lobby itself answers each ping below once (#2995), so a leak reads as anything beyond that pong.
        seam.addPeer(newHost)
        runCurrent()
        val oldFrames = seam.directed.count { it.first == oldHost }
        seam.deliver(oldHost, "kuilt.heartbeat.ping".encodeToByteArray())
        runCurrent()
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(newHost, l.host.value)
        val oldFramesAfterReplacement = seam.directed.count { it.first == oldHost }
        val currentDetectorSent = seam.directed.any { it.first == newHost }

        outcome.cancelAndJoin()
        val framesAfterCancel = seam.directed.size
        seam.deliver(newHost, "kuilt.heartbeat.ping".encodeToByteArray())
        runCurrent()
        advanceTimeBy(2.seconds)
        runCurrent()
        assertAll(
            { assertEquals(oldFrames + 1, oldFramesAfterReplacement, "retired detector must neither ping nor pong") },
            { assertTrue(currentDetectorSent, "current detector must send pings") },
            { assertTrue(outcome.isCancelled) },
            { assertEquals(framesAfterCancel + 1, seam.directed.size, "cancelled detector must neither ping nor pong") },
        )
    }

    @Test
    fun `state reflects the underlying seam's lifecycle`() =
        runTest {
            val seam = FakeSeam(selfId = PeerId("peer-a"))
            val l = lobby(seam, InMemoryLoom(), backgroundScope)
            assertEquals(SeamState.Woven, l.state.value)

            seam.tear(CloseReason.Unreachable)
            assertEquals(SeamState.Torn(CloseReason.Unreachable), l.state.value)
        }

    @Test
    fun `lone host starts immediately with an empty roster`() =
        runTest {
            val loom = InMemoryLoom()
            val s1 = loom.weave(Rendezvous.New(Pattern("g")))
            val l1 = lobby(s1, loom, backgroundScope)
            val room = l1.start(memberName = "Solo", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())) // no members → immediate commit
            assertEquals(SessionRole.Host, room.role.value)
            room.leave()
        }
}
