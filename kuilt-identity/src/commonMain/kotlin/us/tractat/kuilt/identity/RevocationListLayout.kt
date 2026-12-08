package us.tractat.kuilt.identity

/**
 * The bytes a [RevocationList] keeps in its store: what a restarted host reads back, so a format
 * every later version must read. Two versions, both after the ASCII magic `KRL` and a version byte.
 *
 * **Version `0x01`** holds keys only: one fixed-width entry per subject, its 33-byte compressed point
 * then its cutoff as an 8-byte big-endian epoch millisecond, sorted by the subject's name. It is the
 * only version the build before personas reads, and that build refuses any other, so [encode] keeps
 * writing it for as long as the list holds keys alone. A host that never revokes a persona stays
 * readable by the build before it.
 *
 * **Version `0x02`** is written once the list holds anything v1 cannot: a persona. One entry per
 * subject:
 *
 * | Field | Bytes |
 * |---|---|
 * | arm | `0x01` for [GrantSubject.Key], `0x02` for [GrantSubject.Persona] |
 * | length | the subject's size as a big-endian `u16`: 33 for a key, 32 for a persona |
 * | subject | the key's compressed point, or the persona's inception hash |
 * | cutoff | an 8-byte big-endian epoch millisecond |
 *
 * Entries are sorted by their bytes before the cutoff (arm, length, subject), unsigned, so keys come
 * before personas and one list always encodes to the same bytes.
 *
 * [decode] answers `null`, never a partial list, because a list read short is revocations
 * forgotten. It is strict about framing, entry sizes, order and duplicates, and about the subject
 * itself: a key must be a compressed point. It refuses a version it does not know, and a v2 entry under
 * an arm it does not know, however well framed. A later build's arm may narrow a subject this build
 * reads, such as one pass or one room, and skipping that entry would let a device it revoked back in
 * after a rollback. Refusing fails closed, as v1 refuses an unknown version.
 *
 * It accepts two things [encode] never writes: a v2 list holding keys alone, and a bare v2 header.
 * Both are lists v1 could hold, so the next [encode] writes them as v1.
 */
internal object RevocationListLayout {
    private val MAGIC = byteArrayOf('K'.code.toByte(), 'R'.code.toByte(), 'L'.code.toByte())
    private const val V1: Byte = 0x01
    private const val V2: Byte = 0x02
    private val HEADER_SIZE = MAGIC.size + 1
    private const val POINT_SIZE = 33
    private const val CUTOFF_SIZE = Long.SIZE_BYTES
    private const val V1_ENTRY_SIZE = POINT_SIZE + CUTOFF_SIZE
    private const val ARM_KEY: Byte = 0x01
    private const val ARM_PERSONA: Byte = 0x02
    private const val LENGTH_SIZE = 2
    private const val V2_HEAD_SIZE = 1 + LENGTH_SIZE
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFFL

    /** [cutoffs] as v1 when every subject is a key, else as v2. */
    fun encode(cutoffs: Map<GrantSubject, Long>): ByteArray {
        val keys = cutoffs.keys.filterIsInstance<GrantSubject.Key>()
        return if (keys.size == cutoffs.size) {
            encodeV1(keys.associate { it.key to cutoffs.getValue(it) })
        } else {
            encodeV2(cutoffs)
        }
    }

    /** The cutoffs [bytes] hold, or `null` when they are not a list this build reads whole. */
    fun decode(bytes: ByteArray): Map<GrantSubject, Long>? {
        if (bytes.size < HEADER_SIZE || !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) return null
        return when (bytes[MAGIC.size]) {
            V1 -> decodeV1(bytes)
            V2 -> decodeV2(bytes)
            else -> null
        }
    }

    /**
     * [cutoffs], persona subjects only, always as v2, a bare v2 header for none: the list a
     * `kuilt/revocations` statement carries ([PublishedRevocations]). One list has one encoding,
     * so the bytes a person signs are the bytes every verifier reads.
     */
    fun encodePersonas(cutoffs: Map<PersonaId, Long>): ByteArray =
        encodeV2(cutoffs.mapKeys { (persona, _) -> GrantSubject.Persona(persona) })

    /**
     * The persona cutoffs [bytes] hold, or `null` unless they are exactly what [encodePersonas]
     * writes: a v2 list holding personas alone. A v1 list, a key, or an arm this build does not know
     * is `null`, never a partial list.
     */
    fun decodePersonas(bytes: ByteArray): Map<PersonaId, Long>? {
        if (bytes.size < HEADER_SIZE || bytes[MAGIC.size] != V2) return null
        val cutoffs = decode(bytes) ?: return null
        return cutoffs.entries.associate { (subject, cutoff) -> ((subject as? GrantSubject.Persona) ?: return null).persona to cutoff }
    }

