package us.tractat.kuilt.identity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64

/**
 * A passkey's signature on a persona statement: one WebAuthn assertion whose challenge is the
 * statement's hash, and the relying party it was made for.
 *
 * A passkey does not sign the bytes it is given. The browser wraps them: it writes a small JSON
 * document, the [clientDataJson], naming the challenge; the authenticator then signs its own
 * [authenticatorData] followed by the SHA-256 of that JSON, and returns the [signature] in DER. So a
 * statement signed by a passkey carries all three, and a verifier rebuilds the signed bytes from
 * them. [rpId] travels beside them because the verifier needs it and nothing else names it: the
 * persona committed to the passkey together with its rpId ([CommittedKey]), and the commitment is
 * blinded.
 *
 * An assertion counts as a signature on a layout when all of these hold:
 *
 * - The [clientDataJson] is a JSON object whose `type` is the string `"webauthn.get"`, whose
 *   `challenge` is the string the unpadded base64url of the layout's hash spells, exactly, and whose
 *   `origin` is the string `https://` followed by [rpId], exactly. The origin is compared as a
 *   string, not parsed as a URL: `http://`, any port (`:443` included), a subdomain, a trailing `/`
 *   or a change of case is refused. A browser writes the origin of the page that asked, so an
 *   assertion a page on any other origin gets from the passkey never counts. `crossOrigin` and
 *   `topOrigin` are not read.
 * - The [authenticatorData] is at least 37 bytes. Its first 32 are SHA-256 of [rpId]'s UTF-8, and
 *   its flags byte has user presence (`0x01`) set. User verification is not required.
 * - The [signature] is a strict DER `ECDSA-Sig-Value` and is the signer's ES256 signature (ECDSA on
 *   P-256 over SHA-256) of `authenticatorData ‖ SHA-256(clientDataJson)`. No other algorithm counts.
 *
 * **The rpId must be dedicated to persona signing.** A login and a statement signature look the same
 * to the person touching the key, so a relying party that also does ordinary logins could set a
 * login's challenge to a statement's hash and collect a signature on it. Binding the rpId keeps every
 * other site out; only keeping the rpId for persona signing keeps its own logins out, and no verifier
 * can check that.
 *
 * **The origin rule has two costs.** A board served from `http://localhost` cannot hold a passkey
 * that signs statements, since its origin is never `https://localhost`. And an Android app's passkey
 * reports no web origin of this shape but its own, `android:apk-key-hash:` and its signing
 * certificate's hash. Those count only where the checking key scheme lists them, exactly
 * ([KeyScheme.passkeyOrigins], set by [DeviceKeyStore.acceptingPasskeyOrigins]).
 *
 * [rpId] is 1 to [CommittedKey.MAX_RP_ID_SIZE] bytes of well-formed UTF-8, and the four parts encode
 * to at most [Layout.MAX_FIELD_SIZE] bytes, the largest a statement's signer list carries. Two are
 * equal when all four parts are.
 */
