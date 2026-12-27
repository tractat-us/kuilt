@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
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
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * A joiner resumes into a room its hub hosts as a chosen id, within the reconnect window (#4179).
 *
 * The room is hosted through [SeamHostRoomFactory] by a persona over [InMemoryRoomFabric]'s server,
 * so it presents as the persona's derived peer id rather than as the server's own id. The joiner
 * rooms over a [MuxClientLoom] whose base is one of the fabric's client links, and
 * [MuxClientLoom.closeBase] is the socket dropping.
 *
 * Before the fix the fresh link's channel knew nothing of the chosen id: the joiner's resume waited for
 * the host to be addressable before its re-Hello, the hub re-tells a room's id only in answer to a
 * frame, and nothing sent one, so every attempt timed out and the window ended in
 * [MembershipEvent.HostLost].
 */
class ChosenIdRoomResumeTest {

    private val fastConfig = HeartbeatConfig(
        interval = 100.milliseconds,
        timeout = 200.milliseconds,
        reconnectWindow = 500.milliseconds,
    )

    @Test
    fun aJoinerResumesIntoARoomHostedAsAChosenIdWithinTheWindow() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor])
            val clock: () -> Instant = { Instant.fromEpochMilliseconds(0L) }
            val fabric = InMemoryRoomFabric(backgroundScope, dispatcher)

            val hostStore = fakeKeyStore(0)
            val personas = PersonaStore.open(InMemoryDurableStore(), hostStore, hostStore.keyScheme)
            val hostAs = ActAs.Persona(personas.mint(Random(7)), personas)
            val hosts = SeamHostRoomFactory(
                fabric.serverLoom,
                backgroundScope,
                clock,
                hostStore,
                actAs = { hostAs },
                heartbeatConfig = fastConfig,
            )
            val chosen = requireNotNull(SeamHostRoomFactory.derivedPeerId(hostAs, Pattern(ROOM), fabric.serverLoom)) { "a persona host derives its id" }
            val hostRoom = hosts.host(
                Pattern(ROOM),
                memberName = ROOM,
                roomId = RoomId("room-1"),
                admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
            )

            var seed = 1L
            val base = object : Loom {
                override fun capability(): TransportCapability = testCapability()

                override suspend fun weave(rendezvous: Rendezvous): Seam = fabric.clientSeam(CLIENT, Random(seed++))
            }
            val muxClient = MuxClientLoom(base, Rendezvous.New(Pattern("base")), backgroundScope) { rv ->
                when (rv) {
                    is Rendezvous.New -> rv.pattern.sessionName
                    is Rendezvous.Existing -> rv.tag.sessionName
                }
            }
            val tag = InMemoryTag(ROOM)
            val joinerSeam = muxClient.join(tag)
            val joinerRoom = SeamRoom(
                seam = joinerSeam,
                role = SessionRole.Joiner,
                memberName = "client",
                scope = backgroundScope,
                clock = clock,
                device = RoomDevice.of(fakeKeyStore(1), actAs = ActAs.Device),
                heartbeatConfig = fastConfig,
                roomId = null,
                reweave = { muxClient.join(tag) },
            ).also { it.start() }

            within("the joiner to be admitted") { joinerRoom.roomId.first { it != null } }
            assertTrue(chosen in joinerSeam.peers.value, "precondition: the joiner reaches the room as its chosen id")

            val joinerResumed = async { joinerRoom.events.filterIsInstance<MembershipEvent.Resumed>().first() }
            val hostResumed = async { hostRoom.events.filterIsInstance<MembershipEvent.Resumed>().first() }
            val joinerHostLost = async { joinerRoom.events.filterIsInstance<MembershipEvent.HostLost>().first() }

            muxClient.closeBase()
            repeat(4) { testScheduler.advanceTimeBy(100L) }
            testScheduler.runCurrent()

            assertAll(
                { assertTrue(joinerResumed.isCompleted, "the joiner resumes within the window") },
                { assertTrue(hostResumed.isCompleted, "the host resumes the joiner within the window") },
                { assertEquals(false, joinerHostLost.isCompleted, "the window does not end in HostLost") },
                { assertTrue(chosen in joinerSeam.peers.value, "the joiner still lists the room as its chosen id") },
            )
            joinerResumed.cancel()
            hostResumed.cancel()
            joinerHostLost.cancel()
        }

    private suspend fun <T> within(what: String, block: suspend () -> T): T =
        withTimeoutOrNull(WAIT) { block() } ?: fail("waited $WAIT of virtual time for $what")

    private companion object {
        const val ROOM = "table-7"
        val CLIENT = PeerId("client")
        val WAIT = 300.milliseconds
    }
}
