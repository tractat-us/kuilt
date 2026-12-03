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
 * **Version `0x02`** is written once the list holds anything v1 cannot: a persona, or an entry this
 * build carries without reading. One entry per subject:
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
 * [decode] is strict about everything this encoder writes: anything it would not have written is
 * `null`, never a partial list, because a list read short is revocations forgotten. The one thing it
 * does not refuse is a v2 entry under an arm it does not know but whose frame is whole: a later
 * build's kind of subject. That entry is kept as bytes in [Contents.unread], and [encode] writes it
 * back in its place, so a rollback to this build neither refuses the host a start nor drops the later
 * build's revocations. Skipping it here is safe: this build cannot decode a [Grant] to a subject it
 * has no arm for, so no pass that entry would void can reach [GrantTrust] here.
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

    /**
     * A list as its store holds it: the [cutoffs] this build reads, and the v2 entries it does not,
     * each whole (arm, length, subject, cutoff), to be written back unchanged.
     */
    class Contents(val cutoffs: Map<GrantSubject, Long>, val unread: List<ByteArray>)

    /** [cutoffs], with [unread] carried, as v1 when every subject is a key and nothing is carried; else v2. */
    fun encode(cutoffs: Map<GrantSubject, Long>, unread: List<ByteArray> = emptyList()): ByteArray {
        val keys = cutoffs.keys.filterIsInstance<GrantSubject.Key>()
        return if (unread.isEmpty() && keys.size == cutoffs.size) {
            encodeV1(keys.associate { it.key to cutoffs.getValue(it) })
        } else {
            encodeV2(cutoffs, unread)
        }
    }

    fun decode(bytes: ByteArray): Contents? {
        if (bytes.size < HEADER_SIZE || !bytes.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) return null
        return when (bytes[MAGIC.size]) {
            V1 -> decodeV1(bytes)?.let { Contents(it, emptyList()) }
            V2 -> decodeV2(bytes)
            else -> null
        }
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

    private fun encodeV2(cutoffs: Map<GrantSubject, Long>, unread: List<ByteArray>): ByteArray {
        val entries = cutoffs.map { (subject, cutoff) -> head(subject) + cutoff.toBigEndian() } + unread
        val sorted = entries.sortedWith { a, b -> compareUnsigned(a.headOf(), b.headOf()) }
        return sorted.fold(MAGIC + byteArrayOf(V2)) { out, entry -> out + entry }
    }

    private fun decodeV2(bytes: ByteArray): Contents? {
        val cutoffs = LinkedHashMap<GrantSubject, Long>()
        val unread = mutableListOf<ByteArray>()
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
                else -> unread += bytes.copyOfRange(at, end)
            }
            at = end
        }
        return Contents(cutoffs, unread)
    }

    /** The arm, length and subject of [subject]'s v2 entry: everything before its cutoff. */
    private fun head(subject: GrantSubject): ByteArray {
        val (arm, body) = when (subject) {
            is GrantSubject.Key -> ARM_KEY to subject.key.compressedPoint()
            is GrantSubject.Persona -> ARM_PERSONA to subject.persona.hashBytes()
        }
        return byteArrayOf(arm, (body.size ushr BYTE_BITS).toByte(), body.size.toByte()) + body
    }

    /** A whole v2 entry's bytes before its cutoff. */
    private fun ByteArray.headOf(): ByteArray = copyOfRange(0, size - CUTOFF_SIZE)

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
