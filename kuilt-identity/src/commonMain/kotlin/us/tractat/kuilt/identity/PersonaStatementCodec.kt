package us.tractat.kuilt.identity

import us.tractat.kuilt.crdt.Dot

/**
 * The encodings persona statements share, over [Layout] and [StatementCodec]: causal fields,
 * commitment lists, and the signer list after the layout. Each reader returns `null` for bytes the
 * matching writer could not have produced, and throws nothing but [UnsupportedAlgorithmException]
 * (below). Every decoder calls them inside [readTotally], the one place that exception is caught,
 * so [PersonaStatement.decode] stays total.
 *
 * **Causal fields** are layout fields of their own, after a one-byte causal tag:
 *
 * | Arm | Fields |
 * |---|---|
 * | [CausalFields.Device] | `0x01` · dot (the signer's 33-byte point, an 8-byte big-endian seq) · prev (32 bytes, or empty at seq 1) · context |
 * | [CausalFields.Recovery] | `0x02` · signer (the recovery key's 33-byte point) · context |
 *
 * Both arms name the statement's proposer ([proposerOf]): the dot's key, or the recovery signer. The
 * layout is what the hash covers, so every copy of a statement has the same proposer.
 *
 * A context is its entries back to back, each a 33-byte point, an 8-byte big-endian seq and a
 * 32-byte hash, sorted by point bytes, then seq, then hash, with no entry twice and no device key
 * (seq 1 or more) twice.
 *
 * **The wire form** is the layout, then the signer list: a `u16` count of at least one, then per
 * signature the signer's 33-byte point, a kind byte (`0x01` P-256, `0x02` WebAuthn), and a
 * `u16`-length-prefixed value: 64 raw `r ‖ s` bytes for P-256, a [WebAuthnSignature]'s encoding
 * (rpId, authenticator data, client data JSON and DER signature, each behind a `u16` length) for
 * WebAuthn. The first is the proposer's: [signaturesOrNull] refuses a list
 * whose first signer is any other key.
 *
 * **A key's first byte names its algorithm** (personas spec § Crypto agility, A1 and A2). It is a
 * tag from the one registry shared with `:kuilt-seal`, whose table lives on `SealPublicKey`'s KDoc:
 * `0x02`/`0x03` P-256 compressed (every key this build writes), `0x04` P-256 uncompressed (a
 * `SealPublicKey`, never a persona signing key), `0x01` reserved for a digest reference, `0x00`,
 * `0x06` and `0x07` never a tag, and anything else unassigned.
 *
 * Every key in a persona layout is one of two kinds. A **reference** names a key at a fixed 33
 * bytes: the dot's key, each context entry's key, a revocation's revoked key and each kept key, and
 * each signer-list signer ([referenceOrNull]). An **introduction** carries a key whole in a field
 * of its own, whose `u16` length frames it: an inception's first key, an endorsement's endorsed
 * key, a recovery-signed statement's signer, and every sealing key ([introductionOrNull],
 * [PersonaSealingKey.introductionOrNull]). A later key longer than 33 bytes is introduced whole once
 * and referenced everywhere else by `0x01` and the SHA-256 of its introduction bytes.
 *
 * **One principle decides the refusal.** A lead byte that is never a tag (`0x00`, `0x06`, `0x07`)
 * is [StatementRefusal.Malformed]. Any other lead this build cannot read in this field is
 * [StatementRefusal.UnsupportedAlgorithm], whether it is unassigned or assigned to something this
 * build does not read here: `0x01`, and `0x04` in every persona key field, the sealing keys
 * included. The tag is read before the length, so a later key at its own length is refused as an
 * unknown algorithm, never as a wrong length; a tag this build reads (`0x02`/`0x03`) at any length
 * but 33 is [StatementRefusal.Malformed]. A signature whose kind byte is neither of the two above
 * is [StatementRefusal.UnsupportedAlgorithm] too. The readers signal it by throwing
 * [UnsupportedAlgorithmException], so the first refusal met in reading order is the reason given.
 *
 * Two more rules make a later algorithm an addition rather than a migration:
 *
 * - **A signature counts only in a kind its signer's algorithm allows.** Today a device-signed
 *   statement's proposer counts only as [SignatureKind.P256] ([proposerKind]); a later hybrid key's
 *   statement will stand only on a hybrid signature, never on a P-256 one alone. The kind byte
 *   stays, since one P-256 key signs two ways.
 * - **A commitment covers the key's introduction bytes** ([Commitment]): for every key today that
 *   is its 33-byte compressed point, so the bytes are the same, and a later key needs no new rule.
 */
