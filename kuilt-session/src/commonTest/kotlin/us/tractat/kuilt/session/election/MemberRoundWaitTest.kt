@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamReader
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The member's wait between its `FreezeAck` and the host's next round frame, read from the lobby's
 * `hostRounds` latch. Three peers, so the host leaving for a moment elects the third peer rather than
 * this one, and no collapse signal ends the election in its place: `peer-a` hosts, `peer-b` is the
 * peer elected while `peer-a` is gone, and this lobby is `peer-c`.
 */
class MemberRoundWaitTest {
    private val self = PeerId("peer-c")
    private val hostId = PeerId("peer-a")
    private val third = PeerId("peer-b")
    private val newcomer = PeerId("peer-0")
    private val roster = setOf(hostId.value, third.value, self.value)

    private fun lobby(seam: FakeSeam, scope: CoroutineScope, commitTimeout: Duration = 10.seconds) =
        SeamElectionLobby(
            reader = SeamReader(seam, scope),
            factory = SeamRoomFactory(
                InMemoryLoom(), scope, clock = { Instant.fromEpochMilliseconds(0L) },
                deviceKeyStore = fakeKeyStore(0), actAs = { ActAs.Device }, deviceId = { "test-device" },
            ),
            scope = scope, clock = { Instant.fromEpochMilliseconds(0L) }, roomKey = null,
            actAs = ActAs.Device, priority = 0, commitTimeout = commitTimeout,
        )

    private fun FakeSeam.ackedEpochs(): List<Long> =
        broadcasts.mapNotNull { (LobbyMessage.decode(it) as? LobbyMessage.FreezeAck)?.epoch }

    @Test
    fun `a Commit latched before its host briefly leaves the roster still adopts`() = runTest {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, hostId, third))
        val member = lobby(seam, backgroundScope)
        val outcome = async { member.awaitRoom(memberName = "Member") }
        runCurrent() // awaitRoom runs before any frame lands, so this test does not lean on #4252
        seam.deliver(hostId, LobbyMessage.encode(LobbyMessage.Freeze(hostId.value, roster, 1L)))
        runCurrent()
        val ackedBeforeCommit = seam.ackedEpochs()

        // The Commit is latched, then the host drops out of `peers` before the commit wait reads it.
        seam.deliver(hostId, LobbyMessage.encode(LobbyMessage.Commit(hostId.value, 1L)))
        seam.removePeer(hostId)
        runCurrent()
        seam.addPeer(hostId)
        runCurrent()
        val completed = outcome.isCompleted
        val result = if (completed) outcome.await() else null
        outcome.cancel()
        member.leave()

        assertAll(
            { assertEquals(listOf(1L), ackedBeforeCommit, "rig: the member acked round 1 before the Commit") },
            { assertIs<ElectionOutcome.Adopted>(result, "the member adopts on the latched Commit (completed=$completed)") },
        )
    }

    @Test
    fun `a Commit for the acked round that lands after commitTimeout still adopts`() = runTest {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, hostId, third))
        // Shorter than the lobby heartbeat's ~6 s to PeerLost, so the silent fake host is not reported lost.
        val member = lobby(seam, backgroundScope, commitTimeout = 1.seconds)
        val outcome = async { member.awaitRoom(memberName = "Member") }
        runCurrent() // awaitRoom runs before any frame lands, so this test does not lean on #4252
        seam.deliver(hostId, LobbyMessage.encode(LobbyMessage.Freeze(hostId.value, roster, 1L)))
        runCurrent()
        // A peer with a lower id arrives and is elected, so once the commit wait gives up the member
        // has no Freeze to take and waits for the next round with the acked one unresolved.
        seam.addPeer(newcomer)
        advanceTimeBy(1.5.seconds)
        runCurrent()
        val waitingAfterTimeout = !outcome.isCompleted
        val ackedAfterTimeout = seam.ackedEpochs()

        seam.deliver(hostId, LobbyMessage.encode(LobbyMessage.Commit(hostId.value, 1L)))
        runCurrent()
        val completed = outcome.isCompleted
        val result = if (completed) outcome.await() else null
        outcome.cancel()
        member.leave()

        assertAll(
            { assertEquals(true, waitingAfterTimeout, "rig: the commit wait timed out with the member still waiting") },
            { assertEquals(listOf(1L), ackedAfterTimeout, "rig: round 1 acked once, not re-acked under a new host") },
            { assertIs<ElectionOutcome.Adopted>(result, "the late Commit of the acked round adopts (completed=$completed)") },
        )
    }

    @Test
    fun `after commitTimeout with the host's round unchanged the member acks the same epoch again`() = runTest {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, hostId, third))
        val member = lobby(seam, backgroundScope, commitTimeout = 1.seconds)
        val outcome = async { member.awaitRoom(memberName = "Member") }
        runCurrent() // awaitRoom runs before any frame lands, so this test does not lean on #4252
        seam.deliver(hostId, LobbyMessage.encode(LobbyMessage.Freeze(hostId.value, roster, 1L)))
        runCurrent()
        val ackedBeforeTimeout = seam.ackedEpochs()
        advanceTimeBy(1.5.seconds)
        runCurrent()
        val ackedAfterTimeout = seam.ackedEpochs()
        outcome.cancel()
        member.leave()

        assertAll(
            { assertEquals(listOf(1L), ackedBeforeTimeout, "rig: round 1 acked once before the timeout") },
            { assertEquals(listOf(1L, 1L), ackedAfterTimeout, "the unchanged round is acked again") },
        )
    }

    @Test
    fun `a Freeze that overtook its host's Priority is acked when the Priority lands`() = runTest {
        // Two peers: before the Priority lands this lobby elects itself, so it cannot take the Freeze.
        val highHost = PeerId("peer-z")
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, highHost))
        val member = lobby(seam, backgroundScope)
        val outcome = async { member.awaitRoom(memberName = "Member") }
        runCurrent() // awaitRoom runs before any frame lands, so this test does not lean on #4252
        seam.deliver(highHost, LobbyMessage.encode(LobbyMessage.Freeze(highHost.value, setOf(highHost.value, self.value), 1L)))
        runCurrent()
        val ackedBeforePriority = seam.ackedEpochs()
        seam.deliver(highHost, LobbyMessage.encode(LobbyMessage.Priority(5)))
        runCurrent()
        val ackedAfterPriority = seam.ackedEpochs()
        outcome.cancel()
        member.leave()

        assertAll(
            { assertEquals(emptyList(), ackedBeforePriority, "rig: the Freeze is not taken before its host is elected") },
            { assertEquals(listOf(1L), ackedAfterPriority, "the Freeze is acked once the Priority elects its host") },
        )
    }
}
