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
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaKeyStore
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.election.ElectionOutcome
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.time.Instant

/**
 * Who a room speaks as, [ActAs], is a required provider on every room factory: read once at each
 * `host`, `join`, `adopt` and `electLobby`, and kept by the room for its life. These tests read what
 * the provider chose off the key the other side of the room sees: a room acting as the device proves
 * the device store's key, and one acting as a persona proves the persona's key on this device.
 */
class ActAsTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory())

    /** A provider that counts its reads, and answers whatever [current] is at each one. */
    private class CountingActAs(var current: ActAs) {
        var reads = 0
            private set
        val provider: () -> ActAs = { reads++; current }
    }

    /** One persona of a fake device, whose key signs and checks on virtual time. */
    private suspend fun persona(seed: Int): StoredPersona {
        val scheme = FakeKeyScheme(Random(seed))
        return PersonaStore.open(InMemoryDurableStore(), fakePersonaKeyStore(scheme), scheme).mint(Random(seed))
    }

    private fun TestScope.joining(loom: Loom, store: DeviceKeyStore, actAs: CountingActAs) =
        SeamRoomFactory(loom, backgroundScope, clock, store, actAs = actAs.provider, deviceId = { "phone" })

    /**
     * Each entry point reads the provider exactly once, and a room's later life never reads it again:
     * the counts are taken once the rooms are admitted and have run.
     */
    @Test
    fun providerIsReadOncePerJoinHostAndElection() = runTest {
        val loom = InMemoryLoom()
        val hostActAs = CountingActAs(ActAs.Device)
        val joinerActAs = CountingActAs(ActAs.Device)
        val hosting = SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(20), actAs = hostActAs.provider)
        val joiner = joining(loom, fakeKeyStore(21), joinerActAs)

        val host = hosting.host(Pattern("once"), admission = open)
        val readsAfterHost = hostActAs.reads
        val joined = joiner.join(InMemoryTag("once"), memberName = "Bob")
        host.roster.first { it.size == 1 }
        joined.roster.first { it.size == 1 }
        val readsAfterJoin = joinerActAs.reads

        val adoptedLoom = InMemoryLoom()
        val adopting = CountingActAs(ActAs.Device)
        val adopter = joining(adoptedLoom, fakeKeyStore(22), adopting)
        val adoptedHost = adopter.adopt(adoptedLoom.weave(Rendezvous.New(Pattern("adopt"))), AdoptRole.Host(open))
        val readsAfterAdopt = adopting.reads

        val lobbying = CountingActAs(ActAs.Device)
        val lobby = joining(InMemoryLoom(), fakeKeyStore(23), lobbying).electLobby(Pattern("lobby"))
        val readsAfterElectLobby = lobbying.reads
        val alone = lobby.start(memberName = "Alice", admission = open)

        assertAll(
            { assertEquals(1, readsAfterHost, "host read it once") },
            { assertEquals(1, readsAfterJoin, "join read it once") },
            { assertEquals(1, readsAfterAdopt, "adopt read it once") },
            { assertEquals(1, readsAfterElectLobby, "electLobby read it once") },
            { assertEquals(1, hostActAs.reads, "the hosted room never read it again") },
            { assertEquals(1, joinerActAs.reads, "the joined room never read it again") },
            { assertEquals(1, lobbying.reads, "start on the lobby read nothing more") },
        )
        alone.leave()
        adoptedHost.leave()
        joined.leave()
        host.leave()
    }

    /**
     * A joiner acting as a persona proves the persona's key, and a host acting as one hosts under it:
     * the provider's answer is what each side sees of the other. The control is the same two rooms as
     * devices, which see the device stores' keys.
     */
    @Test
    fun personaRoomSignsWithThePersonasKey() = runTest {
        val hostPersona = persona(31)
        val joinerPersona = persona(32)
        val loom = InMemoryLoom()
        val hostStore = fakeKeyStore(30)
        val joinerStore = fakeKeyStore(33)
        val hosting = SeamHostRoomFactory(loom, backgroundScope, clock, hostStore, actAs = { ActAs.Persona(hostPersona) })
        val joiner = joining(loom, joinerStore, CountingActAs(ActAs.Persona(joinerPersona)))

        val host = hosting.host(Pattern("persona"), admission = open)
        val joined = joiner.join(InMemoryTag("persona"), memberName = "Bob")
        val admitted = host.roster.first { it.size == 1 }.single()
        val hostSeen = joined.roster.first { it.size == 1 }.single()
        val joinerDeviceKey = joinerStore.deviceKey().id
        val hostDeviceKey = hostStore.deviceKey().id

        assertAll(
            { assertNotEquals(joinerDeviceKey, joinerPersona.key.id, "rig: the persona's key is not the device's") },
            { assertNotEquals(hostDeviceKey, hostPersona.key.id, "rig: nor the host's") },
            { assertEquals(joinerPersona.key.id, admitted.key, "the host admitted the joiner's persona key") },
            { assertEquals(hostPersona.key.id, hostSeen.key, "the joiner sees the host's persona key") },
        )
        joined.leave()
        host.leave()
    }

    /**
     * A room acting as a persona keeps no pass its host hands it: the store keeps one per issuer and
     * scope, so a pass naming the persona's key would replace the one naming the device's. The control
     * is the same join as the device, which keeps the pass, so the host really handed one over.
     */
    @Test
    fun personaRoomKeepsNoPass() = runTest {
        suspend fun passesKept(actAs: ActAs): Int {
            val loom = InMemoryLoom()
            val store = fakeKeyStore(41)
            val host = SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(40), actAs = { ActAs.Device })
                .host(Pattern("pass"), admission = open)
            val joined = joining(loom, store, CountingActAs(actAs)).join(InMemoryTag("pass"), memberName = "Bob")
            host.roster.first { it.size == 1 }
            joined.roster.first { it.size == 1 }
            testScheduler.advanceUntilIdle()
            val kept = store.grants().size
            joined.leave()
            host.leave()
            return kept
        }

        val asDevice = passesKept(ActAs.Device)
        val asPersona = passesKept(ActAs.Persona(persona(42)))
        assertAll(
            { assertEquals(1, asDevice, "rig: the host handed the device a pass, which it kept") },
            { assertEquals(0, asPersona, "a persona room keeps none") },
        )
    }

    /**
     * [sampleActAs] joins as the persona the app's setting names, and as the device when it names none:
     * two joins from the sample, one each way, to two rooms of one host.
     */
    @Test
    fun sampleJoinsAsTheChosenPersonaOrTheDevice() = runTest {
        val chosen = persona(61)
        val store = fakeKeyStore(62)
        // A flat InMemoryLoom holds one room, so each room gets a loom of its own.
        val personaLoom = InMemoryLoom()
        val deviceLoom = InMemoryLoom()
        fun hosting(loom: Loom) = SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(60), actAs = { ActAs.Device })
        var playingAs: StoredPersona? = chosen

        val asPersonaHost = hosting(personaLoom).host(Pattern("as-persona"), admission = open)
        val asPersona = sampleActAs(personaLoom, backgroundScope, clock, store, { "phone" }, { playingAs }, InMemoryTag("as-persona"))
        val personaSeen = asPersonaHost.roster.first { it.size == 1 }.single().key
        playingAs = null
        val asDeviceHost = hosting(deviceLoom).host(Pattern("as-device"), admission = open)
        val asDevice = sampleActAs(deviceLoom, backgroundScope, clock, store, { "phone" }, { playingAs }, InMemoryTag("as-device"))
        val deviceSeen = asDeviceHost.roster.first { it.size == 1 }.single().key
        val deviceKey = store.deviceKey().id

        assertAll(
            { assertEquals(chosen.key.id, personaSeen, "the chosen persona's key") },
            { assertEquals(deviceKey, deviceSeen, "the device's own key once none is chosen") },
        )
        asDevice.leave()
        asPersona.leave()
        asDeviceHost.leave()
        asPersonaHost.leave()
    }

    /**
     * The lobby reads the provider when it is made, before the election decides who hosts. Both
     * providers switch to a persona after that and before the election runs, and both rooms still speak
     * as the devices they were when their lobbies were made.
     */
    @Test
    fun electionFixesTheChoiceBeforeDecidingRole() = runTest {
        val loom = InMemoryLoom()
        // `electLobby` weaves `New` on every peer, which a flat InMemoryLoom refuses twice, so the
        // second lobby's loom weaves `Existing` in its place.
        val joinsExisting = object : Loom {
            override suspend fun weave(rendezvous: Rendezvous): Seam = loom.weave(Rendezvous.Existing(InMemoryTag("elect")))
        }
        val stores = listOf(fakeKeyStore(50), fakeKeyStore(51))
        val choices = listOf(CountingActAs(ActAs.Device), CountingActAs(ActAs.Device))
        val lobbies = listOf(
            joining(loom, stores[0], choices[0]).electLobby(Pattern("elect")),
            joining(joinsExisting, stores[1], choices[1]).electLobby(Pattern("elect")),
        )
        val readsBeforeElection = choices.map { it.reads }
        choices[0].current = ActAs.Persona(persona(52))
        choices[1].current = ActAs.Persona(persona(53))

        val elected = lobbies[0].host.first { lobbies[0].peers.value.size == 2 }
        lobbies[1].host.first { lobbies[1].peers.value.size == 2 }
        val hostIndex = lobbies.indexOfFirst { it.selfId == elected }
        val memberIndex = 1 - hostIndex
        val memberOutcome = async { lobbies[memberIndex].awaitRoom(memberName = "Bob") }
        val hostRoom = lobbies[hostIndex].start(memberName = "Alice", admission = open)
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room
        val admitted = hostRoom.roster.first { it.size == 1 }.single()
        val hostSeen = memberRoom.roster.first { it.size == 1 }.single()
        val memberDeviceKey = stores[memberIndex].deviceKey().id
        val hostDeviceKey = stores[hostIndex].deviceKey().id

        assertAll(
            { assertEquals(listOf(1, 1), readsBeforeElection, "each lobby read its provider when it was made") },
            { assertEquals(listOf(1, 1), choices.map { it.reads }, "and neither start nor awaitRoom read it again") },
            { assertEquals(memberDeviceKey, admitted.key, "the member joined as the device it was") },
            { assertEquals(hostDeviceKey, hostSeen.key, "the host hosted as the device it was") },
        )
        memberRoom.leave()
        hostRoom.leave()
    }
}
