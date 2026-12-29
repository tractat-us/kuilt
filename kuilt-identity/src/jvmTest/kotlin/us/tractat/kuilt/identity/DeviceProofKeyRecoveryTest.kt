package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import java.math.BigInteger
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * Why a device proof signs its own subject (F6, #3990): an ECDSA signature verifies under a second
 * key anyone can compute from the signature and the message. Swapping the subject for an arbitrary
 * key fails whether or not the subject is signed, so only that computed key tells the two apart. This
 * computes it, on real P-256, and shows a proof re-labelled with it does not verify.
 *
 * JVM only: it needs point arithmetic, written here with `java.math.BigInteger`.
 */
class DeviceProofKeyRecoveryTest {
    @Test
    fun aKeyRecoveredFromTheSignatureDoesNotProveTheProof() = runTest {
        val device = DeviceKey.generate()
        val persona = PersonaId.of(StatementHash(ByteArray(StatementHash.SIZE) { it.toByte() }))
        val proof = DeviceProof.sign(device, "https://boards.example", "/board", byteArrayOf(1, 2, 3), persona)
        val (layout, signature) = assertNotNull(Layout.split(proof.wire))
        val recovered = recoveredKeys(layout, signature)
        val other = assertNotNull(recovered.firstOrNull { it != device.id }, "the rig: a second key verifies the signature")
        val otherVerifiesTheLayout = KeyScheme.P256.verify(other, layout, signature)
        val fields = assertNotNull(Layout.decode(layout, "kuilt/device-proof", 2, 6))
        val relabelled = assertNotNull(
            DeviceProof.decode(Layout.encode("kuilt/device-proof", 2, fields.withField(0, other.compressedPoint())) + signature),
            "the rig: the relabelled proof decodes",
        )
        val relabelledVerifies = relabelled.isSignedBySubject()
        val honestVerifies = proof.isSignedBySubject()
        assertAll(
            { assertTrue(device.id in recovered, "the rig: recovery finds the real key too") },
            { assertNotEquals(device.id, other) },
            { assertTrue(otherVerifiesTheLayout, "the rig: the recovered key verifies the signature over the original layout") },
            { assertEquals(other, relabelled.subject, "the rig: the proof now names the recovered key") },
            { assertFalse(relabelledVerifies, "relabelled with the recovered key, it does not verify") },
            { assertTrue(honestVerifies, "the control: the proof as signed") },
        )
    }

    /** Both keys an ECDSA P-256 signature [signature] (raw r ‖ s) over [message] verifies under. */
    private fun recoveredKeys(message: ByteArray, signature: ByteArray): List<DidKey> {
        val r = BigInteger(1, signature.copyOfRange(0, 32))
        val s = BigInteger(1, signature.copyOfRange(32, 64))
        val e = BigInteger(1, MessageDigest.getInstance("SHA-256").digest(message))
        val rInverse = r.modInverse(N)
        return listOf(false, true).map { odd ->
            val rPoint = Point(r, yAt(r, odd))
            // Q = r⁻¹ (s·R − e·G)
            val q = multiply(add(multiply(rPoint, s), negate(multiply(G, e.mod(N)))), rInverse)
            DidKey.ofCompressedPoint(compress(q))
        }
    }

    private data class Point(val x: BigInteger, val y: BigInteger)

    private fun yAt(x: BigInteger, odd: Boolean): BigInteger {
        val rhs = (x.pow(3) - THREE * x + B).mod(P)
        val y = rhs.modPow((P + BigInteger.ONE) / FOUR, P)
        return if (y.testBit(0) == odd) y else P - y
    }

    private fun negate(point: Point?): Point? = point?.let { Point(it.x, (P - it.y).mod(P)) }

    private fun add(a: Point?, b: Point?): Point? {
        if (a == null) return b
        if (b == null) return a
        if (a.x == b.x && (a.y + b.y).mod(P) == BigInteger.ZERO) return null
        val slope = if (a == b) {
            (THREE * a.x * a.x - THREE) * (BigInteger.TWO * a.y).modInverse(P)
        } else {
            (b.y - a.y) * (b.x - a.x).mod(P).modInverse(P)
        }.mod(P)
        val x = (slope * slope - a.x - b.x).mod(P)
        return Point(x, (slope * (a.x - x) - a.y).mod(P))
    }

    private fun multiply(point: Point?, scalar: BigInteger): Point? {
        var result: Point? = null
        var addend = point
        for (bit in 0 until scalar.bitLength()) {
            if (scalar.testBit(bit)) result = add(result, addend)
            addend = add(addend, addend)
        }
        return result
    }

    private fun compress(point: Point?): ByteArray {
        val q = assertNotNull(point, "the rig: the recovered point is not at infinity")
        val x = q.x.toByteArray().takeLast(32).toByteArray()
        return byteArrayOf(if (q.y.testBit(0)) 0x03 else 0x02) + ByteArray(32 - x.size) + x
    }

    private companion object {
        val P = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
        val N = BigInteger("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551", 16)
        val B = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
        val G = Point(
            BigInteger("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296", 16),
            BigInteger("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5", 16),
        )
        val THREE: BigInteger = BigInteger.valueOf(3)
        val FOUR: BigInteger = BigInteger.valueOf(4)
    }
}
