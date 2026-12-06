@file:OptIn(TestOnlyKeyScheme::class, IdentityInternalApi::class)

package us.tractat.kuilt.websocket

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.EphemeralPersona
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.PersonaSealingKey
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [DeviceProofDialer.hubDialContext]: the dial a device makes to a hub as itself or as one of its
 * personas (personas Task 7.2, part two), on the fake key scheme so every target runs it on virtual
 * time. What reaches the hub is read back out of the [HubDialContext]: the proof and pass in its
 * query, the peer id it announces, and the graph frame it sends first.
 */
class DeviceProofDialerPersonaTest {
    private val host = fakeDeviceKey(HOST)

    /**
     * A dial as a persona proves the persona's key on this device, not the device's own, and names
     * the persona inside the signed proof (a version 2 [DeviceProof]). The control is the same dialer
     * dialling as the device: the version 1 proof under the device key, naming no persona.
     */
    @Test
    fun dialerProvesThePersonaDeviceKey(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val persona = persona(store)
        val deviceKey = store.deviceKey().id
        val dialer = DeviceProofDialer(store, host.id, ROOM, someNonce)

        val asPersona = proofIn(dialer.hubDialContext(BOARD_URL, persona, LABEL))
        val asDevice = proofIn(dialer.hubDialContext(BOARD_URL, ActAs.Device, LABEL))

        assertAll(
            { assertNotEquals(deviceKey, persona.persona.key.id, "rig: the persona's key is not the device's") },
            { assertEquals(persona.persona.key.id, asPersona.subject, "the persona dial is signed by the persona's key") },
            { assertEquals(persona.persona.id, asPersona.persona, "and names the persona inside the signed bytes") },
            { assertEquals("https://boards.example", asPersona.audience, "for the dialled origin") },
            { assertEquals("/board", asPersona.resource, "and path") },
            { assertEquals(deviceKey, asDevice.subject, "control: the device dial is signed by the device key") },
            { assertNull(asDevice.persona, "control: and names no persona") },
        )
    }

    /** On a keyed hub the persona's key is the id's key, and the label is the one the caller chose. */
    @Test
    fun keyedPeerIdKeyIsThePersonaDeviceKeyAndLabelIsTheCallers(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val persona = persona(store)
        val dialer = DeviceProofDialer(store, host.id, ROOM, someNonce)

        val first = dialer.hubDialContext(BOARD_URL, persona, "tab-1")
        val second = dialer.hubDialContext(BOARD_URL, persona, "tab-2")
        val device = dialer.hubDialContext(BOARD_URL, ActAs.Device, "tab-1")
        val deviceKey = store.deviceKey().id

        assertAll(
            { assertEquals(KeyedPeerId(persona.persona.key.id, "tab-1").peerId, first.peerId) },
            { assertEquals(KeyedPeerId(persona.persona.key.id, "tab-2").peerId, second.peerId, "each dial takes the caller's label") },
            { assertEquals(KeyedPeerId(deviceKey, "tab-1").peerId, device.peerId, "control: the device dials under its own key") },
        )
    }

    /**
     * A dial as a persona sends the persona's minimal proof as its first frame: the statements the
     * persona's graph picks for its key, in the hub's graph frame encoding. A dial as the device
     * sends none.
     */
    @Test
    fun aPersonaDialSendsItsProofAsTheGraphFrame(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val persona = persona(store)
        val graph = assertNotNull(persona.personas.graph(persona.persona.id), "rig: the store holds the persona")
        val expected = graph.proofFor(persona.persona.key.id, hostHasSeen = emptySet(), budgetBytes = DeviceProofDialer.PERSONA_PROOF_BUDGET_BYTES)
        val dialer = DeviceProofDialer(store, host.id, ROOM, someNonce)

        val asPersona = dialer.hubDialContext(BOARD_URL, persona, LABEL)
        val asDevice = dialer.hubDialContext(BOARD_URL, ActAs.Device, LABEL)
        val wires = assertNotNull(PersonaGraphFrame.decode(assertNotNull(asPersona.firstFrame, "a persona dial sends a first frame")))

        assertAll(
            { assertTrue(expected.statements.isNotEmpty(), "rig: the proof holds at least the inception") },
            { assertTrue(asPersona.sendsPersonaGraph) },
            { assertEquals(expected.statements.map { it.wire.toList() }, wires.map { it.toList() }, "the frame is the persona's proof, in order") },
            { assertNull(asDevice.firstFrame, "control: a device dial sends no first frame") },
            { assertFalse(asDevice.sendsPersonaGraph) },
        )
    }

    /**
     * A persona dial always sends the graph frame, an empty list included: here the store has
     * forgotten the persona since the app chose it, so there is nothing to show, and the frame is the
     * empty array. The hub then judges on its own graph, and refuses a persona it does not hold.
     */
    @Test
    fun aPersonaTheStoreNoLongerHoldsStillSendsAnEmptyGraphFrame(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val persona = persona(store)
        persona.personas.forget(persona.persona.id)
        val dialer = DeviceProofDialer(store, host.id, ROOM, someNonce)

        val dial = dialer.hubDialContext(BOARD_URL, persona, LABEL)

        assertAll(
            { assertNull(persona.personas.graph(persona.persona.id), "rig: the store no longer holds the persona") },
            { assertContentEquals(byteArrayOf(0x80.toByte()), dial.firstFrame, "the empty graph frame is still sent") },
        )
    }

