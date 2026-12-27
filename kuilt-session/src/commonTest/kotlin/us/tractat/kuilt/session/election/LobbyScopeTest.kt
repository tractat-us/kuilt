@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A lobby that has ended holds nothing on the scope its opener passed in (#4443). An app opens one lobby after
 * another on one long-lived scope, so what each left behind would add up, and joining that scope would never return.
 */
class LobbyScopeTest {
    /** One device, whose factory runs on a scope of its own so that what is left on it can be counted. */
    private class Opener(test: TestScope, loom: Loom, device: Int) {
        private val scope = CoroutineScope(test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext.job))
        val factory = SeamRoomFactory(
            loom,
            scope,
            clock = { Instant.fromEpochMilliseconds(0L) },
            deviceKeyStore = fakeKeyStore(device),
            actAs = { ActAs.Device },
            deviceId = { "test-device" },
        )
        val left: List<Job> get() = scope.coroutineContext.job.children.toList()

        suspend fun openLobby(): ElectionLobby = factory.electLobby(Pattern("Table"), priority = 0)
    }

    /** An in-memory mesh has one host, so the second device to open a lobby on [mesh] joins it instead of weaving it anew. */
    private class SecondOnTheMesh(private val mesh: InMemoryLoom) : Loom by mesh {
        override suspend fun weave(rendezvous: Rendezvous): Seam = mesh.weave(Rendezvous.Existing(InMemoryTag("Table")))
    }

    @Test
    fun aLobbyLeftBeforeAnyRoomLeavesNothingBehind() = runTest {
        val opener = Opener(this, InMemoryLoom(), device = 1)
        val lobby = opener.openLobby()
        runCurrent()
        val whileOpen = opener.left.size
        lobby.leave()
        runCurrent()
        assertAll(
            { assertTrue(whileOpen > 0, "rig: an open lobby runs on its opener's scope") },
            { assertEquals(emptyList(), opener.left, "nothing is left of it") },
            { assertEquals(lobby.selfId, lobby.host.value, "and `host` keeps the last answer") },
        )
    }

    @Test
    fun anElectedRoomThatEndsLeavesNothingBehindOnEitherSide() = runTest {
        val loom = InMemoryLoom()
        val openers = listOf(Opener(this, loom, device = 1), Opener(this, SecondOnTheMesh(loom), device = 2))
        val lobbies = openers.map { it.openLobby() }
        lobbies.forEach { lobby -> lobby.peers.first { it.size == 2 } }
        runCurrent()
        val elected = lobbies.first().host.value
        val (hosting, waiting) = lobbies.partition { it.selfId == elected }.let { (h, w) -> h.single() to w.single() }
        val joined = async { assertIs<ElectionOutcome.Adopted>(waiting.awaitRoom()).room }
        val hosted: Room = hosting.start(admission = openAdmission())
        val member = joined.await()
        val seated = hosted.roster.first { it.isNotEmpty() }.size
        val whileOpen = openers.map { it.left.size }

        member.leave()
        hosted.leave()
        runCurrent()

        assertAll(
            { assertEquals(1, seated, "rig: the member was seated in the elected room") },
            { assertTrue(whileOpen.all { it > 0 }, "rig: each open room runs on its opener's scope: $whileOpen") },
            *openers.mapIndexed { index, opener ->
                { assertEquals(emptyList(), opener.left, "nothing is left on opener $index") }
            }.toTypedArray(),
            { assertEquals(listOf(elected, elected), lobbies.map { it.host.value }, "and `host` keeps the last answer") },
        )
    }

    /**
     * `host` has stopped at the old host here, so a freeze round that asks it whether this peer still leads is told no
     * every time, at once. [ElectionLobby.start] has to refuse before it runs one, or it repeats them without a pause.
     */
    @Test
    fun startingALobbyThatHasGivenItsRoomIsRefused() = runTest {
        val loom = InMemoryLoom()
        val lobbies = listOf(Opener(this, loom, device = 1), Opener(this, SecondOnTheMesh(loom), device = 2)).map { it.openLobby() }
        lobbies.forEach { lobby -> lobby.peers.first { it.size == 2 } }
        runCurrent()
        val elected = lobbies.first().host.value
        val (hosting, waiting) = lobbies.partition { it.selfId == elected }.let { (h, w) -> h.single() to w.single() }
        val joined = async { assertIs<ElectionOutcome.Adopted>(waiting.awaitRoom()).room }
        val hosted = hosting.start(admission = openAdmission())
        joined.await()
        hosted.leave()
        waiting.peers.first { it == setOf(waiting.selfId) }
        val state = waiting.state.value

        val refused = assertFailsWith<IllegalStateException> { waiting.start(admission = openAdmission()) }

        assertAll(
            { assertEquals(SeamState.Woven, state, "rig: the seam outlived the host") },
            { assertEquals(elected, waiting.host.value, "rig: `host` still names the old host") },
            { assertEquals("lobby already adopted a room", refused.message) },
        )
    }

    private fun openAdmission() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())
}
