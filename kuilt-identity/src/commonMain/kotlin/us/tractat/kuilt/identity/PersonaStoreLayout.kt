package us.tractat.kuilt.identity

/**
 * The bytes a [PersonaStore] keeps in its [DurableStore][us.tractat.kuilt.store.DurableStore]: what
 * a restarted device reads back, so a format every later version must read.
 *
 * Version 3, which [encode] writes: the ASCII magic `KPS`, a version byte (`0x03`), a flags byte, a
 * 4-byte big-endian record count, one record per persona sorted by persona id, then a 4-byte
 * tombstone count and one tombstone per retired persona this device forgot, sorted by persona id. The
 * flags byte is `0x00`; `0x01` while a [PersonaStore.forgetAll] is under way, when both counts are 0
 * ([wiping]); or `0x02` while a [PersonaStore.forgetPersonas] is under way. Each record:
 *
 * | Field | Bytes |
 * |---|---|
 * | local device id | 32 ASCII lowercase hex characters |
 * | current handle | 32 ASCII lowercase hex characters |
 * | current generation | 4 bytes big-endian, at least 1 |
 * | former handles | a 4-byte count, then 32 ASCII characters each, sorted, no repeats |
 * | judged statements | a 4-byte count, then each wire form after its 4-byte length, sorted by hash |
 * | held statements | a 4-byte count, then each wire form after its 4-byte length, in arrival order |
 * | state | `0x00` held, `0x01` being forgotten ([PersonaStore.forget]) |
 * | recovery index | a 4-byte count, then per method its 33-byte compressed point, its credential id and its rpId |
 *
 * A credential id is `0x00` for none, or `0x01`, a 4-byte length from 1 to [RecordedRecovery.MAX_CREDENTIAL_ID], and
 * the bytes. An rpId is `0x00` for a method that is not a passkey, or `0x01`, a 2-byte big-endian
 * length from 1 to [CommittedKey.MAX_RP_ID_SIZE], and that many bytes of well-formed UTF-8. Methods
 * are sorted by `did:key`, with no repeats. A tombstone is its statements, written as judged
 * statements are: exactly one inception, sorted by hash.
 *
 * `PersonaStoreLayoutGoldenTest` holds fixed bytes of versions 2 and 3: held, being forgotten, a
 * tombstone, both marks, and in version 3 a passkey's rpId.
 *
 * A [RecordedRecovery.P256] method is written with neither field; a [RecordedRecovery.Passkey] with
 * its rpId, and its credential id when it has one. Earlier builds also wrote a method with a credential
 * id and no rpId: a passkey kept without the rpId the writer's guard reads (#4105). [decode] skips
 * such a method, and only it, rather than refuse the store: nothing the type can hold says what it
 * was, and a store read short by one recovery record forgets no persona. The app records the passkey
 * again with its rpId.
 *
 * Version 2 is version 3 without the rpIds; [decode] reads its methods as having none, so a version 2
 * method with a credential id is skipped as above, and one without is a P-256 method. Version 1, which the first build of
 * [PersonaStore] wrote, also has no flags byte, no state, no recovery index and no tombstones;
 * [decode] reads it as a store with none.
 *
 * The persona's id is not stored: it is the hash of the one inception among the judged statements.
 *
 * [decode] is strict: anything this encoder would not have written is `null`, never a partial store,
 * because a store read short is personas forgotten. It checks the bytes and each statement's syntax;
 * whether the signatures are good is checked when the graph is rebuilt.
 */
