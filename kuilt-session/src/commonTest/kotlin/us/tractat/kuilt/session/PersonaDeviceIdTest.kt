@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.election.ElectionOutcome
import us.tractat.kuilt.session.election.SeamElectionLobby
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Instant

/**
 * The device id a room sends comes from who it acts as (personas Task 6.2, spec Decided 16). A room
 * acting as a persona sends that persona's [us.tractat.kuilt.identity.StoredPersona.localDeviceId] and
 * never calls the factory's provider, so a host cannot link two personas on one device by their id.
 * A room acting as the device sends the provider's id, as before.
 *
 * Each join here is admitted, which says the joiner's proof signed the id its `Hello` carried: a host
 * refuses a proof whose id differs from the `Hello`'s.
 */
class PersonaDeviceIdTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    /** A device-id provider that counts its reads, so a test can say whether it was consulted. */
    private class CountingId(val current: String) {
        var reads = 0
            private set
        val provider: () -> String = { reads++; current }
    }

    private fun TestScope.joining(loom: Loom, store: DeviceKeyStore, actAs: () -> ActAs, id: CountingId) =
        SeamRoomFactory(loom, backgroundScope, clock, store, actAs = actAs, deviceId = id.provider)

    private fun TestScope.hosting(loom: Loom, device: Int) =
        SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(device), actAs = { ActAs.Device })

    private suspend fun personasOn(store: DeviceKeyStore): PersonaStore =
        PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)

    @Test
    fun personaJoinSendsItsLocalDeviceIdAndNeverCallsTheProvider() = runTest {
        val loom = InMemoryLoom()
        val host = hosting(loom, 60).host(Pattern("p"), admission = open)
        val store = fakeKeyStore(61)
        val personas = personasOn(store)
        val persona = personas.mint(Random(1))
        val id = CountingId("the-phone")

        val joined = joining(loom, store, { ActAs.Persona(persona, personas) }, id).join(InMemoryTag("p"), memberName = "Bob")
        val admitted = host.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(persona.id, admitted.persona, "rig: admitted as the persona") },
            { assertEquals(persona.localDeviceId, admitted.identity.deviceId, "the persona's own id reached the host") },
            { assertEquals(0, id.reads, "the factory's provider was never called") },
        )
        joined.leave()
        host.leave()
    }

    /**
     * One device, two personas, two rooms: each room carries its persona's id, so the two admissions
     * share no id. The factory is one, as an app's is, and the app switches persona between the joins.
     * The rooms sit on [InMemoryRoomFabric], since a flat `InMemoryLoom` cannot hold two.
     */
    @Test
    fun twoPersonasSendTwoIds() = runTest {
        val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test context" }
        val fabric = InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0L))
        val hosts = hosting(fabric.serverLoom, 62)
        val work = hosts.host(Pattern("work"), admission = open)
        val home = hosts.host(Pattern("home"), admission = open)
        val store = fakeKeyStore(63)
        val personas = personasOn(store)
        val workMe = personas.mint(Random(2))
        val homeMe = personas.mint(Random(3))
        val id = CountingId("the-phone")
        var acting: ActAs = ActAs.Persona(workMe, personas)
        val factory = joining(fabric.clientLoom(PeerId("bob"), Random(1L)), store, { acting }, id)

        val inWork = factory.join(InMemoryTag("work"), memberName = "Bob")
        val atWork = work.roster.first { it.size == 1 }.single()
        acting = ActAs.Persona(homeMe, personas)
        val inHome = factory.join(InMemoryTag("home"), memberName = "Bob")
        val atHome = home.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(workMe.id, atWork.persona, "rig: the first room admitted the work persona") },
            { assertEquals(homeMe.id, atHome.persona, "rig: the second room admitted the home persona") },
            { assertEquals(workMe.localDeviceId, atWork.identity.deviceId) },
            { assertEquals(homeMe.localDeviceId, atHome.identity.deviceId) },
            { assertNotEquals(atWork.identity.deviceId, atHome.identity.deviceId, "two personas, two ids") },
            { assertEquals(0, id.reads, "neither join called the provider") },
            // Each Hello carries its room's peer id as its sessionId, and a persona's is derived per
            // persona and room (Task 6.3), so the peer id does not link them either.
            { assertNotEquals(atWork.identity.sessionId, atHome.identity.sessionId, "two personas, two peer ids") },
            { assertNotEquals(atWork.id, atHome.id) },
        )
        inHome.leave()
        inWork.leave()
        home.leave()
        work.leave()
    }

    /**
     * A lobby member acting as a persona sends the persona's id too: `awaitRoom` reads it through the
     * same path as `join`. Both peers act as personas, so whichever the election makes host, the
     * member's id is its own persona's.
     */
    @Test
    fun lobbyMemberAsPersonaSendsItsLocalDeviceId() = runTest {
        val loom = InMemoryLoom()
        val id = CountingId("the-phone")
        class Peer(val personas: PersonaStore, val persona: StoredPersona, val store: DeviceKeyStore)
        suspend fun peer(device: Int, seed: Int): Peer {
            val store = fakeKeyStore(device)
            val personas = personasOn(store)
            return Peer(personas, personas.mint(Random(seed)), store)
        }
        val peers = mapOf(66 to peer(66, 4), 67 to peer(67, 5))
        fun lobby(seam: Seam, device: Int): SeamElectionLobby {
            val p = peers.getValue(device)
            val acting = ActAs.Persona(p.persona, p.personas)
            return SeamElectionLobby(
                reader = SeamReader(seam, backgroundScope),
                factory = joining(loom, p.store, { acting }, id),
                scope = backgroundScope,
                clock = clock,
                roomKey = null,
                actAs = acting,
                priority = 0,
            )
        }
        val lobbies = mapOf(
            66 to lobby(loom.weave(Rendezvous.New(Pattern("lobby"))), device = 66),
            67 to lobby(loom.weave(Rendezvous.Existing(InMemoryTag("lobby"))), device = 67),
        )
        val elected = lobbies.getValue(66).host.first { lobbies.getValue(66).peers.value.size == 2 }
        lobbies.getValue(67).host.first { lobbies.getValue(67).peers.value.size == 2 }
        val hostLobby = lobbies.values.single { it.selfId == elected }
        val (memberDevice, memberLobby) = lobbies.entries.single { it.value.selfId != elected }

        val memberOutcome = async { memberLobby.awaitRoom(memberName = "Bob") }
        val hostRoom = hostLobby.start(memberName = "Alice", admission = open)
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room
        val admitted = hostRoom.roster.first { it.size == 1 }.single()

        val member = peers.getValue(memberDevice).persona
        assertAll(
            { assertEquals(member.id, admitted.persona, "rig: the host admitted the lobby member as its persona") },
            { assertEquals(member.localDeviceId, admitted.identity.deviceId) },
            { assertEquals(0, id.reads, "no provider was called") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }

    /** The control: a room acting as the device still sends the provider's id, read once at the join. */
    @Test
    fun deviceJoinStillCallsTheProvider() = runTest {
        val loom = InMemoryLoom()
        val host = hosting(loom, 64).host(Pattern("d"), admission = open)
        val id = CountingId("the-phone")

        val joined = joining(loom, fakeKeyStore(65), { ActAs.Device }, id).join(InMemoryTag("d"), memberName = "Bob")
        val admitted = host.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(null, admitted.persona, "rig: admitted as the device") },
            { assertEquals("the-phone", admitted.identity.deviceId) },
            { assertEquals(1, id.reads, "the join read the provider once") },
        )
        joined.leave()
        host.leave()
    }
}
