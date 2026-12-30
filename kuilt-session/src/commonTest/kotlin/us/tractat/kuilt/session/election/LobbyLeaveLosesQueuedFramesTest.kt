@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.virtualClock
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.identifiedLoomPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What [ElectionLobby.leave] does to a frame the lobby itself has just sent (#4534).
 *
 * It closes the seam without waiting, so a frame the transport has not taken yet is lost. The app cannot
 * flush first, because a lobby has no `flush`. Each loss has a control beside it, where the transport takes
 * the frame before the leave and it arrives, so the loss is the close's doing and not the rig's.
 *
 * The far end is a bare seam rather than a second lobby, so a test reads exactly which frames crossed.
 */
class LobbyLeaveLosesQueuedFramesTest {

    @Test
    fun `a FreezeAck still queued when a member leaves is lost`() = lobbyTest {
        assertEquals(emptyList(), acksHeardByTheHost(releaseBeforeLeaving = false))
    }

    @Test
    fun `a FreezeAck the transport took before the member leaves arrives`() = lobbyTest {
        assertEquals(listOf(LobbyMessage.FreezeAck("host", FREEZE_EPOCH)), acksHeardByTheHost(releaseBeforeLeaving = true))
    }

    @Test
    fun `a Reopen still queued when a host leaves is lost`() = lobbyTest {
        assertEquals(emptyList(), reopensHeardByTheMember(releaseBeforeLeaving = false))
    }

    @Test
    fun `a Reopen the transport took before the host leaves arrives`() = lobbyTest {
        assertEquals(listOf(LobbyMessage.Reopen(1)), reopensHeardByTheMember(releaseBeforeLeaving = true))
    }

    private fun lobbyTest(body: suspend TestScope.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    /** The app's lobby under test, the bare seam at the far end, and what that end has read. */
    private class Rig(val lobby: ElectionLobby, val far: Seam, val nearEnd: HoldableConnection, val heard: List<LobbyMessage>)

    private suspend fun TestScope.rig(lobbyHosts: Boolean): Rig {
        val (hostEnd, joinerEnd) = connectionPair()
        val nearEnd = HoldableConnection(if (lobbyHosts) hostEnd else joinerEnd)
        val (hostLoom, joinerLoom) =
            identifiedLoomPair(if (lobbyHosts) nearEnd to joinerEnd else hostEnd to nearEnd)
        val lobby = lobbyOver(if (lobbyHosts) hostLoom else joinerLoom)
        val far = if (lobbyHosts) joinerLoom.join(InMemoryTag("table")) else hostLoom.host(Pattern("table"))
        val heard = mutableListOf<LobbyMessage>()
        backgroundScope.launch {
            far.incoming.collect { frame ->
                // A lobby gives up on a peer that answers no pings, before its freeze round times out.
                if (frame.decodeToString().startsWith(HeartbeatPartitionDetector.PING_PREFIX)) {
                    far.broadcast(HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray())
                }
                LobbyMessage.decode(frame.toByteArray())?.let { heard += it }
            }
        }
        runCurrent()
        return Rig(lobby, far, nearEnd, heard)
    }

    private suspend fun TestScope.lobbyOver(loom: Loom): ElectionLobby =
        SeamRoomFactory(loom, backgroundScope, virtualClock(), fakeKeyStore(0), actAs = { ActAs.Device }, deviceId = { "device-0" })
            .electLobby(Pattern("table"), priority = 0)

    private suspend fun TestScope.acksHeardByTheHost(releaseBeforeLeaving: Boolean): List<LobbyMessage> {
        val rig = rig(lobbyHosts = false)
        rig.nearEnd.hold()
        val electing = backgroundScope.launch { rig.lobby.awaitRoom() }
        runCurrent()
        rig.far.broadcast(LobbyMessage.encode(LobbyMessage.Freeze("host", setOf("host", "joiner"), FREEZE_EPOCH)))
        runCurrent()
        return rig.leaveWithOneSendHeld(this, releaseBeforeLeaving) { electing.cancelAndJoin() }
            .filterIsInstance<LobbyMessage.FreezeAck>()
    }

    private suspend fun TestScope.reopensHeardByTheMember(releaseBeforeLeaving: Boolean): List<LobbyMessage> {
        val rig = rig(lobbyHosts = true)
        val electing = backgroundScope.launch { rig.lobby.start(admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())) }
        runCurrent()
        assertEquals(1, rig.heard.count { it is LobbyMessage.Freeze }, "rig: the first round went out")
        // Nobody acknowledges, so the round is reopened when the lobby's freeze timeout ends.
        delay(FREEZE_TIMEOUT - 100.milliseconds)
        rig.nearEnd.hold()
        delay(100.milliseconds)
        runCurrent()
        return rig.leaveWithOneSendHeld(this, releaseBeforeLeaving) { electing.cancelAndJoin() }
            .filterIsInstance<LobbyMessage.Reopen>()
    }

    private suspend fun Rig.leaveWithOneSendHeld(
        test: TestScope,
        releaseBeforeLeaving: Boolean,
        stopElecting: suspend () -> Unit,
    ): List<LobbyMessage> {
        val parked = nearEnd.parkedSends
        val heardBefore = heard.size
        stopElecting()
        if (releaseBeforeLeaving) {
            nearEnd.releaseAll()
            test.runCurrent()
        }
        val leftAt = test.testScheduler.currentTime
        lobby.leave()
        val waitedMs = test.testScheduler.currentTime - leftAt
        nearEnd.releaseAll()
        test.runCurrent()
        assertAll(
            { assertEquals(1, parked, "rig: a send was stuck at the transport") },
            { assertEquals(0, waitedMs, "the leave did not wait") },
        )
        return heard.drop(heardBefore)
    }

    private companion object {
        const val FREEZE_EPOCH = 7L

        /** [SeamElectionLobby]'s default. */
        val FREEZE_TIMEOUT = 10.seconds
    }
}
