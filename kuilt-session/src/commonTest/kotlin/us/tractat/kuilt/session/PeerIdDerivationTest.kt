@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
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
            { assertEquals("0100077461626c652d3700", PeerIdDerivation.dialled(Pattern("table-7")).toHexString()) },
            {
                assertEquals(
                    "0100077461626c652d37010006726f6f6d2d31",
                    PeerIdDerivation.dialled(Pattern("table-7", maxPeers = 4, roomKey = "room-1")).toHexString(),
                    "a room key is present; maxPeers is not in it",
                )
            },
            { assertEquals("0200077461626c652d370006686f73742d3100", PeerIdDerivation.dialled(InMemoryTag("table-7", "host-1")).toHexString()) },
            {
                assertEquals(
                    "0200077461626c652d370006686f73742d31010006726f6f6d2d31",
                    PeerIdDerivation.dialled(InMemoryTag("table-7", "host-1", "room-1")).toHexString(),
                )
            },
            { assertEquals("020005636166c3a900016800", PeerIdDerivation.dialled(InMemoryTag("café", "h")).toHexString(), "UTF-8, counted in bytes") },
        )
    }

    /**
     * An instance follows the room's bytes behind a present byte (#4256), and no instance adds nothing,
     * so the vectors above are the bytes of a factory built with none.
     */
    @Test
    fun instanceGoldenVectors() {
        assertAll(
            { assertEquals("0100077461626c652d3700" + "01" + "0005" + "7461622d32", PeerIdDerivation.dialled(Pattern("table-7"), "tab-2").toHexString()) },
            {
                assertEquals(
                    "0200077461626c652d370006686f73742d31010006726f6f6d2d31" + "01" + "0005" + "7461622d32",
                    PeerIdDerivation.dialled(InMemoryTag("table-7", "host-1", "room-1"), "tab-2").toHexString(),
                )
            },
            { assertEquals("0100077461626c652d3700", PeerIdDerivation.dialled(Pattern("table-7"), instance = null).toHexString(), "no instance, no trailer") },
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
            { assertNotEquals(PeerIdDerivation.of(stored, tag, plain), PeerIdDerivation.of(stored, tag, plain, "tab-1"), "an instance is not the default") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, tag, plain, "tab-1"), "the device derives nothing, instance or not") },
        )
    }

    /** The pattern's limit on the room is not its name: one persona, one id, whatever the limit. */
    @Test
    fun maxPeersDoesNotChangeTheId() {
        assertEquals(
            PeerIdDerivation.dialled(Pattern("table-7", maxPeers = 2)).toHexString(),
            PeerIdDerivation.dialled(Pattern("table-7", maxPeers = 8)).toHexString(),
        )
    }

    @Test
    fun aNameTooLongToCountIsRefused() {
        assertFailsWith<IllegalArgumentException> { PeerIdDerivation.dialled(InMemoryTag("x".repeat(65_536), "h")) }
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
            { assertEquals(PeerId(derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(tag))), PeerIdDerivation.of(stored, tag, plain)) },
            { assertEquals(PeerId(derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(pattern))), PeerIdDerivation.of(stored, pattern, plain)) },
            { assertEquals(PeerId(derivedPeerIdValue(ephemeral.persona.key.id, PeerIdDerivation.dialled(tag))), PeerIdDerivation.of(ephemeral, tag, plain)) },
            { assertNotEquals(PeerIdDerivation.of(stored, tag, plain), PeerIdDerivation.of(ephemeral, tag, plain), "two keys, two ids") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, tag, plain), "the device keeps its loom's id") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, pattern, plain)) },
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
        val derived = derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(tag))

        assertAll(
            { assertTrue(keyed.capability().keyedPeerIds, "rig: the loom says its ids are keyed") },
            { assertEquals(PeerId(stored.persona.key.id.value + "/" + derived), PeerIdDerivation.of(stored, tag, keyed)) },
            {
                assertEquals(
                    PeerId(stored.persona.key.id.value + "/" + derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(pattern))),
                    PeerIdDerivation.of(stored, pattern, keyed),
                )
            },
            {
                assertEquals(
                    PeerId(ephemeral.persona.key.id.value + "/" + derivedPeerIdValue(ephemeral.persona.key.id, PeerIdDerivation.dialled(tag))),
                    PeerIdDerivation.of(ephemeral, tag, keyed),
                )
            },
            { assertTrue('/' !in derived, "a derived id is never split by the separator") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, tag, keyed), "the device derives nothing on a keyed loom either") },
        )
    }
}
