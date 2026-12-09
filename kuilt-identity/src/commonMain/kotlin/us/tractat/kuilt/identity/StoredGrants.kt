package us.tractat.kuilt.identity

/**
 * The grants a store keeps, as the one record it writes to its `DurableStore`: a version byte, then
 * each grant's [Grant.wire] as a 4-byte big-endian length and its bytes.
 *
 * Shared by every store that keeps its grants on disk, so they cannot disagree about the record.
 * Grants are not secret, so the record is plain.
 *
 * **The frame is strict; a pass inside it need not be readable.** A wrong record version, a length
 * that runs past the end, bytes left over, or an element that does not open with a whole
 * `kuilt/grant` header make the whole record unreadable, and a store then drops it rather than keep
 * part of a record it cannot trust. An element that is framed and opens with a `kuilt/grant` header
 * but that [Grant.decode] refuses is a pass this build cannot read: a later version, or a later arm
 * in one, written by a newer build of the same app. It is skipped, not fatal, so one such pass does
 * not cost the device every other pass it holds. This rule has to be in the build that ships first,
 * because that is the build that meets the newer pass after a rollback.
 *
 * A skipped pass is still carried: [Record.keeping] keeps its bytes, so a store that adds a pass to
 * the record writes the skipped ones back as they were, and the newer build finds them again. It is
 * carried even when the readable passes beside it are dropped for having run out, since this build
 * cannot read when it runs out.
 */
internal object StoredGrants {
    private const val VERSION: Byte = 1
    private const val LENGTH_BYTES = 4
    private const val GRANT_TAG = "kuilt/grant"

    /**
     * The passes in one record: [grants], the ones this build reads, and the bytes of the ones it
     * cannot, kept so that writing the record back does not lose them.
     */
    class Record internal constructor(
        /** The passes this build reads, in the order the record holds them. */
        val grants: List<Grant>,
        private val unread: List<ByteArray>,
    ) {
        /** How many passes the record holds that this build cannot read. */
        val unreadCount: Int get() = unread.size

        /**
         * This record with [grant] kept by [List.keeping]'s rule at [now], the store's clock in epoch
         * milliseconds, or this same record when that rule leaves the grants as they were. The passes
         * this build cannot read are carried unchanged: their [Grant.notAfter] cannot be read either, so
         * a kept pass never drops one for having run out, and the newer build that wrote it judges it.
         */
        fun keeping(grant: Grant, now: Long, fresh: Boolean): Record {
            val next = grants.keeping(grant, now, fresh)
            return if (next === grants) this else Record(next, unread)
        }

        /**
         * This record without the passes naming [persona] or one of its [keys] ([List.forgetting]), or this same record when
         * none does. The passes this build cannot read are carried unchanged.
         */
        fun forgetting(persona: PersonaId, keys: Set<DidKey>): Record {
            val next = grants.forgetting(persona, keys)
            return if (next === grants) this else Record(next, unread)
        }

        /**
         * This record as a [DeviceKeyStore.forget] keeping [keep] leaves it ([List.keptThrough]). Unlike
         * [keeping] and [forgetting], it carries no pass this build cannot read: what such a pass names
         * cannot be read, so it could name the device key being erased, and it goes.
         */
        fun keptThrough(keep: Set<KeptPersona>, deviceKey: ErasedDeviceKey): Record = Record(grants.keptThrough(keep, deviceKey), emptyList())

        /** Whether the record holds no pass, readable or not: a store deletes it rather than write it. */
        val isEmpty: Boolean get() = grants.isEmpty() && unread.isEmpty()

        /** The record's bytes: the readable passes, then the unread ones, each framed as [encode] frames it. */
        fun encode(): ByteArray = frame(grants.map { it.wire } + unread)
    }

    /** A record holding nothing: what a store reads when it has no record, or one it cannot trust. */
    val EMPTY: Record = Record(emptyList(), emptyList())

    fun encode(grants: List<Grant>): ByteArray = frame(grants.map { it.wire })

    /** The passes in [record], or `null` when its frame is not one [encode] wrote. */
    fun decode(record: ByteArray): Record? {
        if (record.isEmpty() || record[0] != VERSION) return null
        val grants = mutableListOf<Grant>()
        val unread = mutableListOf<ByteArray>()
        var at = 1
        while (at < record.size) {
            if (record.size - at < LENGTH_BYTES) return null
            var length = 0L
            for (i in 0 until LENGTH_BYTES) length = (length shl 8) or (record[at + i].toLong() and 0xFF)
            at += LENGTH_BYTES
            if (length > record.size - at) return null
            val wire = record.copyOfRange(at, at + length.toInt())
            if (Layout.tagOrNull(wire) != GRANT_TAG) return null
            when (val grant = Grant.decode(wire)) {
                null -> unread += wire
                else -> grants += grant
            }
            at += length.toInt()
        }
        return Record(grants, unread)
    }

    private fun frame(wires: List<ByteArray>): ByteArray {
        val out = ByteArray(1 + wires.sumOf { LENGTH_BYTES + it.size })
        out[0] = VERSION
        var at = 1
        for (wire in wires) {
            for (i in 0 until LENGTH_BYTES) out[at + i] = (wire.size ushr (8 * (LENGTH_BYTES - 1 - i))).toByte()
            at += LENGTH_BYTES
            wire.copyInto(out, at)
            at += wire.size
        }
        return out
    }
}