    /**
     * Of the passes a store holds, a persona dial presents the newest from the named issuer, signed
     * as that issuer's key, covering the room, that names the persona or the persona's key. Never the
     * device's own pass, nor another persona's, though both are newer: beside the persona's proof
     * either would tell the hub which device, or which other persona, this is. Never a pass issued in
     * a persona's name either: the hub hosts as its key, and could not honour it.
     */
    @Test
    fun aPersonaDialPresentsOnlyAPassNamingThePersonaOrItsKey(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val persona = persona(store)
        val other = persona(store, seed = 2)
        val toPersona = pass(GrantSubject.Persona(persona.persona.id), issuedAt = 20)
        val toPersonaKey = pass(GrantSubject.Key(persona.persona.key.id), issuedAt = 30)
        val decoys = listOf(
            pass(GrantSubject.Key(store.deviceKey().id), issuedAt = 40),
            pass(GrantSubject.Persona(other.persona.id), issuedAt = 50),
            Grant.issue(
                host,
                GrantAuthority.Persona(other.persona.id, host.id),
                GrantSubject.Persona(persona.persona.id),
                GrantScope.Room(ROOM),
                issuedAt = 60,
                notAfter = Grant.NO_EXPIRY,
            ),
            Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(persona.persona.id), GrantScope.Room("board-2"), issuedAt = 70, notAfter = Grant.NO_EXPIRY),
            Grant.issue(fakeDeviceKey(OTHER_HOST), GrantAuthority.Key(fakeDeviceKey(OTHER_HOST).id), GrantSubject.Persona(persona.persona.id), GrantScope.Room(ROOM), issuedAt = 80, notAfter = Grant.NO_EXPIRY),
        )
        (decoys + toPersona + toPersonaKey).forEach { store.keepGrant(it) }
        val withoutTheKeys = fakeKeyStore(DEVICE).also { (decoys + toPersona).forEach { pass -> it.keepGrant(pass) } }
        val dialer = DeviceProofDialer(store, host.id, ROOM, someNonce)

        val presented = passIn(dialer.hubDialContext(BOARD_URL, persona, LABEL))
        val next = passIn(DeviceProofDialer(withoutTheKeys, host.id, ROOM, someNonce).hubDialContext(BOARD_URL, persona, LABEL))
        val asDevice = passIn(dialer.hubDialContext(BOARD_URL, ActAs.Device, LABEL))
        val held = store.grants().size