public class WebAuthnSignature(
    /** The passkey's relying party id, such as `example.com`: the one its persona committed to. */
    public val rpId: String,
    authenticatorData: ByteArray,
    clientDataJson: ByteArray,
    signature: ByteArray,
) {
    private val rpIdBytes: ByteArray = StatementCodec.text(rpId)
    private val authenticatorDataBytes: ByteArray = authenticatorData.copyOf()
    private val clientDataJsonBytes: ByteArray = clientDataJson.copyOf()
    private val signatureBytes: ByteArray = signature.copyOf()

    init {
        require(rpIdBytes.isNotEmpty()) { "a WebAuthn signature names its relying party, so its rpId is not empty" }
        require(rpIdBytes.size <= CommittedKey.MAX_RP_ID_SIZE) {
            "an rpId is at most ${CommittedKey.MAX_RP_ID_SIZE} UTF-8 bytes, not ${rpIdBytes.size}"
        }
        val size = parts().sumOf { Layout.U16_SIZE + it.size }
        require(size <= Layout.MAX_FIELD_SIZE) {
            "a WebAuthn signature encodes to at most ${Layout.MAX_FIELD_SIZE} bytes, not $size"
        }
    }

    /** A copy of the authenticator's data: the rpId hash, the flags, the signature counter, and any extensions. */
    public val authenticatorData: ByteArray get() = authenticatorDataBytes.copyOf()

    /** A copy of the JSON the browser wrote and the authenticator signed the hash of. */
    public val clientDataJson: ByteArray get() = clientDataJsonBytes.copyOf()

    /** A copy of the ECDSA signature, in DER. */
    public val signature: ByteArray get() = signatureBytes.copyOf()

    /** This assertion as [signer]'s [StatementSignature] of kind [SignatureKind.WebAuthn]. */
    public fun toStatementSignature(signer: DidKey): StatementSignature = StatementSignature(signer, SignatureKind.WebAuthn, encode())

    /**
     * The four parts, each behind a `u16` big-endian length: the rpId's UTF-8, the authenticator
     * data, the client data JSON, the DER signature. A [StatementSignature]'s value for this kind.
     */
    internal fun encode(): ByteArray {
        val parts = parts()
        val out = ByteArray(parts.sumOf { Layout.U16_SIZE + it.size })
        var at = 0
        for (part in parts) {
            Layout.u16(part.size).copyInto(out, at)
            part.copyInto(out, at + Layout.U16_SIZE)
            at += Layout.U16_SIZE + part.size
        }
        return out
    }

    private fun parts(): List<ByteArray> = listOf(rpIdBytes, authenticatorDataBytes, clientDataJsonBytes, signatureBytes)

    /**
     * Whether this is [signer]'s signature on the layout whose hash is [layoutHash], by every rule
     * in the class's KDoc, with the ECDSA check run in [scheme] and the origin `https://<rpId>` or
     * exactly one of [scheme]'s [passkey origins][KeyScheme.passkeyOrigins], compared as strings: a
     * listed origin never matches by prefix, and a scheme that lists none is the class KDoc's rule
     * alone. The origins come from [scheme] and nowhere else, so no caller can check a signature in
     * one scheme against another's list. Never throws on bad input: anything malformed is `false`.
     *
     * Whether [signer] and [rpId] are a key the persona committed to is not asked here: that is the
     * persona's rules', which hold its commitments ([verifiedCommittedKeys] names the pairs to look for).
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all, which is not a
     *   verdict on the signature.
     */
    internal suspend fun verify(
        signer: DidKey,
        layoutHash: StatementHash,
        scheme: KeyScheme,
    ): Boolean {
        if (!holdsFieldsFor(layoutHash, scheme.passkeyOrigins)) return false
        val raw = derSignatureToRawOrNull(signatureBytes) ?: return false
        return scheme.verify(signer, authenticatorDataBytes + Sha256.digest(clientDataJsonBytes), raw)
    }

    /** Every check but the signature's: the rpId hash, user presence, the type, the challenge and the origin. */
    private fun holdsFieldsFor(layoutHash: StatementHash, accepted: Set<PasskeyOrigin>): Boolean {
        if (authenticatorDataBytes.size < MIN_AUTHENTICATOR_DATA_SIZE) return false
        val rpIdHash = authenticatorDataBytes.copyOfRange(0, RP_ID_HASH_SIZE)
        if (!rpIdHash.contentEquals(Sha256.digest(rpIdBytes))) return false
        if (authenticatorDataBytes[RP_ID_HASH_SIZE].toInt() and USER_PRESENT == 0) return false
        val clientData = clientDataOrNull(clientDataJsonBytes) ?: return false
        return clientData.stringMember("type") == ASSERTION_TYPE &&
            clientData.stringMember("challenge") == challenge(layoutHash) &&
            clientData.stringMember("origin")?.let { it == origin(rpId) || accepted.any { listed -> listed.value == it } } == true
    }

    override fun equals(other: Any?): Boolean = other is WebAuthnSignature &&
        rpId == other.rpId &&
        authenticatorDataBytes.contentEquals(other.authenticatorDataBytes) &&
        clientDataJsonBytes.contentEquals(other.clientDataJsonBytes) &&
        signatureBytes.contentEquals(other.signatureBytes)

    override fun hashCode(): Int {
        var result = rpId.hashCode()
        result = result * 31 + authenticatorDataBytes.contentHashCode()
        result = result * 31 + clientDataJsonBytes.contentHashCode()
        return result * 31 + signatureBytes.contentHashCode()
    }

    override fun toString(): String =
        "WebAuthnSignature(\"$rpId\", authenticatorData=${authenticatorDataBytes.toHexString()}, " +
            "clientDataJson=${clientDataJsonBytes.decodeToString()}, signature=${signatureBytes.toHexString()})"

    internal companion object {
        /** The rpId hash, the flags byte and the 4-byte signature counter: the least an assertion's data holds. */
        const val MIN_AUTHENTICATOR_DATA_SIZE: Int = 37
        private const val RP_ID_HASH_SIZE = 32
        private const val USER_PRESENT = 0x01
        private const val ASSERTION_TYPE = "webauthn.get"
        private const val PARTS = 4

        private val CHALLENGE_BASE64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

        /** The challenge a passkey signs [layoutHash] under: the hash's unpadded base64url. */
        fun challenge(layoutHash: StatementHash): String = CHALLENGE_BASE64.encode(layoutHash.bytesUnsafe())

        /**
         * The one origin a passkey's assertion for [rpId] may name unless a verifier lists others
         * ([PasskeyOrigin]): `https://` and the rpId, with no port and no path. Compared as a
         * string, never parsed as a URL, so nothing normalises a near miss into a match.
         */
        fun origin(rpId: String): String = "https://$rpId"

        /**
         * The signature [bytes] holds, as [encode] writes it, or `null` when it is not exactly four
         * `u16`-framed parts with an rpId [WebAuthnSignature] accepts. Never throws. The parts'
         * contents are [verify]'s to judge.
         */
        fun decodeOrNull(bytes: ByteArray): WebAuthnSignature? {
            // The constructor refuses an encoding past this, so it is refused here first and decode never throws.
            if (bytes.size > Layout.MAX_FIELD_SIZE) return null
            val parts = ArrayList<ByteArray>(PARTS)
            var at = 0
            repeat(PARTS) {
                if (bytes.size - at < Layout.U16_SIZE) return null
                val length = Layout.u16At(bytes, at)
                at += Layout.U16_SIZE
                if (bytes.size - at < length) return null
                parts += bytes.copyOfRange(at, at + length)
                at += length
            }
            if (at != bytes.size) return null
            val rpId = StatementCodec.textOrNull(parts[0]) ?: return null
            if (rpId.isEmpty() || parts[0].size > CommittedKey.MAX_RP_ID_SIZE) return null
            return WebAuthnSignature(rpId, parts[1], parts[2], parts[3])
        }

        private fun clientDataOrNull(bytes: ByteArray): JsonObject? {
            val text = StatementCodec.textOrNull(bytes) ?: return null
            return try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (_: IllegalArgumentException) {
                // kotlinx's JSON parser refuses with a SerializationException, an IllegalArgumentException.
                null
            }
        }

        private fun JsonObject.stringMember(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
}

/** The bytes in each of `r` and `s` in the raw form [DidKey.verify] reads. */
private const val SCALAR_SIZE = 32

/**
 * [der], a DER `ECDSA-Sig-Value` (`SEQUENCE { r INTEGER, s INTEGER }`), as the 64-byte raw `r ‖ s`
 * that [KeyScheme.verify] reads, or `null` unless [der] is exactly that in strict DER: short-form
 * lengths that match, each integer positive, minimally encoded, and at most 32 bytes of magnitude,
 * and nothing after the sequence. One value then has one encoding, and a P-384 or other wider
 * signature never reads as a P-256 one. Encoding work only; whether `r` and `s` are in range is the
 * verifier's.
 */
internal fun derSignatureToRawOrNull(der: ByteArray): ByteArray? {
    // A P-256 signature is at most 72 bytes, so every length here fits the short form.
    if (der.size < 2 || der[0] != DER_SEQUENCE) return null
    val length = der[1].toInt() and 0xFF
    if (length >= DER_LONG_FORM || length != der.size - 2) return null
    var at = 2
    val scalars = ArrayList<ByteArray>(2)
    repeat(2) {
        if (der.size - at < 2 || der[at] != DER_INTEGER) return null
        val size = der[at + 1].toInt() and 0xFF
        at += 2
        if (size == 0 || size >= DER_LONG_FORM || der.size - at < size) return null
        val first = der[at].toInt() and 0xFF
        // Negative, or a leading zero byte the next byte's top bit does not need.
        if (first and 0x80 != 0) return null
        if (first == 0 && (size == 1 || der[at + 1].toInt() and 0x80 == 0)) return null
        val magnitude = if (first == 0) der.copyOfRange(at + 1, at + size) else der.copyOfRange(at, at + size)
        if (magnitude.size > SCALAR_SIZE) return null
        scalars += ByteArray(SCALAR_SIZE - magnitude.size) + magnitude
        at += size
    }
    return if (at == der.size) scalars[0] + scalars[1] else null
}

private const val DER_SEQUENCE: Byte = 0x30
private const val DER_INTEGER: Byte = 0x02
private const val DER_LONG_FORM = 0x80
