package us.tractat.kuilt.identity

/**
 * The field encodings the signed statements share, over [Layout]: how a key, a string and a signature
 * become bytes, and back. Each reader returns `null` for bytes the matching writer could not have
 * produced, and never throws, so a statement's `decode` stays total.
 */
internal object StatementCodec {
    /** A [DidKey] in a layout is its 33-byte compressed point. */
    fun key(key: DidKey): ByteArray = key.compressedPoint()

    /**
     * The [DidKey] whose compressed point is [bytes], or `null` when [bytes] is not 33 bytes led by
     * `0x02` or `0x03`. Syntax only, like [DidKey]'s own constructor: whether the point is on the
     * curve is [DidKey.verify]'s to decide, and it answers `false` for one that is not.
     */
    fun keyOrNull(bytes: ByteArray): DidKey? {
        if (bytes.size != COMPRESSED_POINT_SIZE) return null
        if (bytes[0] != EVEN_Y && bytes[0] != ODD_Y) return null
        return DidKey.ofCompressedPoint(bytes)
    }

    /**
     * A string in a layout is its UTF-8.
     *
     * Strict, like [textOrNull]: a lenient encoder replaces an unpaired surrogate (`?` on the JVM,
     * `EF BF BD` on wasmJs), so the signer would sign a value other than the one it was given, and
     * the signed bytes would differ by platform.
     *
     * @throws IllegalArgumentException when [value] holds an unpaired surrogate.
     */
    fun text(value: String): ByteArray = try {
        value.encodeToByteArray(0, value.length, throwOnInvalidSequence = true)
    } catch (e: CharacterCodingException) {
        throw IllegalArgumentException("a statement's text field is not well-formed UTF-16: it holds an unpaired surrogate", e)
    }

