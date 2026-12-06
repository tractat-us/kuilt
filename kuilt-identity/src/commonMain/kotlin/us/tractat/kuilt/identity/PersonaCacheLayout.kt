package us.tractat.kuilt.identity

/**
 * The bytes a [PersonaCache] keeps in its store: what a restarted host reads back.
 *
 * The ASCII magic `KPC`, a version byte (`0x02`), then:
 * - the passes: a 4-byte big-endian count, then per persona its [StatementHash.SIZE]-byte inception
 *   hash and the 8-byte big-endian [Grant.notAfter] of the latest pass the host issued it (#4159),
 *   sorted by the hash's unsigned bytes, no repeats;
 * - the entries, least recently admitted first: a 4-byte count, then per entry a 4-byte count of
 *   statements, each a 4-byte length and that many bytes of the statement's wire. An entry's first
 *   statement is its inception.
 *
 * Version `0x01`, written before #4159, is the same with no `notAfter` after each hash. [decode]
 * still reads it, each pass as [Grant.NO_EXPIRY]: nothing says when those passes run out, so their
 * pins hold, as they did when it was written. [encode] writes only version `0x02`.
 *
 * [decode] is strict: anything this encoder would not have written, trailing bytes included, is
 * `null`, never a partial cache, because a cache read short is revocations forgotten. It checks the
 * framing only; [PersonaCache.open] decodes and checks each statement.
 */
internal object PersonaCacheLayout {
    private val MAGIC = byteArrayOf('K'.code.toByte(), 'P'.code.toByte(), 'C'.code.toByte())
    private const val VERSION_UNDATED: Byte = 0x01
    private const val VERSION: Byte = 0x02
    private const val U32_SIZE = 4
    private const val I64_SIZE = 8
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFF

    fun encode(passes: Map<PersonaId, Long>, entries: List<List<ByteArray>>): ByteArray {
        val out = ArrayList<ByteArray>()
        out += MAGIC
        out += byteArrayOf(VERSION)
        val sorted = passes.entries.map { (persona, notAfter) -> StatementHash(persona.hashBytes()) to notAfter }.sortedBy { it.first }
        out += u32(sorted.size)
        sorted.forEach { (hash, notAfter) ->
            out += hash.bytes
            out += i64(notAfter)
        }
        out += u32(entries.size)
        for (entry in entries) {
            out += u32(entry.size)
            for (wire in entry) {
                out += u32(wire.size)
                out += wire
            }
        }
        val bytes = ByteArray(out.sumOf { it.size })
        var at = 0
        for (part in out) {
            part.copyInto(bytes, at)
            at += part.size
        }
        return bytes
    }

    fun decode(bytes: ByteArray): Pair<Map<PersonaId, Long>, List<List<ByteArray>>>? {
        val reader = Reader(bytes)
        if (reader.take(MAGIC.size)?.contentEquals(MAGIC) != true) return null
        val dated = when (reader.take(1)?.singleOrNull()) {
            VERSION -> true
            VERSION_UNDATED -> false
            else -> return null
        }
        val passCount = reader.u32() ?: return null
        val passes = LinkedHashMap<PersonaId, Long>()
        var previous: StatementHash? = null
        repeat(passCount) {
            val hash = StatementHash(reader.take(StatementHash.SIZE) ?: return null)
            if (previous != null && hash <= previous) return null
            previous = hash
            passes[PersonaId.of(hash)] = if (dated) reader.i64() ?: return null else Grant.NO_EXPIRY
        }
        val entryCount = reader.u32() ?: return null
        val entries = ArrayList<List<ByteArray>>()
        repeat(entryCount) {
            val statementCount = reader.u32() ?: return null
            if (statementCount == 0) return null
            val entry = ArrayList<ByteArray>()
            repeat(statementCount) {
                val size = reader.u32() ?: return null
                entry += reader.take(size) ?: return null
            }
            entries += entry
        }
        return if (reader.atEnd) passes to entries else null
    }

    private fun u32(value: Int): ByteArray = ByteArray(U32_SIZE) { (value ushr (BYTE_BITS * (U32_SIZE - 1 - it))).toByte() }

    private fun i64(value: Long): ByteArray = ByteArray(I64_SIZE) { (value ushr (BYTE_BITS * (I64_SIZE - 1 - it))).toByte() }

    private class Reader(private val bytes: ByteArray) {
        private var at = 0
        val atEnd: Boolean get() = at == bytes.size

        fun take(size: Int): ByteArray? {
            if (size < 0 || size > bytes.size - at) return null
            return bytes.copyOfRange(at, at + size).also { at += size }
        }

        /** A non-negative 4-byte big-endian count, or `null` past the end or above [Int.MAX_VALUE]. */
        fun u32(): Int? {
            val raw = take(U32_SIZE) ?: return null
            var value = 0L
            raw.forEach { value = (value shl BYTE_BITS) or (it.toInt() and BYTE_MASK).toLong() }
            return value.takeIf { it <= Int.MAX_VALUE }?.toInt()
        }

        /** An 8-byte big-endian signed epoch millisecond, or `null` past the end. */
        fun i64(): Long? {
            val raw = take(I64_SIZE) ?: return null
            var value = 0L
            raw.forEach { value = (value shl BYTE_BITS) or (it.toInt() and BYTE_MASK).toLong() }
            return value
        }
    }
}