internal object PersonaStatementCodec {
    const val CAUSAL_DEVICE: Byte = 0x01
    const val CAUSAL_RECOVERY: Byte = 0x02

    /** How many layout fields each arm's causal fields take. */
    const val DEVICE_CAUSAL_FIELDS: Int = 4
    const val RECOVERY_CAUSAL_FIELDS: Int = 3

    private const val SEQ_SIZE = Long.SIZE_BYTES
    private const val DOT_SIZE = COMPRESSED_POINT_SIZE + SEQ_SIZE
    private const val ENTRY_SIZE = COMPRESSED_POINT_SIZE + SEQ_SIZE + StatementHash.SIZE

    /** The smallest signer-list entry: a point, a kind byte and an empty `u16`-framed value. */
    private const val MIN_SIGNATURE_ENTRY_SIZE = COMPRESSED_POINT_SIZE + 1 + Layout.U16_SIZE

    private const val KIND_P256: Byte = 0x01
    private const val KIND_WEBAUTHN: Byte = 0x02

    /** [causal]'s layout fields: four for a device-signed statement, three for a recovery-signed one. */
    fun causal(causal: CausalFields): List<ByteArray> = when (causal) {
        is CausalFields.Device -> listOf(
            byteArrayOf(CAUSAL_DEVICE),
            causal.point + StatementCodec.time(causal.dot.seq),
            causal.prev?.bytesUnsafe()?.copyOf() ?: ByteArray(0),
            context(causal.context),
        )
        is CausalFields.Recovery -> listOf(byteArrayOf(CAUSAL_RECOVERY), StatementCodec.key(causal.signer), context(causal.context))
    }

    /** The key that proposes a statement with these causal fields: the dot's key, or the recovery signer. */
    fun proposerOf(causal: CausalFields): DidKey = when (causal) {
        is CausalFields.Device -> DidKey.ofCompressedPoint(causal.point)
        is CausalFields.Recovery -> causal.signer
    }

    /**
     * The causal fields [fields] hold, or `null` unless they are exactly what [causal] writes for
     * one arm: the tag, then that arm's fields and no more.
     */
    fun causalOrNull(fields: List<ByteArray>): CausalFields? {
        val tag = fields.firstOrNull()?.singleOrNull() ?: return null
        return when (tag) {
            CAUSAL_DEVICE -> {
                if (fields.size != DEVICE_CAUSAL_FIELDS) return null
                val dot = dotOrNull(fields[1]) ?: return null
                val prev = when (fields[2].size) {
                    0 -> null
                    StatementHash.SIZE -> StatementHash(fields[2])
                    else -> return null
                }
                if ((dot.seq == 1L) != (prev == null)) return null
                val context = contextOrNull(fields[3]) ?: return null
                CausalFields.Device(dot, prev, context)
            }
            CAUSAL_RECOVERY -> {
                if (fields.size != RECOVERY_CAUSAL_FIELDS) return null
                val signer = introductionOrNull(fields[1]) ?: return null
                CausalFields.Recovery(signer, contextOrNull(fields[2]) ?: return null)
            }
            else -> null
        }
    }

    /** [entries], which are already in order, back to back. */
    fun context(entries: List<ContextEntry>): ByteArray {
        val out = ByteArray(entries.size * ENTRY_SIZE)
        entries.forEachIndexed { i, entry ->
            val at = i * ENTRY_SIZE
            entry.point.copyInto(out, at)
            StatementCodec.time(entry.seq).copyInto(out, at + COMPRESSED_POINT_SIZE)
            entry.hash.bytesUnsafe().copyInto(out, at + COMPRESSED_POINT_SIZE + SEQ_SIZE)
        }
        return out
    }