    /**
     * The string whose UTF-8 is [bytes] from [startIndex] to the end, or `null` when that is not
     * well-formed UTF-8. The strict decode refuses an overlong form or an encoded surrogate, so one
     * string has one spelling on the wire, and decoding then encoding gives back the same bytes.
     */
    fun textOrNull(bytes: ByteArray, startIndex: Int = 0): String? = try {
        bytes.decodeToString(startIndex = startIndex, endIndex = bytes.size, throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        null
    }

    /** A [PersonaId] in a layout is the [StatementHash.SIZE]-byte hash it names. */
    fun persona(persona: PersonaId): ByteArray {
        val bytes = Base58.decode(persona.value.removePrefix(PERSONA_PREFIX), StatementHash.SIZE)
        // A PersonaId is only ever made from a hash, or parsed as one, so this cannot fail.
        check(bytes != null && bytes.size == StatementHash.SIZE) { "persona $persona does not name a hash" }
        return bytes
    }

    /** The [PersonaId] naming the hash [bytes] holds, or `null` when [bytes] is not [StatementHash.SIZE] bytes. */
    fun personaOrNull(bytes: ByteArray): PersonaId? =
        if (bytes.size == StatementHash.SIZE) PersonaId.of(StatementHash(bytes)) else null

    /**
     * A persona a statement may or may not name: the empty field when [persona] is `null`, else
     * [persona]'s hash. The two cannot be confused, since a hash is never empty.
     */
    fun optionalPersona(persona: PersonaId?): ByteArray = persona?.let(::persona) ?: ByteArray(0)

    /**
     * What [optionalPersona] wrote into [bytes]: an [Optional] holding `null` for the empty field or
     * the persona for one hash, and `null` itself for anything else.
     */
    fun optionalPersonaOrNull(bytes: ByteArray): Optional<PersonaId>? =
        if (bytes.isEmpty()) Optional(null) else personaOrNull(bytes)?.let(::Optional)

    /**
     * A string a statement may or may not carry: the empty field when [value] is `null`, else
     * [PRESENT] then [value]'s UTF-8, so `null` and the empty string are two encodings.
     *
     * @throws IllegalArgumentException as [text] does.
     */
    fun optionalText(value: String?): ByteArray = value?.let { byteArrayOf(PRESENT) + text(it) } ?: ByteArray(0)

    /**
     * What [optionalText] wrote into [bytes]: an [Optional] holding `null` for the empty field or the
     * string for [PRESENT] followed by well-formed UTF-8, and `null` itself for anything else.
     */
    fun optionalTextOrNull(bytes: ByteArray): Optional<String>? = when {
        bytes.isEmpty() -> Optional(null)
        bytes[0] == PRESENT -> textOrNull(bytes, startIndex = 1)?.let(::Optional)
        else -> null
    }

    /** An optional field that decoded: [value] is `null` when the field named nothing. */
    class Optional<out T : Any>(val value: T?)

    /**
     * A time in a layout is a count of milliseconds as [TIME_SIZE] big-endian bytes. A [Grant]'s
     * are epoch milliseconds; a [ProofNonces] nonce's is milliseconds on the issuing instance's
     * own time source, which no other reader can interpret.
     */
    fun time(millis: Long): ByteArray =
        ByteArray(TIME_SIZE) { (millis ushr (Byte.SIZE_BITS * (TIME_SIZE - 1 - it))).toByte() }

    /** The milliseconds [bytes] holds, as [time] wrote them, or `null` when [bytes] is not [TIME_SIZE] bytes. */
    fun timeOrNull(bytes: ByteArray): Long? {
        if (bytes.size != TIME_SIZE) return null
        return bytes.fold(0L) { acc, byte -> (acc shl Byte.SIZE_BITS) or (byte.toLong() and 0xFF) }
    }

    /** A whole number in a layout is its eight big-endian bytes, sign bit first. */
    fun int64(value: Long): ByteArray = time(value)

    /** The number [bytes] holds, as [int64] wrote it, or `null` when [bytes] is not eight bytes. */
    fun int64OrNull(bytes: ByteArray): Long? = timeOrNull(bytes)

    /** A smaller whole number in a layout is its four big-endian bytes, sign bit first. */
    fun int32(value: Int): ByteArray =
        ByteArray(Int.SIZE_BYTES) { (value ushr (Byte.SIZE_BITS * (Int.SIZE_BYTES - 1 - it))).toByte() }

    /** The number [bytes] holds, as [int32] wrote it, or `null` when [bytes] is not four bytes. */
    fun int32OrNull(bytes: ByteArray): Int? {
        if (bytes.size != Int.SIZE_BYTES) return null
        return bytes.fold(0) { acc, byte -> (acc shl Byte.SIZE_BITS) or (byte.toInt() and 0xFF) }
    }

    /** A [VersionRange] in a layout is its oldest version, then its newest, each as [int32] writes it. */
    fun versions(range: VersionRange): ByteArray = int32(range.oldest) + int32(range.newest)

    /** The range [bytes] holds, as [versions] wrote it, or `null` when [bytes] is not eight bytes or is upside down. */
    fun versionsOrNull(bytes: ByteArray): VersionRange? {
        if (bytes.size != 2 * Int.SIZE_BYTES) return null
        val oldest = int32OrNull(bytes.copyOfRange(0, Int.SIZE_BYTES)) ?: return null
        val newest = int32OrNull(bytes.copyOfRange(Int.SIZE_BYTES, bytes.size)) ?: return null
        return VersionRange.ofOrNull(oldest, newest)
    }

    /**
     * [layout] followed by [signer]'s signature over it: a statement's wire form. The bytes signed
     * are the bytes sent, so a verifier never re-encodes anything to check them.
     *
     * @throws IllegalStateException when [signer] returns something other than a 64-byte signature,
     *   which breaks [DeviceKey.sign]'s contract and would make the wire unsplittable.
     */
    suspend fun signed(signer: DeviceKey, layout: ByteArray): ByteArray {
        val signature = signer.sign(layout)
        check(signature.size == Layout.SIGNATURE_SIZE) {
            "kuilt-identity: a DeviceKey returned a ${signature.size}-byte signature; raw r‖s for P-256 is ${Layout.SIGNATURE_SIZE}"
        }
        return layout + signature
    }

    /** Whether [wire]'s trailing signature is [signer]'s over the layout in front of it, in [scheme]. */
    @IdentityInternalApi
    suspend fun isSignedBy(wire: ByteArray, signer: DidKey, scheme: KeyScheme): Boolean {
        val (layout, signature) = Layout.split(wire) ?: return false
        return scheme.verify(signer, layout, signature)
    }

    /** The width of a time field: one `Long`. */
    const val TIME_SIZE: Int = Long.SIZE_BYTES

    private const val PERSONA_PREFIX = "persona:z"
    private const val PRESENT: Byte = 0x01
    private const val EVEN_Y: Byte = 0x02
    private const val ODD_Y: Byte = 0x03
}