    private fun encodeV1(cutoffs: Map<DidKey, Long>): ByteArray {
        val out = ByteArray(HEADER_SIZE + cutoffs.size * V1_ENTRY_SIZE)
        MAGIC.copyInto(out)
        out[MAGIC.size] = V1
        cutoffs.entries.sortedBy { it.key.value }.forEachIndexed { i, (subject, cutoff) ->
            val at = HEADER_SIZE + i * V1_ENTRY_SIZE
            subject.compressedPoint().copyInto(out, at)
            cutoff.toBigEndian().copyInto(out, at + POINT_SIZE)
        }
        return out
    }

    private fun decodeV1(bytes: ByteArray): Map<GrantSubject, Long>? {
        val body = bytes.size - HEADER_SIZE
        if (body % V1_ENTRY_SIZE != 0) return null
        val cutoffs = LinkedHashMap<GrantSubject, Long>()
        var previous: DidKey? = null
        for (i in 0 until body / V1_ENTRY_SIZE) {
            val at = HEADER_SIZE + i * V1_ENTRY_SIZE
            val subject = keyOrNull(bytes.copyOfRange(at, at + POINT_SIZE)) ?: return null
            // Strictly after the previous entry, as the encoder sorts them; this also refuses a subject twice.
            if (previous != null && subject.value <= previous.value) return null
            previous = subject
            cutoffs[GrantSubject.Key(subject)] = bytes.longAt(at + POINT_SIZE)
        }
        return cutoffs
    }

    private fun encodeV2(cutoffs: Map<GrantSubject, Long>): ByteArray {
        val entries = cutoffs.map { (subject, cutoff) -> head(subject) to cutoff }
            .sortedWith { a, b -> compareUnsigned(a.first, b.first) }
        // One buffer sized up front, as v1 does: appending entry by entry copies the list once per entry.
        val out = ByteArray(HEADER_SIZE + entries.sumOf { (head, _) -> head.size + CUTOFF_SIZE })
        MAGIC.copyInto(out)
        out[MAGIC.size] = V2
        var at = HEADER_SIZE
        for ((head, cutoff) in entries) {
            head.copyInto(out, at)
            cutoff.toBigEndian().copyInto(out, at + head.size)
            at += head.size + CUTOFF_SIZE
        }
        return out
    }

    private fun decodeV2(bytes: ByteArray): Map<GrantSubject, Long>? {
        val cutoffs = LinkedHashMap<GrantSubject, Long>()
        var previous: ByteArray? = null
        var at = HEADER_SIZE
        while (at < bytes.size) {
            if (bytes.size - at < V2_HEAD_SIZE) return null
            val length = ((bytes[at + 1].toInt() and 0xFF) shl BYTE_BITS) or (bytes[at + 2].toInt() and 0xFF)
            val end = at + V2_HEAD_SIZE + length + CUTOFF_SIZE
            if (end > bytes.size) return null
            val head = bytes.copyOfRange(at, at + V2_HEAD_SIZE + length)
            // Strictly after the previous entry, as the encoder sorts them; this also refuses a subject twice.
            if (previous != null && compareUnsigned(head, previous) <= 0) return null
            previous = head
            val subject = head.copyOfRange(V2_HEAD_SIZE, head.size)
            val cutoff = bytes.longAt(end - CUTOFF_SIZE)
            when (bytes[at]) {
                ARM_KEY -> cutoffs[GrantSubject.Key(keyOrNull(subject) ?: return null)] = cutoff
                ARM_PERSONA -> cutoffs[GrantSubject.Persona(personaOrNull(subject) ?: return null)] = cutoff
                // A later build's arm: refused, not skipped, since skipping a revocation fails open.
                else -> return null
            }
            at = end
        }
        return cutoffs
    }

    /** The arm, length and subject of [subject]'s v2 entry: everything before its cutoff. */
    private fun head(subject: GrantSubject): ByteArray {
        val (arm, body) = when (subject) {
            is GrantSubject.Key -> ARM_KEY to subject.key.compressedPoint()
            is GrantSubject.Persona -> ARM_PERSONA to subject.persona.hashBytes()
        }
        return byteArrayOf(arm, (body.size ushr BYTE_BITS).toByte(), body.size.toByte()) + body
    }

    /** The key whose compressed point is [point], or `null` unless it is 33 bytes led by `0x02` or `0x03`. */
    private fun keyOrNull(point: ByteArray): DidKey? {
        if (point.size != POINT_SIZE) return null
        // The only syntax a 33-byte point can get wrong; checked here so `ofCompressedPoint` cannot throw.
        if (point[0] != 0x02.toByte() && point[0] != 0x03.toByte()) return null
        return DidKey.ofCompressedPoint(point)
    }

    private fun personaOrNull(hash: ByteArray): PersonaId? =
        if (hash.size != StatementHash.SIZE) null else PersonaId.of(StatementHash(hash))

    private fun Long.toBigEndian(): ByteArray = ByteArray(CUTOFF_SIZE) { (this ushr (BYTE_BITS * (CUTOFF_SIZE - 1 - it))).toByte() }

    private fun ByteArray.longAt(at: Int): Long {
        var value = 0L
        for (b in 0 until CUTOFF_SIZE) value = (value shl BYTE_BITS) or (this[at + b].toLong() and BYTE_MASK)
        return value
    }
}
