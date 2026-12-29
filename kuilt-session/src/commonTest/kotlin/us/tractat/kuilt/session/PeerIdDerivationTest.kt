@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DerivedIdScope
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.EphemeralPersona
import us.tractat.kuilt.identity.PersonaSealingKey
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.derivedPeerIdValue
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * The bytes a room derives its peer id over: golden vectors for [PeerIdDerivation.dialled], computed
 * outside kuilt from the layout its KDoc states, and the composition with the identity module's
 * derivation, whose own vectors are `DerivedPeerIdTest`'s.
 */
class PeerIdDerivationTest {
    /** A loom whose ids are not keyed, as every loom but a hub link's. */
    private val plain = InMemoryLoom()

    /** A loom whose ids are keyed, as a hub link that proves a device key says. */
    private val keyed = KeyedIdLoom(InMemoryLoom())
    @Test
    fun dialledGoldenVectors() {
        assertAll(
            // wire vectors: what a peer id is derived from
            { assertEquals("0100077461626c652d3700", PeerIdDerivation.dialled(Pattern("table-7"), null).toHexString()) },
            {
                assertEquals(
                    "0100077461626c652d37010006726f6f6d2d31",
                    PeerIdDerivation.dialled(Pattern("table-7", maxPeers = 4, roomKey = "room-1"), null).toHexString(),
                    "a room key is present; maxPeers is not in it",
                )
            },
            { assertEquals("0200077461626c652d370006686f73742d3100", PeerIdDerivation.dialled(InMemoryTag("table-7", "host-1"), null).toHexString()) },
            {
                assertEquals(
                    "0200077461626c652d370006686f73742d31010006726f6f6d2d31",
                    PeerIdDerivation.dialled(InMemoryTag("table-7", "host-1", "room-1"), null).toHexString(),
                )
            },
            { assertEquals("020005636166c3a900016800", PeerIdDerivation.dialled(InMemoryTag("café", "h"), null).toHexString(), "UTF-8, counted in bytes") },
            // not wire vectors: made up for a test, or broken on purpose
        )
    }

    /**
     * An instance follows the room's bytes behind a present byte (#4256), and no instance adds nothing,
     * so the vectors above are the bytes of a factory built with none.
     */
    @Test
    fun instanceGoldenVectors() {
        assertAll(
            // wire vectors: the same with an instance
            { assertEquals("0100077461626c652d3700" + "01" + "0005" + "7461622d32", PeerIdDerivation.dialled(Pattern("table-7"), "tab-2").toHexString()) },
            {
                assertEquals(
                    "0200077461626c652d370006686f73742d31010006726f6f6d2d31" + "01" + "0005" + "7461622d32",
                    PeerIdDerivation.dialled(InMemoryTag("table-7", "host-1", "room-1"), "tab-2").toHexString(),
                )
            },
            { assertEquals("0100077461626c652d3700", PeerIdDerivation.dialled(Pattern("table-7"), instance = null).toHexString(), "no instance, no trailer") },
            // not wire vectors: made up for a test, or broken on purpose
        )
    }

