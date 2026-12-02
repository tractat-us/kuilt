package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.algorithms.SHA256
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [Sha256] against the JDK's own SHA-256, reached through cryptography-kotlin's provider, on
 * random inputs. The vectors in `Sha256Test` pin four lengths; this covers the lengths between them,
 * across the one- and two-block padding edges at 55 and 56 bytes and their multiples.
 */
class Sha256CrossCheckTest {
    @Test
    fun matchesCryptographyKotlinOnRandomInputs() {
        val jdk = platformProvider().get(SHA256).hasher()
        val random = Random(SEED)
        var compared = 0
        repeat(INPUTS) {
            val bytes = random.nextBytes(random.nextInt(0, MAX_LENGTH + 1))
            assertEquals(
                jdk.hashBlocking(bytes).toHexString(),
                Sha256.digest(bytes).toHexString(),
                "a ${bytes.size}-byte input from seed $SEED",
            )
            compared++
        }
        // The loop is the whole test: count it, so an empty one cannot pass.
        assertEquals(INPUTS, compared, "inputs compared")
    }

    private companion object {
        const val SEED = 3920
        const val INPUTS = 200

        // Four 64-byte blocks and change, so the draws land on both sides of every padding edge.
        const val MAX_LENGTH = 300
    }
}
