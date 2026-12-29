package us.tractat.kuilt.websocket

import kotlin.test.Test
import kotlin.test.assertEquals

/** Where a host answers with a nonce, which the dialler of another release asks for (#4572). Don't change it. */
class NoncePathGoldenVectorTest {
    // wire vectors: where a host answers with a nonce
    @Test
    fun thePath() = assertEquals("/kuilt-nonce", KtorDeviceProof.NONCE_PATH)
    // end of wire vectors
}
