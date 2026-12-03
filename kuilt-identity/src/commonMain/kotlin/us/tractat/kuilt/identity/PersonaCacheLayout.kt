package us.tractat.kuilt.identity

/**
 * The bytes a [PersonaCache] keeps in its store: what a restarted host reads back.
 *
 * The ASCII magic `KPC`, a version byte (`0x01`), then:
 * - the issued set: a 4-byte big-endian count, then each persona's [StatementHash.SIZE]-byte
 *   inception hash, sorted by unsigned bytes, no repeats;
 * - the entries, least recently admitted first: a 4-byte count, then per entry a 4-byte count of
 *   statements, each a 4-byte length and that many bytes of the statement's wire. An entry's first
 *   statement is its inception.
 *
 * [decode] is strict: anything this encoder would not have written, trailing bytes included, is
 * `null`, never a partial cache, because a cache read short is revocations forgotten. It checks the
 * framing only; [PersonaCache.open] decodes and checks each statement.
 */
internal object PersonaCacheLayout {
    private val MAGIC = byteArrayOf('K'.code.toByte(), 'P'.code.toByte(), 'C'.code.toByte())
    private const val VERSION: Byte = 0x01
    private const val U32_SIZE = 4
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFF

    fun encode(issued: Set<PersonaId>, entries: List<List<ByteArray>>): ByteArray {
        val out = ArrayList<ByteArray>()
        out += MAGIC
        out += byteArrayOf(VERSION)
        val hashes = issued.map { StatementHash(it.hashBytes()) }.sorted()
        out += u32(hashes.size)
        hashes.forEach { out += it.bytes }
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

    fun decode(bytes: ByteArray): Pair<Set<PersonaId>, List<List<ByteArray>>>? {
        val reader = Reader(bytes)
        if (reader.take(MAGIC.size)?.contentEquals(MAGIC) != true) return null
        if (reader.take(1)?.singleOrNull() != VERSION) return null
        val issuedCount = reader.u32() ?: return null
        val issued = LinkedHashSet<PersonaId>()
        var previous: StatementHash? = null
        repeat(issuedCount) {
            val hash = StatementHash(reader.take(StatementHash.SIZE) ?: return null)
            if (previous != null && hash <= previous) return null
            previous = hash
            issued += PersonaId.of(hash)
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
        return if (reader.atEnd) issued to entries else null
    }

    private fun u32(value: Int): ByteArray = ByteArray(U32_SIZE) { (value ushr (BYTE_BITS * (U32_SIZE - 1 - it))).toByte() }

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
    }
}
