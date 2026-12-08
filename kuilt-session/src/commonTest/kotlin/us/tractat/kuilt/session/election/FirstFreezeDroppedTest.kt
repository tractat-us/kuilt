@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** One lobby frame crossing the member's seam, in either direction, stamped with virtual time. */
internal data class Seen(val atMs: Long, val direction: String, val message: LobbyMessage)

/** Records every lobby frame the member's lobby reads or broadcasts; delegates everything else. */
internal class TappedSeam(
    private val inner: Seam,
    private val now: () -> Long,
    private val log: MutableList<Seen>,
) : Seam by inner {
    override val incoming: Flow<Swatch> = inner.incoming.onEach { swatch ->
        LobbyMessage.decode(swatch.toByteArray())?.let { log += Seen(now(), "in", it) }
    }

    override suspend fun broadcast(payload: ByteArray) {
        LobbyMessage.decode(payload)?.let { log += Seen(now(), "out", it) }
        inner.broadcast(payload)
    }
}

/**
 * #4252: the first election round between two lobbies over an [InMemoryLoom] gets no `FreezeAck`.
 *
 * The lobby's collector drains [Seam.incoming] from construction and republishes each lobby frame on
 * a replay-0 `lobbyMessages`. The member path subscribes to it only inside [ElectionLobby.awaitRoom].
 * A `Freeze` that reaches the member's lobby after construction but before `awaitRoom` subscribes is
 * emitted to no subscriber and dropped, and the host does not freeze again until `freezeTimeout`
 * (10 s) has passed. A consumer calls `start()` on the host and `awaitRoom()` on the member at about
 * the same moment, each after reading `host.value`; nothing orders the member's subscription before
 * the host's broadcast, so whichever runs first decides whether round 1 commits.
 *
 * Green since the member path reads the host's round from the lobby's `hostRounds` latch, which the
 * collector writes before it republishes the frame; it reds again without that latch.
 */
class FirstFreezeDroppedTest {
    private var nextDevice = 0

    private fun factory(loom: InMemoryLoom, scope: CoroutineScope) =
        SeamRoomFactory(
            loom, scope, clock = { Instant.fromEpochMilliseconds(0L) },
            deviceKeyStore = fakeKeyStore(nextDevice++), actAs = { ActAs.Device }, deviceId = { "test-device" },
        )

    private fun lobby(seam: Seam, loom: InMemoryLoom, scope: CoroutineScope) =
        SeamElectionLobby(
            seam = seam, factory = factory(loom, scope), scope = scope,
            clock = { Instant.fromEpochMilliseconds(0L) }, roomKey = null,
            actAs = ActAs.Device, priority = 0,
        )

    private fun TestScope.openHost() =
        HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    @Test
    fun `a Freeze that reaches the member before awaitRoom subscribes is dropped and round one gets no ack`() =
        runTest {
            val loom = InMemoryLoom()
            val log = mutableListOf<Seen>()
            val hostSeam = loom.weave(Rendezvous.New(Pattern("g")))
            val memberSeam = TappedSeam(loom.weave(Rendezvous.Existing(InMemoryTag("g"))), { testScheduler.currentTime }, log)
            val host = lobby(hostSeam, loom, backgroundScope)
            val member = lobby(memberSeam, loom, backgroundScope)
            host.peers.first { it.size == 2 }
            member.peers.first { it.size == 2 }
            assertEquals(host.selfId, member.host.value, "rig: both lobbies elect the same host")

            // The host starts first, as it does whenever the member's awaitRoom is dispatched later.
            val hostRoom = async { host.start(memberName = "Host", admission = openHost()) }
            runCurrent()
            // Precondition: round 1's Freeze has already reached the member's lobby collector.
            assertTrue(
                log.any { it.direction == "in" && it.message is LobbyMessage.Freeze && (it.message as LobbyMessage.Freeze).epoch == 1L },
                "rig: the epoch-1 Freeze reached the member before awaitRoom; log=$log",
            )

            val memberOutcome = async { member.awaitRoom(memberName = "Member") }
            // The consumer's deadline is 8 s; a healthy in-memory round commits in no virtual time.
            advanceTimeBy(8.seconds)
            runCurrent()
            val committedInRoundOne = memberOutcome.isCompleted

            // Let the retry finish so the log shows what eventually happened, then clean up.
            advanceTimeBy(5.seconds)
            runCurrent()
            val acks = log.filter { it.direction == "out" && it.message is LobbyMessage.FreezeAck }
            hostRoom.cancel(); memberOutcome.cancel()
            host.leave(); member.leave()

            assertTrue(
                committedInRoundOne && acks.firstOrNull()?.let { (it.message as LobbyMessage.FreezeAck).epoch } == 1L,
                "round 1 got no FreezeAck: the epoch-1 Freeze was read by the member's collector before " +
                    "awaitRoom subscribed to the replay-0 lobbyMessages, so it was dropped; the first ack " +
                    "went to ${acks.firstOrNull()?.let { "epoch ${(it.message as LobbyMessage.FreezeAck).epoch} at ${it.atMs} ms" } ?: "nothing"}. " +
                    "member frame log=${log.joinToString { "${it.atMs}ms ${it.direction} ${it.message}" }}",
            )
        }
}
