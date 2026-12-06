@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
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

/**
 * The bytes a room derives its peer id over: golden vectors for [PeerIdDerivation.dialled], computed
 * outside kuilt from the layout its KDoc states, and the composition with the identity module's
 * derivation, whose own vectors are `DerivedPeerIdTest`'s.
 */
class PeerIdDerivationTest {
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
            { assertEquals(PeerId(derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(tag))), PeerIdDerivation.of(stored, tag)) },
            { assertEquals(PeerId(derivedPeerIdValue(stored.persona.key.id, PeerIdDerivation.dialled(pattern))), PeerIdDerivation.of(stored, pattern)) },
            { assertEquals(PeerId(derivedPeerIdValue(ephemeral.persona.key.id, PeerIdDerivation.dialled(tag))), PeerIdDerivation.of(ephemeral, tag)) },
            { assertNotEquals(PeerIdDerivation.of(stored, tag), PeerIdDerivation.of(ephemeral, tag), "two keys, two ids") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, tag), "the device keeps its loom's id") },
            { assertNull(PeerIdDerivation.of(ActAs.Device, pattern)) },
        )
    }
}
