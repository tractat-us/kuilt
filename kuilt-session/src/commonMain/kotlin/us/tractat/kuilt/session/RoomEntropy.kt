package us.tractat.kuilt.session

import org.kotlincrypto.random.CryptoRand
import kotlin.random.Random

/**
 * Where a room draws its random bytes: the nonce a joiner puts in each `Hello`, the nonce a host
 * challenges it with, the id of a host's run, and the pass id it gives each member it admits.
 *
 * Every room an app builds draws from [Secure], the platform's CSPRNG, and an app has nothing else
 * to pass: the only other source is opt-in, behind [SessionInternalApi]. A challenge is single-use
 * only while its nonces never repeat (#3210), so a predictable source in production would let a
 * recorded proof be replayed.
 *
 * The seeded source is for kuilt's own conformance rigs. A rig that builds one scene twice, such as
 * the two worlds of the anonymous-rooms row (#4324), needs the rooms in both to draw the same bytes at
 * the same steps. Drawn from the CSPRNG instead, two draws in one scene that match by chance look
 * like a value both rooms share.
 */
public class RoomEntropy private constructor(private val fill: (ByteArray) -> ByteArray) {

    /**
     * Draws from [random], so a rig that seeds it the same way gets the same nonces and ids at the
     * same steps. **Never in production**: these nonces are predictable, so they do not keep a
     * challenge single-use. A seeded [Random] is not thread-safe either, so share one only among rooms
     * that run on one single-threaded test dispatcher.
     */
    @SessionInternalApi
    public constructor(random: Random) : this({ random.nextBytes(it) })

    /** [size] fresh random bytes. */
    internal fun nextBytes(size: Int): ByteArray = fill(ByteArray(size))

    public companion object {
        /** The platform CSPRNG: what every room draws from unless a kuilt rig says otherwise. */
        public val Secure: RoomEntropy = RoomEntropy { CryptoRand.Default.nextBytes(it) }
    }
}