    /** An empty name, or one UTF-8 would encode the same as another, is refused. */
    @Test
    fun anInstanceNoDerivationTakesIsRefused() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { PeerIdDerivation.dialled(Pattern("table-7"), "") } },
            { assertFailsWith<IllegalArgumentException> { PeerIdDerivation.dialled(Pattern("table-7"), "tab-\uD800") } },
        )
    }

    /** Two instances of one persona derive two ids in one room, each the identity module's id over its bytes. */
    @Test
    fun instancesDeriveOverTheirOwnBytes() = runTest {
        val store = fakeKeyStore(92)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val stored = ActAs.Persona(personas.mint(Random(1)), personas)
        val tag = InMemoryTag("table-7", "host-1")
        val key = stored.persona.key.id

        assertAll(
            { assertEquals(PeerId(derivedPeerIdValue(key, PeerIdDerivation.dialled(tag, "tab-1"))), PeerIdDerivation.of(stored, tag, plain, "tab-1")) },
            { assertNotEquals(PeerIdDerivation.of(stored, tag, plain, "tab-1"), PeerIdDerivation.of(stored, tag, plain, "tab-2"), "two instances, two ids") },
            { assertNotEquals(PeerIdDerivation.of(stored, tag, plain, null), PeerIdDerivation.of(stored, tag, plain, "tab-1"), "an instance is not the default") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, tag, plain, "tab-1"), "the device derives nothing, instance or not") },
        )
    }

    /** The pattern's limit on the room is not its name: one persona, one id, whatever the limit. */
    @Test
    fun maxPeersDoesNotChangeTheId() {
        assertEquals(
            PeerIdDerivation.dialled(Pattern("table-7", maxPeers = 2), null).toHexString(),
            PeerIdDerivation.dialled(Pattern("table-7", maxPeers = 8), null).toHexString(),
        )
    }

    @Test
    fun aNameTooLongToCountIsRefused() {
        assertFailsWith<IllegalArgumentException> { PeerIdDerivation.dialled(InMemoryTag("x".repeat(65_536), "h"), null) }
    }

    /**
     * A stored persona and an ephemeral one both derive the identity module's id over their own key
     * and these bytes; the device derives nothing.
     */
    @Test
    fun personasDeriveOverTheirKeyAndTheDeviceDoesNot() = runTest {
        val store = fakeKeyStore(90)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val stored = ActAs.Persona(personas.mint(Random(1)), personas)
        val scheme = store.keyScheme
        val ephemeral = ActAs.Ephemeral(EphemeralPersona.mint(Random(2), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) })
        val tag = InMemoryTag("table-7", "host-1")
        val pattern = Pattern("table-7")

        assertAll(
            { assertEquals(PeerId(derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(tag, null))), PeerIdDerivation.of(stored, tag, plain, null)) },
            { assertEquals(PeerId(derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(pattern, null))), PeerIdDerivation.of(stored, pattern, plain, null)) },
            { assertEquals(PeerId(derivedPeerIdValue(ephemeral.persona.key.id, PeerIdDerivation.dialled(tag, null))), PeerIdDerivation.of(ephemeral, tag, plain, null)) },
            { assertNotEquals(PeerIdDerivation.of(stored, tag, plain, null), PeerIdDerivation.of(ephemeral, tag, plain, null), "two keys, two ids") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, tag, plain, null), "the device keeps its loom's id") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, pattern, plain, null)) },
        )
    }

    /**
     * Over a loom whose ids are keyed, a persona presents its derived id as the label under the key it
     * derives over: `<did:key>/kp-…`, spelled out here from the key's string and the derived id rather
     * than through the identity module's formatter. The device still derives nothing.
     */
    @Test
    fun overAKeyedLoomTheDerivedIdIsALabelUnderThePersonasKey() = runTest {
        val store = fakeKeyStore(91)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val stored = ActAs.Persona(personas.mint(Random(1)), personas)
        val scheme = store.keyScheme
        val ephemeral = ActAs.Ephemeral(EphemeralPersona.mint(Random(2), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) })
        val tag = InMemoryTag("table-7", "host-1")
        val pattern = Pattern("table-7")
        val derived = derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(tag, null))

        assertAll(
            { assertTrue(keyed.capability().keyedPeerIds, "rig: the loom says its ids are keyed") },
            { assertEquals(PeerId(stored.persona.key.id.value + "/" + derived), PeerIdDerivation.of(stored, tag, keyed, null)) },
            {
                assertEquals(
                    PeerId(stored.persona.key.id.value + "/" + derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(pattern, null))),
                    PeerIdDerivation.of(stored, pattern, keyed, null),
                )
            },
            {
                assertEquals(
                    PeerId(ephemeral.persona.key.id.value + "/" + derivedPeerIdValue(ephemeral.persona.key.id, PeerIdDerivation.dialled(tag, null))),
                    PeerIdDerivation.of(ephemeral, tag, keyed, null),
                )
            },
            { assertTrue('/' !in derived, "a derived id is never split by the separator") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, tag, keyed, null), "the device derives nothing on a keyed loom either") },
        )
    }

    /**
     * A hub's bytes (#4283): a leading `03`, never a room's `01` or `02`, the hub's name as a counted
     * field, and an instance behind a present byte as for a room.
     */
    @Test
    fun hubGoldenVectors() {
        assertAll(
            // wire vectors: the same for a hub
            { assertEquals("03" + "0005" + "6875622d31", PeerIdDerivation.dialled(DerivedIdScope.PerHub("hub-1"), null).toHexString()) },
            {
                assertEquals(
                    "03" + "0014" + "7773733a2f2f6875622e6578616d706c652f7773",
                    PeerIdDerivation.dialled(DerivedIdScope.PerHub("wss://hub.example/ws"), null).toHexString(),
                )
            },
            {
                assertEquals(
                    "03" + "0005" + "6875622d31" + "01" + "0005" + "7461622d32",
                    PeerIdDerivation.dialled(DerivedIdScope.PerHub("hub-1"), "tab-2").toHexString(),
                )
            },
            // not wire vectors: made up for a test, or broken on purpose
        )
    }

    /**
     * Over a loom whose derived ids are per hub, a stored persona presents one id in every room on the
     * hub, the identity module's id over the hub's bytes; two personas present two, and one persona on
     * two hubs presents two. An ephemeral persona stays per room and the device derives nothing.
     */
    @Test
    fun overAPerHubLoomAStoredPersonaPresentsOneIdPerHub() = runTest {
        val store = fakeKeyStore(93)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val me = ActAs.Persona(personas.mint(Random(1)), personas)
        val other = ActAs.Persona(personas.mint(Random(2)), personas)
        val scheme = store.keyScheme
        val ephemeral = ActAs.Ephemeral(EphemeralPersona.mint(Random(3), scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) })
        val hub1 = PerHubLoom(InMemoryLoom(), "hub-1")
        val hub2 = PerHubLoom(InMemoryLoom(), "hub-2")
        val tableA = InMemoryTag("table-a", "host-1")
        val tableB = InMemoryTag("table-b", "host-2")
        val onHub1 = PeerId(derivedPeerIdValue(me.persona.key.id, PeerIdDerivation.dialled(DerivedIdScope.PerHub("hub-1"), null)))

        assertAll(
            { assertEquals(onHub1, PeerIdDerivation.of(me, tableA, hub1, null), "the id over the hub's bytes") },
            { assertEquals(onHub1, PeerIdDerivation.of(me, tableB, hub1, null), "the same id in another room on the hub") },
            { assertEquals(onHub1, PeerIdDerivation.of(me, Pattern("table-c"), hub1, null), "and in a room it hosts there") },
            { assertNotEquals(PeerIdDerivation.of(me, tableA, plain, null), PeerIdDerivation.of(me, tableB, plain, null), "rig: per room on a plain loom") },
            { assertNotEquals(onHub1, PeerIdDerivation.of(other, tableA, hub1, null), "two personas, two ids on one hub") },
            { assertNotEquals(onHub1, PeerIdDerivation.of(me, tableA, hub2, null), "one persona, two hubs, two ids") },
            { assertNotEquals(PeerIdDerivation.of(me, tableA, hub1, "tab-1"), PeerIdDerivation.of(me, tableA, hub1, "tab-2"), "two instances, two ids on one hub") },
            { assertEquals(PeerIdDerivation.of(ephemeral, tableA, plain, null), PeerIdDerivation.of(ephemeral, tableA, hub1, null), "an ephemeral persona stays per room") },
            { assertNotEquals(PeerIdDerivation.of(ephemeral, tableA, hub1, null), PeerIdDerivation.of(ephemeral, tableB, hub1, null), "two ephemeral rooms never share an id") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, tableA, hub1, null), "the device keeps its loom's id") },
        )
    }

    /** A keyed hub declared per hub keys the per-hub id under the persona's key, the same in every room. */
    @Test
    fun overAKeyedPerHubLoomThePerHubIdIsALabelUnderThePersonasKey() = runTest {
        val store = fakeKeyStore(94)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val me = ActAs.Persona(personas.mint(Random(1)), personas)
        val hub = PerHubLoom(InMemoryLoom(), "hub-1", keyed = true)
        val label = derivedPeerIdValue(me.persona.key.id, PeerIdDerivation.dialled(DerivedIdScope.PerHub("hub-1"), null))
        val expected = PeerId(me.persona.key.id.value + "/" + label)

        assertAll(
            { assertEquals(expected, PeerIdDerivation.of(me, InMemoryTag("table-a", "h"), hub, null)) },
            { assertEquals(expected, PeerIdDerivation.of(me, InMemoryTag("table-b", "h"), hub, null)) },
        )
    }
}
