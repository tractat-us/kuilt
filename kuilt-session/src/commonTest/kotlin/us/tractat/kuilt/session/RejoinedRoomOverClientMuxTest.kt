@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A device leaves a room and joins it again over one `MuxClientLoom` (#3046), which is an app with a
 * lobby and its tables on one link. The hub cannot see a channel close, so the host learns of the
 * leave from the room's goodbye alone, and seats the rejoin as a new member.
 *
 * The rejoin follows `leave()` at once, with no wait for the host to notice: that `leave()` has
 * returned is all a consumer waits for.
 */
class RejoinedRoomOverClientMuxTest {

    @Test
    fun `a device that left a table while in the lobby joins it again`(): TestResult =
        rejoins(inTheLobby = true, links = 1) { ActAs.Device }

    @Test
    fun `a persona that left a table while in the lobby joins it again`(): TestResult =
        rejoins(inTheLobby = true, links = 1) { persona(it) }

    @Test
    fun `a device that was in no other room joins the table again`(): TestResult =
        rejoins(inTheLobby = false, links = 1) { ActAs.Device }

    /** The persona's link went with its last room, so this rejoin is a fresh link under the same id. */
    @Test
    fun `a persona that was in no other room joins the table again`(): TestResult =
        rejoins(inTheLobby = false, links = 2) { persona(it) }

    private suspend fun persona(keys: DeviceKeyStore): ActAs {
        val personas = PersonaStore.open(InMemoryDurableStore(), keys, keys.keyScheme)
        return ActAs.Persona(personas.mint(Random(5)), personas)
    }

    private fun rejoins(
        inTheLobby: Boolean,
        links: Int,
        actAs: suspend (DeviceKeyStore) -> ActAs,
    ): TestResult = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val fabric = fabric()
        val lobbyHost = host(fabric, "lobby")
        val tableHost = host(fabric, "table")
        val membership = mutableListOf<String>()
        backgroundScope.launch {
            tableHost.events.collect { event ->
                when (event) {
                    is MembershipEvent.Joined -> membership += "joined"
                    is MembershipEvent.Left -> membership += "left ${event.reason}"
                    else -> Unit
                }
            }
        }
        val keys = fakeKeyStore(1)
        val me = actAs(keys)
        val link = Link(fabric)
        val device = SeamRoomFactory(mux(PerHubLoom(link, "hub-1")), backgroundScope, clock, keys, actAs = { me }, deviceId = { "phone" })
        val lobby = if (inTheLobby) device.join(InMemoryTag("lobby")).also { seated(it) } else null
        val first = device.join(InMemoryTag("table"))
        val firstSeated = seated(first)

        first.leave(LeaveReason.Normal)
        val second = device.join(InMemoryTag("table"))
        val secondSeated = seated(second)
        val listed = withTimeoutOrNull(WAIT) { tableHost.roster.first { members -> membership.size == 3 && members.isNotEmpty() } }

        assertAll(
            { assertTrue(firstSeated, "rig: the first sitting was admitted") },
            { assertTrue(secondSeated, "the rejoined room is admitted, and lists its host") },
            { assertEquals(listOf(second.selfId), listed?.map { it.id }, "the host lists the rejoined device; saw $membership") },
            { assertEquals(listOf("joined", "left ${LeaveReason.Normal}", "joined"), membership, "as a new membership after a clean leave") },
            { assertEquals(links, link.weaves, "over the links expected") },
            { if (lobby != null) assertEquals(listOf(lobby.selfId), lobbyHost.roster.value.map { it.id }, "the lobby never noticed") },
        )
        second.leave()
        lobby?.leave()
        tableHost.leave()
        lobbyHost.leave()
    }

    private val clock: () -> Instant = { Instant.fromEpochMilliseconds(0) }

    /** Whether [room] is admitted within [WAIT] of virtual time: only an admitted joiner lists its host. */
    private suspend fun seated(room: Room): Boolean =
        withTimeoutOrNull(WAIT) { room.roster.first { it.isNotEmpty() } } != null

    private fun TestScope.fabric(): InMemoryRoomFabric {
        val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test context" }
        return InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(3046L))
    }

    private suspend fun TestScope.host(fabric: InMemoryRoomFabric, name: String): Room =
        SeamHostRoomFactory(fabric.serverLoom, backgroundScope, clock, fakeKeyStore(0), actAs = { ActAs.Device })
            .host(Pattern(name), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

    /** Every link is attested as one principal, so the hub's hold on a live id (#3790) is in force. */
    private class Link(private val fabric: InMemoryRoomFabric) : Loom {
        var weaves = 0
            private set

        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam =
            fabric.clientSeam(rendezvous.selfId ?: PeerId("device"), Random((++weaves).toLong()), Principal("ada"))
    }

    private fun TestScope.mux(base: Loom): MuxClientLoom =
        MuxClientLoom(base, Rendezvous.Existing(InMemoryTag("hub")), backgroundScope) { rendezvous ->
            when (rendezvous) {
                is Rendezvous.New -> rendezvous.pattern.sessionName
                is Rendezvous.Existing -> rendezvous.tag.sessionName
            }
        }

    private companion object {
        val WAIT = 30.seconds
    }
}