    /**
     * The entries [bytes] holds, or `null` unless it is whole entries, each a compressed point and a
     * seq of 0 or more, strictly in order with no device key twice.
     */
    fun contextOrNull(bytes: ByteArray): List<ContextEntry>? {
        if (bytes.size % ENTRY_SIZE != 0) return null
        val entries = (0 until bytes.size / ENTRY_SIZE).map { i ->
            val at = i * ENTRY_SIZE
            val key = referenceOrNull(bytes.copyOfRange(at, at + COMPRESSED_POINT_SIZE)) ?: return null
            val seq = StatementCodec.timeOrNull(bytes.copyOfRange(at + COMPRESSED_POINT_SIZE, at + COMPRESSED_POINT_SIZE + SEQ_SIZE))
            if (seq == null || seq < 0) return null
            val hash = StatementHash(bytes.copyOfRange(at + COMPRESSED_POINT_SIZE + SEQ_SIZE, at + ENTRY_SIZE))
            ContextEntry(key.replica, seq, hash)
        }
        return if (isCanonical(entries)) entries else null
    }

    private fun dotOrNull(bytes: ByteArray): Dot? {
        if (bytes.size != DOT_SIZE) return null
        val key = referenceOrNull(bytes.copyOfRange(0, COMPRESSED_POINT_SIZE)) ?: return null
        val seq = StatementCodec.timeOrNull(bytes.copyOfRange(COMPRESSED_POINT_SIZE, DOT_SIZE)) ?: return null
        if (seq < 1) return null
        return Dot(key.replica, seq)
    }

    /** [commitments], which are already sorted with no repeats, back to back. */
    fun commitments(commitments: List<Commitment>): ByteArray {
        val out = ByteArray(commitments.size * Commitment.SIZE)
        commitments.forEachIndexed { i, c -> c.bytesUnsafe().copyInto(out, i * Commitment.SIZE) }
        return out
    }

    /** The commitments [bytes] holds, or `null` unless it is whole commitments in strictly increasing order. */
    fun commitmentsOrNull(bytes: ByteArray): List<Commitment>? {
        if (bytes.size % Commitment.SIZE != 0) return null
        val list = (0 until bytes.size / Commitment.SIZE).map { Commitment(bytes.copyOfRange(it * Commitment.SIZE, (it + 1) * Commitment.SIZE)) }
        return if (list.zipWithNext().all { (a, b) -> a < b }) list else null
    }

    /**
     * [layout] followed by [signatures], the first being the proposer's: a persona statement's wire
     * form. Writes whatever list it is given, an empty one included, so a test can build a wire
     * [PersonaStatement.decode] must refuse.
     */
    fun wire(layout: ByteArray, signatures: List<StatementSignature>): ByteArray {
        val parts = ArrayList<ByteArray>(1 + 4 * signatures.size)
        parts += Layout.u16(signatures.size)
        for (signature in signatures) {
            parts += signature.signer.compressedPoint()
            parts += byteArrayOf(kindByte(signature.kind))
            parts += Layout.u16(signature.valueUnsafe().size)
            parts += signature.valueUnsafe()
        }
        val out = ByteArray(layout.size + parts.sumOf { it.size })
        layout.copyInto(out)
        var at = layout.size
        for (part in parts) {
            part.copyInto(out, at)
            at += part.size
        }
        return out
    }

    /**
     * The signer list that fills [wire] from [from] to its end, or `null` unless it is a count of at
     * least one followed by exactly that many well-formed signatures, the first by [proposer].
     *
     * [proposer] is the key the layout names ([proposerOf]). Refusing any other first signer here,
     * where every statement's decode reads its list, means no statement kind can forget to.
     */
    fun signaturesOrNull(wire: ByteArray, from: Int, proposer: DidKey): List<StatementSignature>? {
        if (wire.size - from < Layout.U16_SIZE) return null
        val count = Layout.u16At(wire, from)
        if (count == 0) return null
        var at = from + Layout.U16_SIZE
        // Sized by what the bytes can hold, not by the count they claim: a 2-byte count of 65 535 on a
        // short wire must not reserve 65 535 slots.
        val signatures = ArrayList<StatementSignature>(minOf(count, (wire.size - at) / MIN_SIGNATURE_ENTRY_SIZE))
        repeat(count) {
            if (wire.size - at < MIN_SIGNATURE_ENTRY_SIZE) return null
            val signer = referenceOrNull(wire.copyOfRange(at, at + COMPRESSED_POINT_SIZE)) ?: return null
            at += COMPRESSED_POINT_SIZE
            val kind = kindOf(wire[at])
            at += 1
            val length = Layout.u16At(wire, at)
            at += Layout.U16_SIZE
            if (wire.size - at < length) return null
            if (kind == SignatureKind.P256 && length != Layout.SIGNATURE_SIZE) return null
            val value = wire.copyOfRange(at, at + length)
            // StatementSignature requires it, so it is checked first, and decode stays total.
            if (kind == SignatureKind.WebAuthn && WebAuthnSignature.decodeOrNull(value) == null) return null
            signatures += StatementSignature(signer, kind, value)
            at += length
        }
        return if (at == wire.size && signatures.first().signer == proposer) signatures else null
    }

