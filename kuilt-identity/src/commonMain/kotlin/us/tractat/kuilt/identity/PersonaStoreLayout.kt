package us.tractat.kuilt.identity

import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.PersonaStoreLayout")

/**
 * The bytes a [PersonaStore] keeps in its [DurableStore][us.tractat.kuilt.store.DurableStore]: what
 * a restarted device reads back, so a format every later version must read.
 *
 * Version 6, which [encode] writes once any persona has revoked an agent, is version 5 with one more
 * field at the end of each record, its agent cutoffs ([PersonaStore.revokeAgent]): a 4-byte count,
 * then per agent persona its 32-byte inception hash and its cutoff as an 8-byte big-endian epoch
 * millisecond, sorted by the hash's unsigned bytes, no repeats, never the record's own persona. While
 * no persona has revoked an agent, [encode] writes version 5, so a build from before the cut-off can
 * still open the store, as a [RevocationList] keeps its v1 bytes while it holds keys alone.
 *
 * Version 5: the ASCII magic `KPS`, a version byte (`0x05`), a flags byte, a
 * 4-byte big-endian record count, one record per persona sorted by persona id, then a 4-byte
 * tombstone count and one tombstone per retired persona this device forgot, sorted by persona id,
 * then a 4-byte count of pending mints and one per mint under way, sorted by handle. The flags byte
 * is `0x00`; `0x01` while a [PersonaStore.forgetAll] is under way ([wiping]), when the tombstone and
 * pending-mint counts are 0 and each record is a persona the wipe keeps, held, never being forgotten;
 * or `0x02` while a [PersonaStore.forgetPersonas] is under way. Each record:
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
 * | delegations issued | a 4-byte count, then each [Delegation]'s wire form after its 4-byte length, in the order they were signed |
 *
 * A credential id is `0x00` for none, or `0x01`, a 4-byte length from 1 to [RecordedRecovery.MAX_CREDENTIAL_ID], and
 * the bytes. An rpId is `0x00` for a method that is not a passkey, or `0x01`, a 2-byte big-endian
 * length from 1 to [CommittedKey.MAX_RP_ID_SIZE], and that many bytes of well-formed UTF-8. Methods
 * are sorted by `did:key`, with no repeats. A tombstone is its statements, written as judged
 * statements are: exactly one inception, sorted by hash.
 *
 * A pending mint is a [PersonaStore.mint] with recovery methods whose key has not been bound yet:
 * the key's 32-character handle, the inception's [Inception.SALT_SIZE]-byte salt, and a 4-byte count
 * of at least 1 and then each method, written as a record's are, in the order the mint's sources gave
 * them, with no two equal. Its handle is no record's. The mint writes it before its key signs the
 * inception and drops it in the write that binds the key, so a crash or a reload between the two
 * loses no passkey's rpId or credential id ([PendingMint]).
 *
 * A record's delegations are the ones [PersonaStore.delegate] signed for its persona. Each decodes as a
 * [Delegation] whose issuer is the record's persona, and no two are the same bytes. Their signatures
 * are not checked here, nor when the store opens: they are this device's own, and whoever is shown one
 * checks it.
 *
 * A wipe that keeps a persona writes its record under the `0x01` mark, and a build from before
 * [PersonaStore.forgetAll] could keep one reads those bytes as no store at all: it refuses to open
 * them rather than lose the kept persona, and the build that wrote them finishes the wipe.
 *
 * `PersonaStoreLayoutGoldenTest` holds fixed bytes of versions 2 to 5: held, being forgotten, a
 * tombstone, both marks, in version 3 a passkey's rpId, in version 4 a pending mint, and in version 5
 * a delegation.
 *
 * A [RecordedRecovery.P256] method is written with neither field; a [RecordedRecovery.Passkey] with
 * its rpId, and its credential id when it has one. Earlier builds also wrote a method with a credential
 * id and no rpId: a passkey kept without the rpId the writer's guard reads (#4105). [decode] skips
 * such a method in a record, and only it, with a warning naming the persona and the method, rather
 * than refuse the store: nothing the type can hold says what it was, and a store read short by one
 * recovery record forgets no persona. The app records the passkey again with its rpId. A pending
 * mint holding one is no store at all, since no build wrote that shape there.
 *
 * **What the bytes cannot tell apart.** A method written with neither field reads as
 * [RecordedRecovery.P256]. Every version 3 to 5 writer writes a passkey with its rpId, so there it is
 * one. But version 2 never kept an rpId, and earlier version 3 builds could keep a passkey with
 * neither field, and such a passkey reads back as a P-256 method: the layout holds nothing that says
 * otherwise, so [decode] does not guess. Neither format shipped in a release.
 *
 * Version 4 is version 5 without the delegations, and reads as a store whose personas signed none.
 * Version 3 is version 4 without the pending mints. Version 2 is version 3 without the rpIds;
 * [decode] reads its methods as having none, so a version 2 method with a credential id is skipped as
 * above, and one without is a P-256 method. Version 1, which the first build of [PersonaStore] wrote, also
 * has no flags byte, no state, no recovery index and no tombstones; [decode] reads it as a store with
 * none.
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
    private const val VERSION_3: Byte = 0x03
    private const val VERSION_4: Byte = 0x04
    private const val VERSION_5: Byte = 0x05
    private const val VERSION: Byte = 0x06
    private const val HASH_SIZE = 32
    private const val CUTOFF_SIZE = 8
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

    /**
     * One persona as stored. [judged] is in hash order and holds exactly one [Inception]. [delegations]
     * are the ones this device signed for the persona, oldest first.
     */
    class Record(
        val localDeviceId: String,
        val current: PersonaKeyHandle,
        val generation: Int,
        val former: List<PersonaKeyHandle>,
        val judged: List<PersonaScopedStatement>,
        val held: List<PersonaScopedStatement>,
        val forgetting: Boolean,
        val recovery: List<RecordedRecovery>,
        val delegations: List<Delegation> = emptyList(),
        /** The cutoff of each agent persona this persona revoked: [PersonaStore.revokeAgent]. */
        val agentCutoffs: Map<PersonaId, Long> = emptyMap(),
    ) {
        val persona: PersonaId get() = judged.filterIsInstance<Inception>().single().persona
    }

    /** A retired persona this device forgot: its tombstone's statements, exactly one an [Inception]. */
    class Tombstone(val statements: List<PersonaScopedStatement>) {
        val persona: PersonaId get() = statements.filterIsInstance<Inception>().single().persona
    }

    /** A mint under way on the key under [handle]: the [plan] its inception will sign, or already signed. */
    class PendingMint(val handle: PersonaKeyHandle, val plan: MintPlan)

    /**
     * A whole store: its records, tombstones and pending mints, or while [wiping] only the records of
     * the personas the wipe keeps; [clearing] under a forgetPersonas mark.
     */
    class Decoded(
        val records: List<Record>,
        val tombstones: List<Tombstone>,
        val wiping: Boolean,
        val clearing: Boolean,
        val pending: List<PendingMint> = emptyList(),
    )

    /**
     * The bytes of a store a [PersonaStore.forgetAll] is under way on, keeping [kept]: they name no
     * other persona. With nothing kept, the bytes every build wrote for the mark.
     *
     * @throws IllegalStateException when a kept record is being forgotten: [decode] refuses it.
     */
    fun wiping(kept: List<Record>): ByteArray {
        check(kept.none { it.forgetting }) { "a wipe keeps no persona that is being forgotten" }
        return encode(kept, emptyList(), FLAG_WIPING, emptyList())
    }

    /**
     * The bytes of a store: version 6 when a record holds an agent cutoff, else version 5.
     *
     * @throws IllegalStateException when [pending] holds a mint on a key a record holds, or two on one
     *   key: [decode] refuses both, so bytes written with either would lock every persona on the
     *   device out at the next open. Refused here, before the bytes land.
     */
    fun encode(records: List<Record>, tombstones: List<Tombstone>, clearing: Boolean = false, pending: List<PendingMint> = emptyList()): ByteArray =
        encode(records, tombstones, if (clearing) FLAG_CLEARING else NO_FLAGS, pending)

    private fun encode(records: List<Record>, tombstones: List<Tombstone>, flags: Byte, pending: List<PendingMint>): ByteArray {
        val bound = records.flatMap { it.former + it.current }.toSet()
        check(pending.none { it.handle in bound }) {
            "a pending mint on a bound persona key: ${pending.filter { it.handle in bound }.map { it.handle.value }}; the write that binds a key drops its plan"
        }
        check(pending.map { it.handle }.distinct().size == pending.size) { "two pending mints on one persona key" }
        val cutOff = records.any { it.agentCutoffs.isNotEmpty() }
        val out = Output()
        out.bytes(MAGIC)
        out.bytes(byteArrayOf(if (cutOff) VERSION else VERSION_5, flags))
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
            out.methods(record.recovery.sortedBy { it.method.value })
            out.u32(record.delegations.size)
            for (delegation in record.delegations) {
                val wire = delegation.wire
                out.u32(wire.size)
                out.bytes(wire)
            }
            if (cutOff) out.agentCutoffs(record.persona, record.agentCutoffs)
        }
        out.u32(tombstones.size)
        for (tombstone in tombstones.sortedBy { it.persona.value }) out.statements(tombstone.statements.sortedBy { it.hash })
        out.u32(pending.size)
        for (mint in pending.sortedBy { it.handle.value }) {
            check(mint.plan.methods.isNotEmpty()) { "a pending mint is kept only for a mint with recovery methods" }
            out.ascii(mint.handle.value)
            out.bytes(mint.plan.salt)
            out.methods(mint.plan.methods)
        }
        return out.toByteArray()
    }

    /** [cutoffs] behind their 4-byte count, each an agent's hash and its cutoff, in hash order. */
    private fun Output.agentCutoffs(persona: PersonaId, cutoffs: Map<PersonaId, Long>) {
        check(persona !in cutoffs) { "persona ${persona.value} holds a cutoff for itself" }
        val sorted = cutoffs.entries.map { (agent, cutoff) -> StatementHash(agent.hashBytes()) to cutoff }.sortedBy { it.first }
        u32(sorted.size)
        for ((hash, cutoff) in sorted) {
            bytes(hash.bytes)
            bytes(ByteArray(CUTOFF_SIZE) { i -> (cutoff ushr (BYTE_BITS * (CUTOFF_SIZE - 1 - i))).toByte() })
        }
    }

    /** [methods] behind their 4-byte count, each its point, its credential id field and its rpId field. */
    private fun Output.methods(methods: List<RecordedRecovery>) {
        u32(methods.size)
        for (r in methods) {
            bytes(r.method.compressedPoint())
            when (r) {
                is RecordedRecovery.P256 -> bytes(byteArrayOf(ABSENT, ABSENT))
                is RecordedRecovery.Passkey -> {
                    val id = r.credentialId
                    if (id == null) {
                        bytes(byteArrayOf(ABSENT))
                    } else {
                        bytes(byteArrayOf(PRESENT))
                        u32(id.size)
                        bytes(id)
                    }
                    val text = StatementCodec.text(r.rpId)
                    bytes(byteArrayOf(PRESENT))
                    bytes(Layout.u16(text.size))
                    bytes(text)
                }
            }
        }
    }

    fun decode(bytes: ByteArray): Decoded? {
        val input = Input(bytes)
        if (!input.take(MAGIC.size).contentEquals(MAGIC)) return null
        val version = input.take(1).singleOrNull()?.takeIf { it in VERSION_1..VERSION } ?: return null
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
        val pending = ArrayList<PendingMint>()
        if (version >= VERSION_4) {
            val pendingCount = input.u32() ?: return null
            repeat(pendingCount) {
                val mint = input.pendingMint() ?: return null
                if (pending.isNotEmpty() && mint.handle.value <= pending.last().handle.value) return null
                if (mint.handle in handles) return null
                pending += mint
            }
        }
        val wiping = flags == FLAG_WIPING
        if (wiping && (records.any { it.forgetting } || tombstones.isNotEmpty() || pending.isNotEmpty())) return null
        return if (input.atEnd) Decoded(records, tombstones, wiping, clearing = flags == FLAG_CLEARING, pending) else null
    }

    /** One pending mint: a handle, a salt, and at least one method, no two equal and none skipped; or `null`. */
    private fun Input.pendingMint(): PendingMint? {
        val handle = hex()?.let(::PersonaKeyHandle) ?: return null
        if (remaining < Inception.SALT_SIZE) return null
        val salt = take(Inception.SALT_SIZE)
        val count = u32() ?: return null
        val methods = ArrayList<RecordedRecovery>()
        repeat(count) { methods += method(withRpId = true)?.recorded ?: return null }
        if (methods.isEmpty() || methods.distinct().size != methods.size) return null
        return PendingMint(handle, MintPlan(salt, methods))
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
        val recovery = recovery(persona, withRpIds = version >= VERSION_3) ?: return null
        val delegations = if (version >= VERSION_5) delegations(persona) ?: return null else emptyList()
        val agentCutoffs = if (version >= VERSION) agentCutoffs(persona) ?: return null else emptyMap()
        return Record(localDeviceId, current, generation, former, judged, held, forgetting, recovery, delegations, agentCutoffs)
    }

    /** [persona]'s agent cutoffs: strictly in hash order, none its own; or `null`. */
    private fun Input.agentCutoffs(persona: PersonaId): Map<PersonaId, Long>? {
        val count = u32() ?: return null
        val out = LinkedHashMap<PersonaId, Long>()
        var previous: StatementHash? = null
        repeat(count) {
            if (remaining < HASH_SIZE + CUTOFF_SIZE) return null
            val hash = StatementHash(take(HASH_SIZE))
            if (previous != null && hash <= requireNotNull(previous)) return null
            previous = hash
            var cutoff = 0L
            take(CUTOFF_SIZE).forEach { cutoff = (cutoff shl BYTE_BITS) or (it.toLong() and BYTE_MASK.toLong()) }
            val agent = PersonaId.of(hash)
            if (agent == persona) return null
            out[agent] = cutoff
        }
        return out
    }

    /** [persona]'s delegations: each one of its own, none twice; or `null`. */
    private fun Input.delegations(persona: PersonaId): List<Delegation>? {
        val count = u32() ?: return null
        val out = ArrayList<Delegation>()
        repeat(count) {
            val size = u32() ?: return null
            if (size > remaining) return null
            val delegation = Delegation.decode(take(size))?.takeIf { it.issuer.persona == persona } ?: return null
            out += delegation
        }
        return out.takeIf { it.distinct().size == it.size }
    }

    /** Statements in hash order, exactly one of them an [Inception], all about its persona; or `null`. */
    private fun Input.judged(): List<PersonaScopedStatement>? {
        val judged = statements() ?: return null
        if (judged.zipWithNext().any { (a, b) -> a.hash >= b.hash }) return null
        val inception = judged.filterIsInstance<Inception>().singleOrNull() ?: return null
        return judged.takeIf { all -> all.all { it.persona == inception.persona } }
    }

    /**
     * [persona]'s recovery index; each method's rpId follows its credential id [withRpIds], as version
     * 3 writes it. A method with a credential id and no rpId, which earlier builds wrote, is skipped,
     * with a warning naming [persona] and the method.
     */
    private fun Input.recovery(persona: PersonaId, withRpIds: Boolean): List<RecordedRecovery>? {
        val count = u32() ?: return null
        val out = ArrayList<RecordedRecovery>()
        val read = ArrayList<DidKey>()
        repeat(count) {
            val method = method(withRpIds) ?: return null
            read += method.key
            val recorded = method.recorded
            if (recorded != null) {
                out += recorded
            } else {
                logger.warn {
                    "persona ${persona.value}: a recovery method ${method.key.value} kept with a credential id and no rpId, " +
                        "as an earlier build wrote a passkey, is not read back; record the passkey again with its rpId"
                }
            }
        }
        if (read.zipWithNext().any { (a, b) -> a.value >= b.value }) return null
        return out
    }

    /** A method as read: its [key], and what it records, `null` for a passkey kept without its rpId. */
    private class ReadMethod(val key: DidKey, val recorded: RecordedRecovery?)

    /**
     * The next method: its point, its credential id field, and its rpId field [withRpId]; or `null`
     * when any is damaged. A credential id with no rpId reads with nothing recorded, since nothing the
     * type holds says what it was; neither field reads as a P-256 method.
     */
    private fun Input.method(withRpId: Boolean): ReadMethod? {
        if (remaining < POINT_SIZE) return null
        val key = try {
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
        val rpId = if (!withRpId) {
            null
        } else {
            when (val field = rpId() ?: return null) {
                RpIdField.Absent -> null
                is RpIdField.Present -> field.rpId
            }
        }
        val recorded = when {
            rpId != null -> RecordedRecovery.Passkey(key, rpId, credentialId)
            credentialId == null -> RecordedRecovery.P256(key)
            else -> null
        }
        return ReadMethod(key, recorded)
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
