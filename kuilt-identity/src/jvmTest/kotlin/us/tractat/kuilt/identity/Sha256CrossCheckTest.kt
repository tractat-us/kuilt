package us.tractat.kuilt.identity

import dev.whyoleg.cryptography.algorithms.SHA256
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [Sha256] against the JDK's own SHA-256, reached through cryptography-kotlin's provider. The
 * vectors in `Sha256Test` pin four lengths; this checks every length from 0 to [MAX_LENGTH] bytes,
 * each filled with seeded random bytes. That covers every padding position in the first four
 * blocks, including both sides of each edge: 55 bytes is the longest one-block message and 56 the
 * shortest that needs a second block, and likewise 119 and 120.
 */
class Sha256CrossCheckTest {
    @Test
    fun matchesCryptographyKotlinOnRandomInputs() {
        val jdk = platformProvider().get(SHA256).hasher()
        val random = Random(SEED)
        var compared = 0
        for (length in 0..MAX_LENGTH) {
            val bytes = random.nextBytes(length)
            assertEquals(
                jdk.hashBlocking(bytes).toHexString(),
                Sha256.digest(bytes).toHexString(),
                "a $length-byte input from seed $SEED",
            )
            compared++
        }
        // The loop is the whole test: count it, so an empty one cannot pass.
        assertEquals(MAX_LENGTH + 1, compared, "inputs compared")
    }

    private companion object {
        const val SEED = 3920

        // Four 64-byte blocks and change.
        const val MAX_LENGTH = 300
    }
}
