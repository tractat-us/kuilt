@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.MembershipEvent
import us.tractat.kuilt.session.SeamReader
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A host that is slow to read its device key keeps its members (#4331). They still watch its lobby's
 * heartbeat then, because `Commit` has not gone out, so the lobby must answer until the key is read.
 */
class SlowHostKeyTest {

    @Test
    fun `a member outlasts a host key read longer than the lobby heartbeat allows`() = runTest {
        val loom = InMemoryLoom()
        val hostKeys = SlowKeys(fakeKeyStore(0), KEY_READ)
        val hostLobby = lobby(loom.weave(Rendezvous.New(Pattern(ROOM))), loom, hostKeys)
        val memberLobby = lobby(loom.weave(Rendezvous.Existing(InMemoryTag(ROOM))), loom, fakeKeyStore(1))
        hostLobby.peers.first { it.size == 2 }
        memberLobby.peers.first { it.size == 2 }

        val memberOutcome = async { memberLobby.awaitRoom(memberName = "Member") }
        val hostRoom = hostLobby.start(memberName = "Host", admission = openHost())
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await(), "the member must not give the host up").room
        val memberSaw = memberRoom.events.first { it is MembershipEvent.Joined || it is MembershipEvent.AdmissionFailed }

        assertAll(
            { assertIs<MembershipEvent.Joined>(memberSaw, "the member is admitted") },
            { assertEquals(1, hostRoom.roster.value.size, "the host's roster") },
            { assertEquals(1, hostKeys.reads, "rig: the slow key was read once") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }

    @Test
    fun `cancelling start during the key read leaves a lobby that can start again`() = runTest {
        val loom = InMemoryLoom()
        val hostKeys = SlowKeys(fakeKeyStore(0), KEY_READ)
        val hostLobby = lobby(loom.weave(Rendezvous.New(Pattern(ROOM))), loom, hostKeys)
        val memberLobby = lobby(loom.weave(Rendezvous.Existing(InMemoryTag(ROOM))), loom, fakeKeyStore(1))
        hostLobby.peers.first { it.size == 2 }
        memberLobby.peers.first { it.size == 2 }
        val memberOutcome = async { memberLobby.awaitRoom(memberName = "Member") }
        val first = backgroundScope.async { hostLobby.start(memberName = "Host", admission = openHost()) }
        delay(1.seconds)
        assertEquals(1, hostKeys.reads, "rig: cancelled inside the key read")
        first.cancelAndJoin()
        delay(KEY_READ)

        val hostRoom = hostLobby.start(memberName = "Host", admission = openHost())
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await(), "the lobby kept answering the member").room
        val memberSaw = memberRoom.events.first { it is MembershipEvent.Joined || it is MembershipEvent.AdmissionFailed }

        assertIs<MembershipEvent.Joined>(memberSaw, "the second start admits the member")
        memberRoom.leave()
        hostRoom.leave()
    }

    @Test
    fun `a member that leaves during the key read does not cost the one that stays`() = runTest {
        val loom = InMemoryLoom()
        val hostLobby = lobby(loom.weave(Rendezvous.New(Pattern(ROOM))), loom, SlowKeys(fakeKeyStore(0), KEY_READ))
        val staying = lobby(loom.weave(Rendezvous.Existing(InMemoryTag(ROOM))), loom, fakeKeyStore(1))
        val leaving = lobby(loom.weave(Rendezvous.Existing(InMemoryTag(ROOM))), loom, fakeKeyStore(2))
        hostLobby.peers.first { it.size == 3 }
        val stayed = async { staying.awaitRoom(memberName = "Stays") }
        val left = backgroundScope.async { leaving.awaitRoom(memberName = "Leaves") }
        val starting = async { hostLobby.start(memberName = "Host", admission = openHost()) }
        delay(1.seconds)
        left.cancelAndJoin()
        leaving.leave()

        val hostRoom = starting.await()
        val memberRoom = assertIs<ElectionOutcome.Adopted>(stayed.await(), "the member that stayed").room
        val memberSaw = memberRoom.events.first { it is MembershipEvent.Joined || it is MembershipEvent.AdmissionFailed }

        assertAll(
            { assertIs<MembershipEvent.Joined>(memberSaw, "the member that stayed is admitted") },
            { assertEquals(1, hostRoom.roster.value.size, "the host's roster") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }

    @Test
    fun `the only member leaving during the key read ends the start`() = runTest {
        val loom = InMemoryLoom()
        val hostLobby = lobby(loom.weave(Rendezvous.New(Pattern(ROOM))), loom, SlowKeys(fakeKeyStore(0), KEY_READ))
        val memberLobby = lobby(loom.weave(Rendezvous.Existing(InMemoryTag(ROOM))), loom, fakeKeyStore(1))
        hostLobby.peers.first { it.size == 2 }
        val starting = backgroundScope.async { runCatchingCancellable { hostLobby.start(memberName = "Host", admission = openHost()) } }
        delay(1.seconds)
        memberLobby.leave()

        assertIs<LobbyTornException>(starting.await().exceptionOrNull(), "no room for nobody")
        hostLobby.leave()
    }

    @Test
    fun `a seam that tears during the key read ends the start`() = runTest {
        val loom = InMemoryLoom()
        val hostSeam = loom.weave(Rendezvous.New(Pattern(ROOM)))
        val hostLobby = lobby(hostSeam, loom, SlowKeys(fakeKeyStore(0), KEY_READ))
        val memberLobby = lobby(loom.weave(Rendezvous.Existing(InMemoryTag(ROOM))), loom, fakeKeyStore(1))
        hostLobby.peers.first { it.size == 2 }
        val starting = backgroundScope.async { runCatchingCancellable { hostLobby.start(memberName = "Host", admission = openHost()) } }
        delay(1.seconds)
        hostSeam.close()

        assertIs<LobbyTornException>(starting.await().exceptionOrNull(), "a torn seam has no room")
        memberLobby.leave()
    }

    /** A store's own timeout is a cancellation, but not of [ElectionLobby.start]: it must still end it. */
    @Test
    fun `a key read that times itself out ends the start`() = runTest {
        val loom = InMemoryLoom()
        val keys = object : DeviceKeyStore by fakeKeyStore(0) {
            override suspend fun deviceKey(): DeviceKey = withTimeout(2.seconds) { awaitCancellation() }
        }
        val hostLobby = lobby(loom.weave(Rendezvous.New(Pattern(ROOM))), loom, keys)

        val ended = withTimeoutOrNull(KEY_READ) {
            assertFailsWith<TimeoutCancellationException> { hostLobby.start(memberName = "Host", admission = openHost()) }
        }

        assertNotNull(ended, "start must not wait for a key that will never come")
        hostLobby.leave()
    }

    /** The same wait on the other side of the room opening (#4334): an open room answers only who it admitted. */
    @Test
    fun `a Commit that takes 8 s to go out still reaches the member`() = runTest {
        val loom = InMemoryLoom()
        val raw = loom.weave(Rendezvous.New(Pattern(ROOM)))
        val slowCommit = object : Seam by raw {
            override suspend fun broadcast(payload: ByteArray) {
                if (LobbyMessage.decode(payload) is LobbyMessage.Commit) delay(8.seconds)
                raw.broadcast(payload)
            }
        }
        val hostLobby = lobby(slowCommit, loom, fakeKeyStore(0))
        val memberLobby = lobby(loom.weave(Rendezvous.Existing(InMemoryTag(ROOM))), loom, fakeKeyStore(1))
        hostLobby.peers.first { it.size == 2 }
        val memberOutcome = async { memberLobby.awaitRoom(memberName = "Member") }
        val hostRoom = hostLobby.start(memberName = "Host", admission = openHost())

        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await(), "the member must not give the host up").room
        memberRoom.leave()
        hostRoom.leave()
    }

    /** The clock follows virtual time: the lobby's heartbeat detectors read it. */
    private fun TestScope.lobby(seam: Seam, loom: InMemoryLoom, keys: DeviceKeyStore): ElectionLobby {
        val clock = { Instant.fromEpochMilliseconds(currentTime) }
        return SeamElectionLobby(
            reader = SeamReader(seam, backgroundScope),
            factory = SeamRoomFactory(
                loom, backgroundScope, clock = clock, deviceKeyStore = keys, actAs = { ActAs.Device }, deviceId = { "test-device" },
            ),
            scope = backgroundScope, clock = clock, roomKey = null, actAs = ActAs.Device, priority = 0,
        )
    }

    private fun openHost() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    private class SlowKeys(private val inner: DeviceKeyStore, private val wait: Duration) : DeviceKeyStore by inner {
        var reads = 0
            private set

        override suspend fun deviceKey(): DeviceKey {
            reads++
            delay(wait)
            return inner.deviceKey()
        }
    }

    private companion object {
        const val ROOM = "g"

        /** Past the lobby's 3 s heartbeat timeout plus its 3 s window, and past the 10 s commit wait. */
        val KEY_READ = 12.seconds
    }
}
