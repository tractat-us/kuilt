@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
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
    private val roster = setOf(hostId.value, third.value, self.value)

    private fun lobby(seam: FakeSeam, scope: CoroutineScope) =
        SeamElectionLobby(
            seam = seam,
            factory = SeamRoomFactory(
                InMemoryLoom(), scope, clock = { Instant.fromEpochMilliseconds(0L) },
                deviceKeyStore = fakeKeyStore(0), actAs = { ActAs.Device }, deviceId = { "test-device" },
            ),
            scope = scope, clock = { Instant.fromEpochMilliseconds(0L) }, roomKey = null,
            actAs = ActAs.Device, priority = 0,
        )

    private fun FakeSeam.ackedEpochs(): List<Long> =
        broadcasts.mapNotNull { (LobbyMessage.decode(it) as? LobbyMessage.FreezeAck)?.epoch }

    @Test
    fun `a Commit latched before its host briefly leaves the roster still adopts`() = runTest {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, hostId, third))
        val member = lobby(seam, backgroundScope)
        val outcome = async { member.awaitRoom(memberName = "Member") }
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
}
