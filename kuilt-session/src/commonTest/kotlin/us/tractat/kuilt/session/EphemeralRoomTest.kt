@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.EphemeralPersona
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.KeptPersona
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaDeviceKey
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaKeyHandle
import us.tractat.kuilt.identity.PersonaSealingKey
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmissionRequest
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.ReturnKind
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.time.Duration.Companion.hours
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A room acting as an ephemeral persona (personas Task 8.1): admitted as a persona on its inception
 * alone, with no device id, and leaving nothing in any store.
 */
class EphemeralRoomTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }

    /** Open admission over the in-memory caches a one-off host keeps: nothing in them is durable. */
    private fun open(policy: AdmissionPolicy = AdmissionPolicy.open()) =
        HostAdmission(policy, RevocationList.inMemory(), fakePersonaCache())

    /** A durable store that counts what is written to it and deleted from it. */
    private class CountingDurableStore(private val inner: DurableStore = InMemoryDurableStore()) : DurableStore {
        val writes = mutableListOf<String>()

        override suspend fun read(key: StoreKey): ByteArray? = inner.read(key)

        override suspend fun write(key: StoreKey, bytes: ByteArray) {
            writes += "write ${key.name}"
            inner.write(key, bytes)
        }

        override suspend fun delete(key: StoreKey) {
            writes += "delete ${key.name}"
            inner.delete(key)
        }
    }

    /** A device key store that counts every call that changes it, and every read of its passes. */
    private class CountingKeyStore(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        val writes = mutableListOf<String>()
        var passReads = 0
            private set

        override suspend fun deviceKey(): DeviceKey = inner.deviceKey()

        override suspend fun grants(): List<Grant> {
            passReads++
            return inner.grants()
        }

        override suspend fun keepGrant(grant: Grant) {
            writes += "keepGrant"
            inner.keepGrant(grant)
        }

        override suspend fun keepFreshGrant(grant: Grant) {
            writes += "keepFreshGrant"
            inner.keepFreshGrant(grant)
        }

        override suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>) {
            writes += "forgetGrants"
            inner.forgetGrants(persona, keys)
        }

        override suspend fun forget(keep: Set<KeptPersona>) {
            writes += "forget"
            inner.forget(keep)
        }

        override suspend fun newPersonaKey(): PersonaDeviceKey {
            writes += "newPersonaKey"
            return inner.newPersonaKey()
        }

        override suspend fun forgetPersonaKey(handle: PersonaKeyHandle) {
            writes += "forgetPersonaKey"
            inner.forgetPersonaKey(handle)
        }
    }

    /** One device: its counting key store, and its persona store over a counting durable store. */
    private class Device(val keys: CountingKeyStore, val durable: CountingDurableStore, val personas: PersonaStore) {
        val writes: List<String> get() = keys.writes + durable.writes
    }

    private suspend fun device(index: Int): Device {
        val keys = CountingKeyStore(fakeKeyStore(index))
        val durable = CountingDurableStore()
        return Device(keys, durable, PersonaStore.open(durable, keys, keys.keyScheme))
    }

    /** An ephemeral persona in [store]'s fake scheme, which a room built on [store] checks signatures in. */
    private suspend fun ephemeralOn(store: DeviceKeyStore, seed: Int): EphemeralPersona {
        val scheme = store.keyScheme
        return EphemeralPersona.mint(Random(seed), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
    }

    /**
     * Joins [actAs] on [joiner] to a host on [host] acting as [hostAs], waits until the host has seated
     * it and its detached pass handling has run, and returns the admitted member as the host sees it.
     */
    private suspend fun TestScope.admitOnce(host: Device, hostAs: ActAs, joiner: Device, actAs: ActAs): Member {
        val loom = InMemoryLoom()
        val hosted = SeamHostRoomFactory(loom, backgroundScope, clock, host.keys, actAs = { hostAs }).host(Pattern("one-off"), admission = open())
        val joined = SeamRoomFactory(loom, backgroundScope, clock, joiner.keys, actAs = { actAs }, deviceId = { "the-phone" })
            .join(InMemoryTag("one-off"), memberName = "Guest")
        val admitted = hosted.roster.first { it.size == 1 }.single()
        testScheduler.runCurrent()
        joined.leave()
        hosted.leave()
        testScheduler.runCurrent()
        return admitted
    }

    /**
     * The whole one-off room writes nothing: not the joiner's key store or persona store, and not the
     * host's, whose caches are the in-memory ones. The control arm runs the same room with the joiner
     * as an ordinary persona, which writes its key and keeps the host's pass: the counters see a
     * write when there is one.
     */
    @Test
    fun ephemeralWritesNothingToAnyStore() = runTest {
        val host = device(80)
        val joiner = device(81)
        val persona = ephemeralOn(joiner.keys, seed = 1)
        val hostBefore = host.writes.size
        val joinerBefore = joiner.writes.size

        val admitted = admitOnce(host, ActAs.Device, joiner, ActAs.Ephemeral(persona))

        val controlHost = device(82)
        val control = device(83)
        val stored = control.personas.mint(Random(2))
        admitOnce(controlHost, ActAs.Device, control, ActAs.Persona(stored, control.personas))

        assertAll(
            { assertEquals(persona.id, admitted.persona, "rig: the host admitted the ephemeral persona") },
            { assertEquals(emptyList(), joiner.writes.drop(joinerBefore), "the joiner wrote nothing") },
            { assertEquals(emptyList(), host.writes.drop(hostBefore), "the host wrote nothing") },
            { assertEquals(0, joiner.keys.passReads, "the joiner never read the device's passes") },
            { assertTrue("keepFreshGrant" in control.keys.writes, "control: a persona keeps its pass, so the counter sees it: ${control.keys.writes}") },
        )
    }

    /** An ephemeral room sends no device id, never calls the provider, and the host records none. */
    @Test
    fun noDeviceIdIsSentAsEphemeral() = runTest {
        val host = device(84)
        val joiner = device(85)
        val persona = ephemeralOn(joiner.keys, seed = 3)
        val ids = mutableListOf<String>()
        val requests = mutableListOf<AdmissionRequest>()

        val loom = InMemoryLoom()
        val seeing = AdmissionPolicy { request -> requests += request; AdmissionPolicy.open().decide(request) }
        val hosted = SeamHostRoomFactory(loom, backgroundScope, clock, host.keys, actAs = { ActAs.Device }).host(Pattern("one-off"), admission = open(seeing))
        val joined = SeamRoomFactory(loom, backgroundScope, clock, joiner.keys, actAs = { ActAs.Ephemeral(persona) }, deviceId = { "the-phone".also { ids += it } })
            .join(InMemoryTag("one-off"), memberName = "Guest")
        val admitted = hosted.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(persona.id, admitted.persona, "rig: admitted as the ephemeral persona") },
            { assertEquals(null, admitted.identity.deviceId, "the host's roster shows no device id") },
            { assertEquals(listOf(null), requests.map { it.deviceId }, "the policy saw one request, with no device id") },
            { assertEquals(emptyList(), ids, "the factory's provider was never called") },
        )
        joined.leave()
        hosted.leave()
    }

    /** [sampleEphemeralRoom] joins as its guest, and never reads the device id it is handed. */
    @Test
    fun ephemeralRoomSampleRuns() = runTest {
        val host = device(88)
        val joiner = device(89)
        val guest = ephemeralOn(joiner.keys, seed = 6)
        val ids = mutableListOf<String>()
        val loom = InMemoryLoom()
        val hosted = SeamHostRoomFactory(loom, backgroundScope, clock, host.keys, actAs = { ActAs.Device }).host(Pattern("sample"), admission = open())

        val joined = sampleEphemeralRoom(loom, backgroundScope, clock, joiner.keys, { "the-phone".also { ids += it } }, guest, InMemoryTag("sample"))
        val admitted = hosted.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(guest.id, admitted.persona) },
            { assertEquals(emptyList(), ids) },
        )
        joined.leave()
        hosted.leave()
    }

    /**
     * A one-off room: the host is ephemeral too, and admits an ephemeral joiner under open
     * admission. Each sees the other as its persona.
     */
    @Test
    fun oneOffRoomAdmitsAnEphemeralJoinerUnderOpenAdmission() = runTest {
        val host = device(86)
        val joiner = device(87)
        val hostPersona = ephemeralOn(host.keys, seed = 4)
        val guest = ephemeralOn(joiner.keys, seed = 5)

        val loom = InMemoryLoom()
        val hosted = SeamHostRoomFactory(loom, backgroundScope, clock, host.keys, actAs = { ActAs.Ephemeral(hostPersona) }).host(Pattern("one-off"), admission = open())
        val joined = SeamRoomFactory(loom, backgroundScope, clock, joiner.keys, actAs = { ActAs.Ephemeral(guest) }, deviceId = { "the-phone" })
            .join(InMemoryTag("one-off"), memberName = "Guest")
        val admitted = hosted.roster.first { it.size == 1 }.single()
        val seenHost = joined.roster.first { members -> members.any { it.persona == hostPersona.id } }.single { it.persona == hostPersona.id }

        assertAll(
            { assertEquals(guest.id, admitted.persona, "the host admitted the guest as its persona") },
            { assertEquals(guest.key.id, admitted.key, "with the guest persona's key") },
            { assertEquals(hostPersona.key.id, seenHost.key, "the guest sees the host's persona key") },
        )
        joined.leave()
        hosted.leave()
    }

    /** A guest of a [rawHost], on fake device [GUEST_DEVICE]. */
    private val guest = PeerId("guest")

    /**
     * Admits [guest] to a [rawHost] acting as [hostAs] on [store], whose persona cache is opened over
     * [durable], has it leave, and brings it back on the pass it was given. Returns the host, the pass,
     * and the keys the policy was asked about.
     */
    private suspend fun TestScope.admitAndReturn(store: DeviceKeyStore, hostAs: ActAs, durable: DurableStore): Triple<RawHost, Grant, List<DidKey>> {
        val asked = mutableListOf<DidKey>()
        val policy = AdmissionPolicy { request -> asked += request.key; AdmissionDecision.Admit(GrantTerms(1.hours)) }
        val cache = PersonaCache.open(durable, bound = 64, FakeKeyScheme(Random(0)))
        val host = rawHost(joiners = setOf(guest), store = store, actAs = hostAs, admission = HostAdmission(policy, RevocationList.inMemory(), cache))
        val device = fakeDeviceKey(GUEST_DEVICE)
        host.admit(guest, device, nonce = 1)
        val pass = host.passesTo(guest).single()
        host.say(guest, AdmitMessage.Goodbye)
        host.admit(guest, device, nonce = 2, grants = listOf(pass))
        return Triple(host, pass, asked)
    }

    /**
     * An ephemeral host keeps nothing of its own persona in its persona cache: no inception merged and
     * no pin, which on a cache opened over a [DurableStore] would be a write to disk that outlives the
     * persona. It issues and checks its passes as its one key, which needs no graph cached. The control
     * arm is the same room hosted as a stored persona, which pins its own graph: the counter sees that
     * write.
     */
    @Test
    fun anEphemeralHostKeepsNothingOfItsPersonaInItsCache() = runTest {
        val store = fakeKeyStore(HOST_DEVICE)
        val persona = ephemeralOn(store, seed = 7)
        val durable = CountingDurableStore()
        val (host, pass, asked) = admitAndReturn(store, ActAs.Ephemeral(persona), durable)

        val control = device(90)
        val stored = control.personas.mint(Random(8))
        val controlDurable = CountingDurableStore()
        val (controlHost, _, _) = admitAndReturn(control.keys, ActAs.Persona(stored, control.personas), controlDurable)

        val reopened = PersonaCache.open(durable, bound = 64, FakeKeyScheme(Random(0)))

        assertAll(
            { assertEquals(listOf(fakeDeviceKey(GUEST_DEVICE).id), asked, "rig: the guest was vetted once, then came back") },
            { assertEquals(ReturnKind.Returning, host.sentTo(guest).welcomesFor(guest).last { it.membership != null }.returnKind, "rig: it came back on its pass") },
            { assertEquals(emptyList(), durable.writes, "the ephemeral host wrote nothing to its persona cache") },
            { assertNull(reopened.graph(persona.id), "and the cache holds no graph of it") },
            { assertEquals(GrantAuthority.Key(persona.key.id), pass.issuer, "its pass is issued as its one key") },
            { assertTrue(controlDurable.writes.isNotEmpty(), "control: a stored-persona host pins its own graph, so the counter sees a write") },
        )
        host.room.leave()
        controlHost.room.leave()
    }

    /**
     * An ephemeral guest keeps no pass, so what lets it back is what the host keeps: its departure
     * record holds the last pass it signed the guest (Decided 34), and the guest, rejoining as the same
     * persona, comes back on that, unvetted. A host that no longer holds the record (a restart, or a
     * pass run out) vets it as a newcomer, since the guest has nothing to present.
     */
    @Test
    fun anEphemeralGuestComesBackOnTheHostsRecordNotOnAPassItKept() = runTest {
        val host = device(92)
        val joiner = device(93)
        val persona = ephemeralOn(joiner.keys, seed = 9)
        val asked = mutableListOf<DidKey>()
        val policy = AdmissionPolicy { request -> asked += request.key; AdmissionDecision.Admit(GrantTerms(1.hours)) }
        val loom = InMemoryLoom()
        val hosted = SeamHostRoomFactory(loom, backgroundScope, clock, host.keys, actAs = { ActAs.Device }).host(Pattern("one-off"), admission = open(policy))
        val factory = SeamRoomFactory(loom, backgroundScope, clock, joiner.keys, actAs = { ActAs.Ephemeral(persona) }, deviceId = { "the-phone" })

        val first = factory.join(InMemoryTag("one-off"), memberName = "Guest")
        hosted.roster.first { it.size == 1 }
        testScheduler.runCurrent()
        first.leave()
        hosted.roster.first { it.isEmpty() }
        val again = factory.join(InMemoryTag("one-off"), memberName = "Guest")
        val back = hosted.roster.first { it.size == 1 }.single()

        assertAll(
            { assertEquals(persona.id, back.persona, "rig: back as the ephemeral persona") },
            { assertEquals(0, joiner.keys.passReads, "rig: the guest read no pass to present") },
            { assertEquals(listOf(persona.key.id), asked, "vetted once: the return was on the host's record") },
        )
        again.leave()
        hosted.leave()
    }

    private companion object {
        /** The fake device a [rawHost]'s guest proves. */
        const val GUEST_DEVICE = 91
    }
}