    private fun kindByte(kind: SignatureKind): Byte = when (kind) {
        SignatureKind.P256 -> KIND_P256
        SignatureKind.WebAuthn -> KIND_WEBAUTHN
    }

    /** The signature kind [byte] names. @throws UnsupportedAlgorithmException for a kind this build does not know. */
    private fun kindOf(byte: Byte): SignatureKind = when (byte) {
        KIND_P256 -> SignatureKind.P256
        KIND_WEBAUTHN -> SignatureKind.WebAuthn
        else -> throw UnsupportedAlgorithmException("signature kind 0x${byte.toHexString()}")
    }

    /**
     * The key a reference holds: [bytes] must be 33 bytes, led by `0x02` or `0x03`. `null` for any
     * other width or lead, syntax only, as [StatementCodec.keyOrNull].
     *
     * @throws UnsupportedAlgorithmException for a lead this build cannot read here: unassigned, `0x01` or `0x04`.
     */
    fun referenceOrNull(bytes: ByteArray): DidKey? {
        if (bytes.size != COMPRESSED_POINT_SIZE) return null
        requireReadableTag(bytes[0])
        return StatementCodec.keyOrNull(bytes)
    }

    /**
     * The key an introduction holds: a field whose own length frames it, so a later algorithm's key
     * may be any length. `null` for an empty field, a lead that is never a tag, or a P-256 key not
     * 33 bytes long.
     *
     * @throws UnsupportedAlgorithmException for a lead this build cannot read here (unassigned,
     *   `0x01` or `0x04`), at any length: the tag is read before the length.
     */
    fun introductionOrNull(bytes: ByteArray): DidKey? {
        requireReadableTag(bytes.firstOrNull() ?: return null)
        return StatementCodec.keyOrNull(bytes)
    }

    /**
     * Returns when [lead] is a key this build reads in a persona key field (`0x02`/`0x03`) or a
     * byte that is never a tag (`0x00`, `0x06`, `0x07`), which the caller refuses as malformed.
     *
     * @throws UnsupportedAlgorithmException for any other lead: unassigned, `0x01`, or `0x04`.
     */
    fun requireReadableTag(lead: Byte) {
        if (lead !in READABLE_OR_NEVER_A_TAG) throw UnsupportedAlgorithmException("key tag 0x${lead.toHexString()}")
    }

    /** `0x02`/`0x03` compressed P-256, and the never-tags `0x00`, `0x06`, `0x07`. */
    private val READABLE_OR_NEVER_A_TAG: Set<Byte> = setOf<Byte>(0x00, 0x02, 0x03, 0x06, 0x07)

    /**
     * What [read] came to, over this codec's readers: its value, [StatementRefusal.Malformed] for
     * `null`, or [StatementRefusal.UnsupportedAlgorithm] when a reader threw
     * [UnsupportedAlgorithmException]. The one place that exception is caught, so no decoder built on
     * these readers can let it escape.
     */
    inline fun <T : Any> readTotally(read: () -> T?): Read<T> = try {
        read()?.let { Read.Value(it) } ?: Read.Refused(StatementRefusal.Malformed)
    } catch (_: UnsupportedAlgorithmException) {
        Read.Refused(StatementRefusal.UnsupportedAlgorithm)
    }

    /** What [readTotally] came to. */
    sealed interface Read<out T : Any> {
        /** The value, or `null` for either refusal. */
        fun orNull(): T? = (this as? Value)?.value

        class Value<out T : Any>(val value: T) : Read<T>

        class Refused(val reason: StatementRefusal) : Read<Nothing>
    }
}

/**
 * A persona statement names a key tag or signature kind this build does not know: the signal
 * [PersonaStatementCodec]'s readers use for [StatementRefusal.UnsupportedAlgorithm]. Thrown only by
 * those readers, and caught only by [PersonaStatementCodec.readTotally], which every decoder over
 * them ([PersonaStatement.decodeOrRefusal], and [HostWelcome.decode] for the signer list it shares)
 * runs them inside, so it never leaves a decode.
 */
internal class UnsupportedAlgorithmException(what: String) : Exception("unsupported algorithm: $what")
