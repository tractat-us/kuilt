@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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
import kotlin.time.Instant

/**
 * #4252: the member path reads each host's newest round frame from a latch, so what landed before
 * `awaitRoom` counts. A round that already ended before `awaitRoom` (its `Reopen` or `Commit` landed
 * too) must not be acked, and the host's next `Freeze` is acked the moment it lands, with no virtual
 * time passing. Frames are delivered before `awaitRoom` is called, with no `runCurrent()` crutch.
 */
class HostRoundLatchTest {
    private val self = PeerId("peer-b")
    private val hostId = PeerId("peer-a")
    private val roster = setOf(hostId.value, self.value)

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

    private fun ended(roundEnd: LobbyMessage) = runTest {
        val seam = FakeSeam(selfId = self, initialPeers = setOf(self, hostId))
        val member = lobby(seam, backgroundScope)
        seam.deliver(hostId, LobbyMessage.encode(LobbyMessage.Freeze(hostId.value, roster, 1L)))
        seam.deliver(hostId, LobbyMessage.encode(roundEnd))
        runCurrent()

        val waiting = launch { member.awaitRoom(memberName = "Member") }
        runCurrent()
        val ackedBeforeRoundTwo = seam.ackedEpochs()

        seam.deliver(hostId, LobbyMessage.encode(LobbyMessage.Freeze(hostId.value, roster, 2L)))
        runCurrent()
        val ackedAfterRoundTwo = seam.ackedEpochs()
        waiting.cancel()
        member.leave()

        assertAll(
            {
                assertEquals(
                    emptyList(), ackedBeforeRoundTwo,
                    "round 1 ended with $roundEnd before awaitRoom, so its Freeze must not be acked",
                )
            },
            { assertEquals(listOf(2L), ackedAfterRoundTwo, "round 2's Freeze is acked as it lands") },
        )
    }

    @Test
    fun `a Freeze whose Reopen landed before awaitRoom is not acked`() =
        ended(LobbyMessage.Reopen(1L))

    @Test
    fun `a Freeze whose Commit landed before awaitRoom is not acked`() =
        ended(LobbyMessage.Commit(hostId.value, 1L))
}