        assertAll(
            { assertEquals(7, held, "rig: the store holds all seven passes") },
            { assertTrue(decoys.all { it.issuedAt > toPersonaKey.issuedAt }, "rig: every decoy is newer than both") },
            { assertEquals(toPersonaKey, presented, "the newest pass naming the persona's key") },
            { assertEquals(toPersona, next, "without it, the one naming the persona") },
            { assertEquals(decoys.first(), asDevice, "control: the device dial presents the device's pass") },
        )
    }

    /**
     * Two personas on one device dial as two strangers: each dial proves its own persona's key,
     * announces an id under that key, and presents its own persona's pass. Nothing in one names the
     * other's key or the device's.
     */
    @Test
    fun eachPersonaDialsAsItselfAlone(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val work = persona(store, seed = 1)
        val home = persona(store, seed = 2)
        store.keepGrant(pass(GrantSubject.Persona(work.persona.id), issuedAt = 10))
        store.keepGrant(pass(GrantSubject.Persona(home.persona.id), issuedAt = 20))
        val dialer = DeviceProofDialer(store, host.id, ROOM, someNonce)

        val asWork = dialer.hubDialContext(BOARD_URL, work, LABEL)
        val asHome = dialer.hubDialContext(BOARD_URL, home, LABEL)
        val keys = setOf(store.deviceKey().id, work.persona.key.id, home.persona.key.id)

        assertAll(
            { assertEquals(3, keys.size, "rig: three distinct keys on one device") },
            { assertEquals(work.persona.key.id, proofIn(asWork).subject) },
            { assertEquals(home.persona.key.id, proofIn(asHome).subject) },
            { assertNotEquals(asWork.peerId, asHome.peerId, "one label, two ids") },
            { assertEquals(GrantSubject.Persona(work.persona.id), passIn(asWork).subject) },
            { assertEquals(GrantSubject.Persona(home.persona.id), passIn(asHome).subject) },
        )
    }

    /**
     * An ephemeral persona dials as its persona: a version 2 proof under its one key, naming it, an
     * id under that key, and its inception as the graph frame. It presents no pass, even when the
     * device's store holds one naming the persona's key: nothing of the device's is read for it.
     */
    @Test
    fun anEphemeralPersonaDialsAsItselfAndPresentsNoPass(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val ephemeral = EphemeralPersona.mint(Random(3), store.keyScheme) { PersonaSealingKey(store.keyScheme.generate().id.compressedPoint()) }
        store.keepGrant(pass(GrantSubject.Key(ephemeral.key.id), issuedAt = 10))
        store.keepGrant(pass(GrantSubject.Persona(ephemeral.id), issuedAt = 20))
        val expected = ephemeral.graph.proofFor(ephemeral.key.id, hostHasSeen = emptySet(), budgetBytes = DeviceProofDialer.PERSONA_PROOF_BUDGET_BYTES)
        val dialer = DeviceProofDialer(store, host.id, ROOM, someNonce)

        val dial = dialer.hubDialContext(BOARD_URL, ActAs.Ephemeral(ephemeral), LABEL)
        val proof = proofIn(dial)
        val held = store.grants().size
        val wires = assertNotNull(PersonaGraphFrame.decode(assertNotNull(dial.firstFrame, "an ephemeral dial sends a first frame")))

        assertAll(
            { assertEquals(2, held, "rig: the store holds a pass for the persona and one for its key") },
            { assertEquals(ephemeral.key.id, proof.subject, "signed by the ephemeral persona's key") },
            { assertEquals(ephemeral.id, proof.persona, "naming the persona inside the signed bytes") },
            { assertEquals(KeyedPeerId(ephemeral.key.id, LABEL).peerId, dial.peerId) },
            { assertEquals(expected.statements.map { it.wire.toList() }, wires.map { it.toList() }, "the frame is its inception's proof") },
            { assertNull(dial.dialContext.queryParams[DeviceProofDialer.PASS_QUERY_PARAM], "no pass is presented") },
        )
    }

    /**
     * A dial announcing a chosen id (`Rendezvous.selfId`, #3954) is the same dial under another id:
     * the same [HubDialContext.dialContext], which carries the persona's proof and pass, and the same
     * graph frame. Only the peer id changes. A dial that rebuilt its context, or dropped the frame,
     * would reach the hub as the chosen id with nothing proving it.
     */
    @Test
    fun announcingAChosenIdKeepsTheProofAndTheGraphFrame(): TestResult = runTest {
        val store = fakeKeyStore(DEVICE)
        val persona = persona(store)
        store.keepGrant(pass(GrantSubject.Persona(persona.persona.id), issuedAt = 10))
        val dial = DeviceProofDialer(store, host.id, ROOM, someNonce).hubDialContext(BOARD_URL, persona, LABEL)
        val chosen = KeyedPeerId(persona.persona.key.id, "chosen").peerId

        val announced = dial.announcing(chosen)

        assertAll(
            { assertNotEquals(dial.peerId, chosen, "rig: the chosen id is not the dial's own") },
            { assertNotNull(dial.firstFrame, "rig: a persona dial sends a graph frame") },
            { assertEquals(persona.persona.key.id, proofIn(dial).subject, "rig: the dial carries the persona's proof") },
            { assertEquals(chosen, announced.peerId, "the dial announces the chosen id") },
            { assertSame(dial.dialContext, announced.dialContext, "with the same context, proof and pass and all") },
            { assertContentEquals(dial.firstFrame, announced.firstFrame, "and the same graph frame") },
            { assertTrue(announced.sendsPersonaGraph) },
        )
    }

    /** A persona minted on [device], its key kept in that device's store beside the device key. */
    private suspend fun persona(device: DeviceKeyStore, seed: Int = 1): ActAs.Persona {
        val personas = PersonaStore.open(InMemoryDurableStore(), device, device.keyScheme)
        return ActAs.Persona(personas.mint(Random(seed)), personas)
    }

    private suspend fun pass(subject: GrantSubject, issuedAt: Long): Grant =
        Grant.issue(host, GrantAuthority.Key(host.id), subject, GrantScope.Room(ROOM), issuedAt = issuedAt, notAfter = Grant.NO_EXPIRY)

    private fun proofIn(dial: HubDialContext): DeviceProof {
        val wire = assertNotNull(dial.dialContext.queryParams[DeviceProofDialer.PROOF_QUERY_PARAM], "the dial carries a proof")
        return assertNotNull(DeviceProof.decode(DeviceProofDialer.WIRE_BASE64.decode(wire)), "the proof decodes")
    }

    private fun passIn(dial: HubDialContext): Grant {
        val wire = assertNotNull(dial.dialContext.queryParams[DeviceProofDialer.PASS_QUERY_PARAM], "the dial carries a pass")
        return assertNotNull(Grant.decode(DeviceProofDialer.WIRE_BASE64.decode(wire)), "the pass decodes")
    }

    private companion object {
        const val DEVICE = 1
        const val HOST = 2
        const val OTHER_HOST = 3
        const val ROOM = "board-1"
        const val LABEL = "tab-1"
        const val BOARD_URL = "wss://boards.example/board"

        val someNonce: suspend (String) -> ByteArray = { byteArrayOf(1, 2, 3) }
    }
}
