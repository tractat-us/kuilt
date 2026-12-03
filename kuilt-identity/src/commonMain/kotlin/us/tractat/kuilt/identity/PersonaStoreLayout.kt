package us.tractat.kuilt.identity

/**
 * The bytes a [PersonaStore] keeps in its [DurableStore][us.tractat.kuilt.store.DurableStore]: what
 * a restarted device reads back, so a format every later version must read.
 *
 * The ASCII magic `KPS`, a version byte (`0x01`), a 4-byte big-endian record count, then one record
 * per persona, sorted by persona id:
 *
 * | Field | Bytes |
 * |---|---|
 * | local device id | 32 ASCII lowercase hex characters |
 * | current handle | 32 ASCII lowercase hex characters |
 * | current generation | 4 bytes big-endian, at least 1 |
 * | former handles | a 4-byte count, then 32 ASCII characters each, sorted, no repeats |
 * | judged statements | a 4-byte count, then each wire form after its 4-byte length, sorted by hash |
 * | held statements | a 4-byte count, then each wire form after its 4-byte length, in arrival order |
 *
 * The persona's id is not stored: it is the hash of the one inception among the judged statements.
 *
 * [decode] is strict: anything this encoder would not have written is `null`, never a partial store,
 * because a store read short is personas forgotten. It checks the bytes and each statement's syntax;
 * whether the signatures are good is checked when the graph is rebuilt.
 */
internal object PersonaStoreLayout {
    private val MAGIC = byteArrayOf('K'.code.toByte(), 'P'.code.toByte(), 'S'.code.toByte())
    private const val VERSION: Byte = 0x01
    private const val HEX_SIZE = 32
    private const val U32_SIZE = 4
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFF

    /** One persona as stored. [judged] is in hash order and holds exactly one [Inception]. */
    class Record(
        val localDeviceId: String,
        val current: PersonaKeyHandle,
        val generation: Int,
        val former: List<PersonaKeyHandle>,
        val judged: List<PersonaScopedStatement>,
        val held: List<PersonaScopedStatement>,
    ) {
        val persona: PersonaId get() = judged.filterIsInstance<Inception>().single().persona
    }

    fun encode(records: List<Record>): ByteArray {
        val out = Output()
        out.bytes(MAGIC)
        out.bytes(byteArrayOf(VERSION))
        out.u32(records.size)
        for (record in records.sortedBy { it.persona.value }) {
            out.ascii(record.localDeviceId)
            out.ascii(record.current.value)
            out.u32(record.generation)
            val former = record.former.sortedBy { it.value }
            out.u32(former.size)
            former.forEach { out.ascii(it.value) }
            out.statements(record.judged.sortedBy { it.hash })
            out.statements(record.held)
        }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): List<Record>? {
        val input = Input(bytes)
        if (!input.take(MAGIC.size).contentEquals(MAGIC)) return null
        if (input.take(1).singleOrNull() != VERSION) return null
        val count = input.u32() ?: return null
        val records = ArrayList<Record>()
        val handles = HashSet<PersonaKeyHandle>()
        var previous: PersonaId? = null
        repeat(count) {
            val record = input.record() ?: return null
            val persona = record.persona
            if (previous != null && persona.value <= requireNotNull(previous).value) return null
            previous = persona
            for (handle in record.former + record.current) if (!handles.add(handle)) return null
            records += record
        }
        return if (input.atEnd) records else null
    }

    private fun Input.record(): Record? {
        val localDeviceId = hex() ?: return null
        val current = hex()?.let(::PersonaKeyHandle) ?: return null
        val generation = u32() ?: return null
        if (generation < 1) return null
        val formerCount = u32() ?: return null
        val former = ArrayList<PersonaKeyHandle>()
        repeat(formerCount) { former += PersonaKeyHandle(hex() ?: return null) }
        if (former.zipWithNext().any { (a, b) -> a.value >= b.value }) return null
        val judged = statements() ?: return null
        if (judged.zipWithNext().any { (a, b) -> a.hash >= b.hash }) return null
        val inception = judged.filterIsInstance<Inception>().singleOrNull() ?: return null
        val held = statements() ?: return null
        if ((judged + held).any { it.persona != inception.persona }) return null
        if (held.map { it.hash }.toSet().size != held.size || held.any { h -> judged.any { it.hash == h.hash } }) return null
        return Record(localDeviceId, current, generation, former, judged, held)
    }

    private fun Input.statements(): List<PersonaScopedStatement>? {
        val count = u32() ?: return null
        val out = ArrayList<PersonaScopedStatement>()
        repeat(count) {
            val size = u32() ?: return null
            if (size > remaining) return null
            val statement = PersonaStatement.decode(take(size)) as? PersonaScopedStatement ?: return null
            // One signature, its proposer's: the only form a graph stores.
            if (statement.signatures.size != 1) return null
            out += statement
        }
        return out
    }

    private fun Output.statements(statements: List<PersonaScopedStatement>) {
        u32(statements.size)
        for (s in statements) {
            val wire = s.wire
            u32(wire.size)
            bytes(wire)
        }
    }

    private class Output {
        private val parts = ArrayList<ByteArray>()

        fun bytes(b: ByteArray) {
            parts += b
        }

        fun u32(value: Int) {
            bytes(ByteArray(U32_SIZE) { i -> (value ushr (BYTE_BITS * (U32_SIZE - 1 - i))).toByte() })
        }

        fun ascii(value: String) {
            check(value.length == HEX_SIZE) { "a stored hex field is $HEX_SIZE characters" }
            bytes(value.encodeToByteArray())
        }

        fun toByteArray(): ByteArray {
            val out = ByteArray(parts.sumOf { it.size })
            var at = 0
            for (p in parts) {
                p.copyInto(out, at)
                at += p.size
            }
            return out
        }
    }

    private class Input(private val bytes: ByteArray) {
        private var at = 0

        val remaining: Int get() = bytes.size - at

        val atEnd: Boolean get() = at == bytes.size

        /** The next [size] bytes, or an empty array past the end, which no caller accepts. */
        fun take(size: Int): ByteArray {
            if (size > remaining) {
                at = bytes.size
                return ByteArray(0)
            }
            return bytes.copyOfRange(at, at + size).also { at += size }
        }

        /** A non-negative 4-byte big-endian count or length, or `null` past the end or above [Int.MAX_VALUE]. */
        fun u32(): Int? {
            if (remaining < U32_SIZE) return null
            var value = 0L
            repeat(U32_SIZE) { value = (value shl BYTE_BITS) or (bytes[at++].toLong() and BYTE_MASK.toLong()) }
            return if (value > Int.MAX_VALUE) null else value.toInt()
        }

        /** 32 lowercase hex characters, or `null`. */
        fun hex(): String? {
            if (remaining < HEX_SIZE) return null
            val field = take(HEX_SIZE)
            if (!field.all { it in '0'.code.toByte()..'9'.code.toByte() || it in 'a'.code.toByte()..'f'.code.toByte() }) return null
            return field.decodeToString()
        }
    }
}
