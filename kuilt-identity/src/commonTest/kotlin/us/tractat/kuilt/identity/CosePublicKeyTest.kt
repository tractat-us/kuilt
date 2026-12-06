package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [CosePublicKey]: a passkey's COSE_Key read as the [DidKey] its signatures verify under.
 *
 * [COSE] is the COSE_Key of [WebAuthnVectors.PASSKEY_POINT], the key that signed the WebAuthn vectors,
 * in the canonical CTAP2 order an authenticator writes (`1, 3, -1, -2, -3`). Its `y` was computed
 * outside kuilt, in Python, from the curve equation and the compressed point's parity.
 */
class CosePublicKeyTest {
    private val x = WebAuthnVectors.PASSKEY_POINT.substring(2)

    private fun cose(
        kty: String = "0102",
        alg: String = "0326",
        crv: String = "2001",
        xs: String = "215820$x",
        ys: String = "225820$Y",
        header: String = "a5",
        extra: String = "",
    ) = (header + kty + alg + crv + xs + ys + extra).hexToByteArray()

    @Test
    fun coseEc2P256ConvertsToTheSameDidKeyAsTheRawPoint() {
        val expected = DidKey.ofCompressedPoint(WebAuthnVectors.PASSKEY_POINT.hexToByteArray())
        val read = assertNotNull(CosePublicKey.decodeP256(COSE.hexToByteArray()))
        val reordered = assertNotNull(CosePublicKey.decodeP256(("a5" + "225820$Y" + "2001" + "215820$x" + "0326" + "0102").hexToByteArray()))
        val withExtensions = assertNotNull(CosePublicKey.decodeP256(("ffff" + COSE + "a1").hexToByteArray(), at = 2))
        assertAll(
            { assertEquals(COSE, cose().toHexString(), "rig: the builder spells the fixture") },
            { assertEquals(expected, read.key) },
            { assertEquals(COSE.length / 2, read.end, "it ends where the key does") },
            { assertEquals(expected, reordered.key, "in any order") },
            { assertEquals(expected, withExtensions.key, "read in place, with authenticator extensions after it") },
            { assertEquals(2 + COSE.length / 2, withExtensions.end) },
            {
                val negated = CosePublicKey.decodeP256(cose(ys = "225820$OTHER_Y"))?.key
                assertEquals(DidKey.ofCompressedPoint(("03" + x).hexToByteArray()), negated, "control: the other y for this x is the other key, read as itself")
            },
        )
    }

    @Test
    fun coseWithAnotherCurveOrAlgorithmIsRefused() {
        val refusals = mapOf(
            "P-384" to cose(crv = "2002"),
            "Ed25519, an OKP key" to cose(kty = "0101", crv = "2006"),
            "EdDSA" to cose(alg = "0327"),
            "ES384" to cose(alg = "033822"),
            "RS256" to cose(alg = "03390100"),
            "an RSA key" to cose(kty = "0103"),
            "a y that is not this x's" to cose(ys = "225820" + Y.dropLast(2) + "f7"),
            "an x off the curve" to cose(xs = "215820" + "00".repeat(31) + "05"),
            "a 31-byte x" to cose(xs = "21581f" + x.substring(2)),
            "a sixth entry" to cose(header = "a6", extra = "0401"),
            "four entries" to "a4010203262001215820$x".hexToByteArray(),
            "a repeated label" to cose(crv = "0102"),
            "cut short" to cose().copyOfRange(0, 70),
            "not a map" to "8501020326".hexToByteArray(),
        )
        assertAll(
            { assertNotNull(CosePublicKey.decodeP256(cose()), "control: the fixture itself reads") },
            *refusals.map { (name, bytes) -> { assertNull(CosePublicKey.decodeP256(bytes), name) } }.toTypedArray(),
        )
    }

    private companion object {
        const val Y = "84eef8171634f794156578a27e4c00c9a016006a7ad10e0596a4fb7cacba72f6"
        const val COSE = "a5010203262001215820ecbadd62f5f06a59b562fba48b2f935fc1028cea6c2ce0eff9c2f6bd8e76508a" +
            "22582084eef8171634f794156578a27e4c00c9a016006a7ad10e0596a4fb7cacba72f6"

        /** p − [Y]: the curve's other point with this x, a different key. Computed in Python. */
        const val OTHER_Y = "7b1107e7e9cb086cea9a875d81b3ff365fe9ff96852ef1fa695b048353458d09"
    }
}
