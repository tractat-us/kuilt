@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.test.fakeKeyStore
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
import kotlin.test.assertTrue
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

    /** A persona minted on [device], its key kept in that device's store beside the device key. */
    private suspend fun persona(device: DeviceKeyStore, seed: Int = 1): StoredPersona =
        PersonaStore.open(InMemoryDurableStore(), device, device.keyScheme).mint(Random(seed))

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
        val lobby = joining(InMemoryLoom(), fakeKeyStore(23), lobbying).electLobby(Pattern("lobby"), priority = 0)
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
        val hostStore = fakeKeyStore(30)
        val joinerStore = fakeKeyStore(33)
        val hostPersona = persona(hostStore)
        val joinerPersona = persona(joinerStore)
        val loom = InMemoryLoom()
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
        suspend fun passesKept(asPersona: Boolean): Int {
            val loom = InMemoryLoom()
            val store = fakeKeyStore(41)
            val actAs = if (asPersona) ActAs.Persona(persona(store)) else ActAs.Device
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

        val asDevice = passesKept(asPersona = false)
        val asPersona = passesKept(asPersona = true)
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
        val store = fakeKeyStore(62)
        val chosen = persona(store)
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

    /** What an election between two lobbies came to, read off both rooms. */
    private class Elected(
        val readsBefore: List<Int>,
        val readsAfter: List<Int>,
        /** The key the host admitted the member under, and the member's own index. */
        val admitted: DidKey,
        val memberIndex: Int,
        /** The key the member sees the host under, and the host's own index. */
        val hostSeen: DidKey,
        val hostIndex: Int,
    )

    /**
     * Two lobbies on one loom, each made while its provider answers [made]; the providers then switch
     * to [switched] before the election runs, and the elected pair forms its rooms.
     */
    private suspend fun TestScope.elect(stores: List<DeviceKeyStore>, made: List<ActAs>, switched: List<ActAs>): Elected {
        val loom = InMemoryLoom()
        // `electLobby` weaves `New` on every peer, which a flat InMemoryLoom refuses twice, so the
        // second lobby's loom weaves `Existing` in its place.
        val joinsExisting = object : Loom {
            override suspend fun weave(rendezvous: Rendezvous): Seam = loom.weave(Rendezvous.Existing(InMemoryTag("elect")))
        }
        val choices = made.map { CountingActAs(it) }
        val lobbies = listOf(
            joining(loom, stores[0], choices[0]).electLobby(Pattern("elect"), priority = 0),
            joining(joinsExisting, stores[1], choices[1]).electLobby(Pattern("elect"), priority = 0),
        )
        val readsBefore = choices.map { it.reads }
        choices.zip(switched).forEach { (choice, next) -> choice.current = next }

        val elected = lobbies[0].host.first { lobbies[0].peers.value.size == 2 }
        lobbies[1].host.first { lobbies[1].peers.value.size == 2 }
        val hostIndex = lobbies.indexOfFirst { it.selfId == elected }
        val memberIndex = 1 - hostIndex
        val memberOutcome = async { lobbies[memberIndex].awaitRoom(memberName = "Bob") }
        val hostRoom = lobbies[hostIndex].start(memberName = "Alice", admission = open)
        val memberRoom = assertIs<ElectionOutcome.Adopted>(memberOutcome.await()).room
        val admitted = hostRoom.roster.first { it.size == 1 }.single().key
        val hostSeen = memberRoom.roster.first { it.size == 1 }.single().key
        memberRoom.leave()
        hostRoom.leave()
        return Elected(readsBefore, choices.map { it.reads }, admitted, memberIndex, hostSeen, hostIndex)
    }

    /**
     * The lobby reads the provider when it is made, before the election decides who hosts. Both
     * providers switch to a persona after that and before the election runs, and both rooms still speak
     * as the devices they were when their lobbies were made.
     */
    @Test
    fun electionFixesTheChoiceBeforeDecidingRole() = runTest {
        val stores = listOf(fakeKeyStore(50), fakeKeyStore(51))
        val deviceKeys = stores.map { it.deviceKey().id }
        val switched = stores.map { ActAs.Persona(persona(it)) }
        val e = elect(stores, made = listOf(ActAs.Device, ActAs.Device), switched = switched)

        assertAll(
            { assertEquals(listOf(1, 1), e.readsBefore, "each lobby read its provider when it was made") },
            { assertEquals(listOf(1, 1), e.readsAfter, "and neither start nor awaitRoom read it again") },
            { assertEquals(deviceKeys[e.memberIndex], e.admitted, "the member joined as the device it was") },
            { assertEquals(deviceKeys[e.hostIndex], e.hostSeen, "the host hosted as the device it was") },
        )
    }

    /**
     * The other way round: lobbies made as personas speak as those personas whichever side the election
     * puts them on, though both providers answer the device by the time it runs. The host proves its
     * persona's key and the member joins under its own.
     */
    @Test
    fun electionSpeaksAsThePersonaItWasMadeAs() = runTest {
        val stores = listOf(fakeKeyStore(50), fakeKeyStore(51))
        val personas = stores.map { persona(it) }
        val deviceKeys = stores.map { it.deviceKey().id }
        val e = elect(stores, made = personas.map { ActAs.Persona(it) }, switched = listOf(ActAs.Device, ActAs.Device))

        assertAll(
            { assertEquals(listOf(1, 1), e.readsBefore, "rig: each lobby read its provider when it was made") },
            { assertTrue(personas.none { it.key.id in deviceKeys }, "rig: neither persona's key is a device's") },
            { assertEquals(personas[e.memberIndex].key.id, e.admitted, "the member joined as its persona") },
            { assertEquals(personas[e.hostIndex].key.id, e.hostSeen, "the host hosted as its persona") },
        )
    }

    /**
     * A [LoomRoomHost] made to act as a persona hosts as it: a joiner sees the persona's key, not the
     * host's device key. `NwRoomHost` and `MultipeerRoomHost` hand their provider to this host.
     */
    @Test
    fun loomRoomHostHostsAsThePersona() = runTest {
        val hostStore = fakeKeyStore(70)
        val hostPersona = persona(hostStore)
        val loom = InMemoryLoom()
        val host = LoomRoomHost(loom, Pattern("loom-host"), hostStore, actAs = { ActAs.Persona(hostPersona) }, admission = open, clock = clock)
        val hosting = CompletableDeferred<Room>()
        val hostJob = backgroundScope.launch { host.start { hosting.complete(it) } }
        hosting.await()

        val joined = joining(loom, fakeKeyStore(72), CountingActAs(ActAs.Device)).join(InMemoryTag("loom-host"), memberName = "Bob")
        val hostSeen = joined.roster.first { it.size == 1 }.single().key
        val hostDeviceKey = hostStore.deviceKey().id

        assertAll(
            { assertNotEquals(hostDeviceKey, hostPersona.key.id, "rig: the persona's key is not the host's device key") },
            { assertEquals(hostPersona.key.id, hostSeen, "the joiner sees the host's persona key") },
        )
        joined.leave()
        hostJob.cancel()
    }

    /**
     * A joiner that adopts a seam it wove itself, rather than joining through the factory, joins as the
     * persona its provider names: the host admits the persona's key.
     */
    @Test
    fun joinerAdoptJoinsAsThePersona() = runTest {
        val joinerStore = fakeKeyStore(82)
        val joinerPersona = persona(joinerStore)
        val loom = InMemoryLoom()
        val host = SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(80), actAs = { ActAs.Device })
            .host(Pattern("adopt-joiner"), admission = open)
        val adopter = joining(loom, joinerStore, CountingActAs(ActAs.Persona(joinerPersona)))

        val adopted = adopter.adopt(loom.weave(Rendezvous.Existing(InMemoryTag("adopt-joiner"))), AdoptRole.Joiner)
        val admitted = host.roster.first { it.size == 1 }.single().key
        val joinerDeviceKey = joinerStore.deviceKey().id

        assertAll(
            { assertNotEquals(joinerDeviceKey, joinerPersona.key.id, "rig: the persona's key is not the device's") },
            { assertEquals(joinerPersona.key.id, admitted, "the host admitted the adopting joiner's persona key") },
        )
        adopted.leave()
        host.leave()
    }
}
