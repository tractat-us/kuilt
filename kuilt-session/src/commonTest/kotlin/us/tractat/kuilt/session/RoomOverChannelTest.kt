@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Rooms on channels of one woven seam (#4386): a lobby below the mux and a room per table on a
 * channel `table/<id>`, all over a seam each device wove once. Each device builds its
 * [SeamRoomFactory] over [NamedMux.loom] ([tableChannelsSample]), so hosting and joining a table opens a
 * channel and weaves nothing.
 */
class RoomOverChannelTest {

    /** One device: its one seam of the shared mesh, the mux over it, and a factory over the mux. */
    private class Device(seam: Seam, scope: CoroutineScope, index: Int) {
        val mux = NamedMux(seam, scope)
        val factory = SeamRoomFactory(
            loom = tableChannelsSample(mux),
            scope = scope,
            clock = { Instant.fromEpochMilliseconds(0) },
            deviceKeyStore = fakeKeyStore(index),
            actAs = { ActAs.Device },
            deviceId = { "device-$index" },
            admitTimeout = ADMIT_TIMEOUT,
        )
        val lobby: Seam get() = mux.channel("lobby")
    }

    private suspend fun TestScope.devices(vararg ids: String): List<Device> {
        val mesh = InMemoryLoom()
        return ids.mapIndexed { index, id ->
            Device(mesh.weave(Rendezvous.Existing(InMemoryTag("lobby"), PeerId(id))), backgroundScope, index)
        }
    }

    private suspend fun Device.hostTable(id: String): Room =
        factory.host(Pattern(id), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

    /**
     * Whether [room] is admitted: its host listed in its roster within twice its admit timeout, on the
     * virtual clock. A room that failed its admission, or was born torn, never lists anyone.
     */
    private suspend fun admitted(room: Room): Boolean =
        withTimeoutOrNull(ADMIT_TIMEOUT * 2) { room.roster.first { it.isNotEmpty() } } != null

    @Test
    fun `a table's room runs on its channel while the lobby channel carries on`(): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (a, b) = devices("a", "b")
            val lobbyAtB = b.lobby
            val host = a.hostTable("7")
            val seat = b.factory.join(InMemoryTag("7"))
            assertTrue(admitted(seat), "the seat is admitted to the table's room")

            val roomFrame = async { seat.incoming.first() }
            host.broadcast(byteArrayOf(1))
            val lobbyFrame = async { lobbyAtB.incoming.first() }
            a.lobby.broadcast(byteArrayOf(2))
            val atSeat = roomFrame.await().payload.toList()
            val atLobby = lobbyFrame.await().toByteArray().toList()

            assertAll(
                { assertEquals(listOf<Byte>(1), atSeat, "the room's frame reaches the seat") },
                { assertEquals(listOf<Byte>(2), atLobby, "the lobby's frame reaches the lobby channel, and nothing of the room's came first") },
                { assertEquals(setOf(PeerId("b")), host.roster.value.map { it.id }.toSet(), "the host seats the joiner by the seam's own id") },
            )
        }

    /**
     * The rule a table on a channel rests on: the host opens its room, and only then tells the lobby the
     * table exists. The seat learns the table's id from that word alone, so its `Hello` cannot be sent
     * before the host's channel is open, however the word travels.
     */
    @Test
    fun `a seat that hears of the table from its host after the room opened is admitted`(): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (a, b) = devices("a", "b")
            val heard = async { b.lobby.incoming.first().decodeToString() }
            runCurrent()
            val host = a.hostTable("kitchen")
            a.lobby.broadcast("kitchen".encodeToByteArray())
            val seat = b.factory.join(InMemoryTag(heard.await()))
            val wasAdmitted = admitted(seat)
            assertAll(
                { assertTrue(wasAdmitted, "the seat is admitted to the table it heard of") },
                { assertEquals(setOf(PeerId("b")), host.roster.value.map { it.id }.toSet(), "the host seated it") },
            )
        }

    /**
     * Why the host goes first. A `Hello` sent before the host's room is open reaches a channel nobody
     * has opened, and [NamedMux] drops it. A joiner says its `Hello` once, so the seat is never
     * admitted, and fails its admission when its admit timeout runs out.
     */
    @Test
    fun `a Hello sent before the host's room is open is dropped`(): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (a, b) = devices("a", "b")
            val seat = b.factory.join(InMemoryTag("7"))
            val failure = async { seat.events.first { it is MembershipEvent.AdmissionFailed } }
            // The seat's Hello goes out now, onto a channel the host has not opened.
            runCurrent()
            val host = a.hostTable("7")
            val wasAdmitted = admitted(seat)
            val failed = failure.await()
            assertAll(
                { assertFalse(wasAdmitted, "the seat whose Hello was dropped is not admitted") },
                { assertEquals(emptySet(), host.roster.value, "the host, open after the Hello, never heard it") },
                {
                    assertEquals(
                        AdmissionFailure.TimedOut,
                        (failed as MembershipEvent.AdmissionFailed).reason,
                        "the seat fails its admission on its admit timeout",
                    )
                },
            )
        }

    /** A room that leaves closes its channel; sitting down at the same table again opens it afresh. */
    @Test
    fun `a seat that left a table can sit down at it again`(): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (a, b) = devices("a", "b")
            val host = a.hostTable("7")
            val first = b.factory.join(InMemoryTag("7"))
            assertTrue(admitted(first), "precondition: the first sitting is admitted")
            first.leave()
            host.roster.first { it.isEmpty() }

            val again = b.factory.join(InMemoryTag("7"))
            assertTrue(admitted(again), "the second sitting is admitted on a fresh channel")
        }

    /** A channel presents the seam's own id, so a join presenting any other is refused before anything opens. */
    @Test
    fun `a join presenting an id other than the seam's is refused`(): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (a, b) = devices("a", "b")
            a.hostTable("7")
            assertFailsWith<IllegalArgumentException> {
                b.factory.join(InMemoryTag("7"), memberName = null, peerId = PeerId("not-b"))
            }
        }

    private companion object {
        val ADMIT_TIMEOUT = 10.seconds
    }
}