internal object PersonaStoreLayout {
    private val MAGIC = byteArrayOf('K'.code.toByte(), 'P'.code.toByte(), 'S'.code.toByte())
    private const val VERSION_1: Byte = 0x01
    private const val VERSION_2: Byte = 0x02
    private const val VERSION: Byte = 0x03
    private const val NO_FLAGS: Byte = 0x00
    private const val FLAG_WIPING: Byte = 0x01
    private const val FLAG_CLEARING: Byte = 0x02
    private const val HELD: Byte = 0x00
    private const val FORGETTING: Byte = 0x01
    private const val ABSENT: Byte = 0x00
    private const val PRESENT: Byte = 0x01
    private const val HEX_SIZE = 32
    private const val POINT_SIZE = 33
    private const val U16_SIZE = 2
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
        val forgetting: Boolean,
        val recovery: List<RecordedRecovery>,
    ) {
        val persona: PersonaId get() = judged.filterIsInstance<Inception>().single().persona
    }

    /** A retired persona this device forgot: its tombstone's statements, exactly one an [Inception]. */
    class Tombstone(val statements: List<PersonaScopedStatement>) {
        val persona: PersonaId get() = statements.filterIsInstance<Inception>().single().persona
    }

    /** A whole store: its records and tombstones, or neither while [wiping]; [clearing] under a forgetPersonas mark. */
    class Decoded(val records: List<Record>, val tombstones: List<Tombstone>, val wiping: Boolean, val clearing: Boolean)

    /** The bytes of a store a [PersonaStore.forgetAll] is under way on. They name no persona. */
    fun wiping(): ByteArray = Output().apply {
        bytes(MAGIC)
        bytes(byteArrayOf(VERSION, FLAG_WIPING))
        u32(0)
        u32(0)
    }.toByteArray()

    fun encode(records: List<Record>, tombstones: List<Tombstone>, clearing: Boolean = false): ByteArray {
        val out = Output()
        out.bytes(MAGIC)
        out.bytes(byteArrayOf(VERSION, if (clearing) FLAG_CLEARING else NO_FLAGS))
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
            out.bytes(byteArrayOf(if (record.forgetting) FORGETTING else HELD))
            val recovery = record.recovery.sortedBy { it.method.value }
            out.u32(recovery.size)
            for (r in recovery) {
                out.bytes(r.method.compressedPoint())
                when (r) {
                    is RecordedRecovery.P256 -> out.bytes(byteArrayOf(ABSENT, ABSENT))
                    is RecordedRecovery.Passkey -> {
                        val id = r.credentialId
                        if (id == null) {
                            out.bytes(byteArrayOf(ABSENT))
                        } else {
                            out.bytes(byteArrayOf(PRESENT))
                            out.u32(id.size)
                            out.bytes(id)
                        }
                        val text = StatementCodec.text(r.rpId)
                        out.bytes(byteArrayOf(PRESENT))
                        out.bytes(Layout.u16(text.size))
                        out.bytes(text)
                    }
                }
            }
        }
        out.u32(tombstones.size)
        for (tombstone in tombstones.sortedBy { it.persona.value }) out.statements(tombstone.statements.sortedBy { it.hash })
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): Decoded? {
        val input = Input(bytes)
        if (!input.take(MAGIC.size).contentEquals(MAGIC)) return null
        val version = input.take(1).singleOrNull()?.takeIf { it == VERSION || it == VERSION_2 || it == VERSION_1 } ?: return null
        val v2 = version != VERSION_1
        val flags = if (v2) input.take(1).singleOrNull() ?: return null else NO_FLAGS
        if (flags != NO_FLAGS && flags != FLAG_WIPING && flags != FLAG_CLEARING) return null
        val count = input.u32() ?: return null
        val records = ArrayList<Record>()
        val handles = HashSet<PersonaKeyHandle>()
        var previous: PersonaId? = null
        repeat(count) {
            val record = input.record(version) ?: return null
            val persona = record.persona
            if (previous != null && persona.value <= requireNotNull(previous).value) return null
            previous = persona
            for (handle in record.former + record.current) if (!handles.add(handle)) return null
            records += record
        }
        val tombstones = ArrayList<Tombstone>()
        if (v2) {
            val tombstoneCount = input.u32() ?: return null
            var previousTombstone: PersonaId? = null
            repeat(tombstoneCount) {
                val tombstone = Tombstone(input.judged() ?: return null)
                val persona = tombstone.persona
                if (previousTombstone != null && persona.value <= requireNotNull(previousTombstone).value) return null
                if (records.any { it.persona == persona }) return null
                previousTombstone = persona
                tombstones += tombstone
            }
        }
        val wiping = flags == FLAG_WIPING
        if (wiping && (records.isNotEmpty() || tombstones.isNotEmpty())) return null
        return if (input.atEnd) Decoded(records, tombstones, wiping, clearing = flags == FLAG_CLEARING) else null
    }

    private fun Input.record(version: Byte): Record? {
        val localDeviceId = hex() ?: return null
        val current = hex()?.let(::PersonaKeyHandle) ?: return null
        val generation = u32() ?: return null
        if (generation < 1) return null
        val formerCount = u32() ?: return null
        val former = ArrayList<PersonaKeyHandle>()
        repeat(formerCount) { former += PersonaKeyHandle(hex() ?: return null) }
        if (former.zipWithNext().any { (a, b) -> a.value >= b.value }) return null
        val judged = judged() ?: return null
        val persona = judged.filterIsInstance<Inception>().single().persona
        val held = statements() ?: return null
        if (held.any { it.persona != persona }) return null
        if (held.map { it.hash }.toSet().size != held.size || held.any { h -> judged.any { it.hash == h.hash } }) return null
        if (version == VERSION_1) return Record(localDeviceId, current, generation, former, judged, held, forgetting = false, recovery = emptyList())
        val forgetting = when (take(1).singleOrNull()) {
            HELD -> false
            FORGETTING -> true
            else -> return null
        }
        val recovery = recovery(withRpIds = version == VERSION) ?: return null
        return Record(localDeviceId, current, generation, former, judged, held, forgetting, recovery)
    }

    /** Statements in hash order, exactly one of them an [Inception], all about its persona; or `null`. */
    private fun Input.judged(): List<PersonaScopedStatement>? {
        val judged = statements() ?: return null
        if (judged.zipWithNext().any { (a, b) -> a.hash >= b.hash }) return null
        val inception = judged.filterIsInstance<Inception>().singleOrNull() ?: return null
        return judged.takeIf { all -> all.all { it.persona == inception.persona } }
    }

    /**
     * The recovery index; each method's rpId follows its credential id [withRpIds], as version 3
     * writes it. A method with a credential id and no rpId, which earlier builds wrote, is skipped.
     */
    private fun Input.recovery(withRpIds: Boolean): List<RecordedRecovery>? {
        val count = u32() ?: return null
        val out = ArrayList<RecordedRecovery>()
        val read = ArrayList<DidKey>()
        repeat(count) {
            if (remaining < POINT_SIZE) return null
            val method = try {
                DidKey.ofCompressedPoint(take(POINT_SIZE))
            } catch (_: IllegalArgumentException) {
                return null
            }
            val credentialId = when (take(1).singleOrNull()) {
                ABSENT -> null
                PRESENT -> {
                    val size = u32() ?: return null
                    if (size !in 1..RecordedRecovery.MAX_CREDENTIAL_ID || size > remaining) return null
                    take(size)
                }
                else -> return null
            }
            val rpId = if (!withRpIds) {
                null
            } else {
                when (val field = rpId() ?: return null) {
                    RpIdField.Absent -> null
                    is RpIdField.Present -> field.rpId
                }
            }
            read += method
            when {
                rpId != null -> out += RecordedRecovery.Passkey(method, rpId, credentialId)
                credentialId == null -> out += RecordedRecovery.P256(method)
                // A passkey kept without its rpId: nothing the type holds says what it was.
                else -> Unit
            }
        }
        if (read.zipWithNext().any { (a, b) -> a.value >= b.value }) return null
        return out
    }

    /** A recovery method's rpId field as read: [Absent] for a method that is not a passkey, or [Present]. */
    private sealed interface RpIdField {
        object Absent : RpIdField

        class Present(val rpId: String) : RpIdField
    }

    /**
     * The next rpId field, or `null` when it is damaged (a flag other than 0 or 1, a length outside 1
     * to 255, a cut, or bytes that are not well-formed UTF-8).
     */
    private fun Input.rpId(): RpIdField? = when (take(1).singleOrNull()) {
        ABSENT -> RpIdField.Absent
        PRESENT -> {
            val field = take(U16_SIZE)
            val size = if (field.size == U16_SIZE) Layout.u16At(field, 0) else -1
            if (size !in 1..CommittedKey.MAX_RP_ID_SIZE || size > remaining) null else StatementCodec.textOrNull(take(size))?.let(RpIdField::Present)
        }
        else -> null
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
