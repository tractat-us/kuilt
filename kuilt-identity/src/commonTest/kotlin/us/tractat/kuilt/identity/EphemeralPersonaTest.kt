package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * An ephemeral persona (personas Task 8.1): a key in memory, an inception, and nothing else. On real
 * P-256, so a mint is what an app gets.
 */
class EphemeralPersonaTest {
    /**
     * Two mints share nothing: not the persona, not the key, not the sealing key, and neither graph
     * holds the other's key valid. Both draw their salt from the same seed, so the difference comes
     * from the keys, which nothing a caller passes can make alike.
     */
    @Test
    fun twoMintsAreStrangers() = runTest {
        val first = EphemeralPersona.mint(Random(1))
        val second = EphemeralPersona.mint(Random(1))

        assertAll(
            { assertTrue(first.graph.isValid(first.key.id), "rig: the first key speaks for the first persona") },
            { assertTrue(second.graph.isValid(second.key.id), "rig: the second key speaks for the second persona") },
            { assertNotEquals(first.id, second.id) },
            { assertNotEquals(first.key.id, second.key.id) },
            { assertNotEquals(first.graph.inceptionStatement.firstSealingKey, second.graph.inceptionStatement.firstSealingKey) },
            { assertFalse(first.graph.isValid(second.key.id), "the first persona does not hold the second key") },
            { assertFalse(second.graph.isValid(first.key.id), "the second persona does not hold the first key") },
        )
    }

    /** The persona is its inception and nothing more, committing to no recovery method. */
    @Test
    fun anEphemeralPersonaIsItsInceptionAlone() = runTest {
        val persona = EphemeralPersona.mint(Random(2))
        val inception = assertIs<Inception>(persona.graph.statements.single())

        assertAll(
            { assertEquals(persona.id, inception.persona) },
            { assertEquals(persona.key.id, inception.firstKey) },
            { assertEquals(emptyList(), inception.recoveryCommitments) },
            { assertEquals(mapOf(persona.key.id to DeviceRank.Trusted), persona.graph.validKeys) },
        )
    }

    /**
     * The key a room is handed signs, and is not a [PersonaDeviceKey]: no persona write takes it, so
     * nothing can endorse, revoke or pair through it.
     */
    @Test
    fun theKeySignsButIsNoPersonaKey() = runTest {
        val persona = EphemeralPersona.mint(Random(3))
        val message = "a throwaway board".encodeToByteArray()
        val signature = persona.key.sign(message)
        val verifies = persona.key.id.verify(message, signature)

        assertAll(
            { assertTrue(verifies, "the key signs as the persona's first key") },
            { assertFalse(persona.key is PersonaDeviceKey, "no cast reaches a key a persona write would take") },
        )
    }
}
