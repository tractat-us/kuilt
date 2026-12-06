package us.tractat.kuilt.identity

/**
 * The byte layout every signed statement is made of, and the only place those bytes are written or
 * read. A statement's wire form is its layout followed by a 64-byte signature over the layout, so
 * the bytes a signer signs and the bytes a verifier checks are the same bytes — nothing is
 * re-encoded between the two.
 *
 * ```
 * u16 tag length ‖ ASCII tag ‖ version byte ‖ (u16 field length ‖ field bytes) × fieldCount
 * ```
 *
 * Every `u16` is big-endian. The tag separates domains, so a signature made over one kind of
 * statement can never be presented as another. Every statement tag starts `kuilt/`, which [encode]
 * and [decode] enforce: an app signature ([signApp]) opens with this same header for an `app/` tag,
 * and is kept apart from every statement only by that third byte. The layout knows nothing about
 * what a field means: fixed widths, reserved-empty fields and scope tags are each statement type's
 * to enforce.
 *
 * [decode] is total and strict: it returns `null` for any byte string [encode] could not have
 * produced for this tag, version and field count — another tag or version, too few or too many
 * fields, a length prefix cut short or running past the end, a trailing byte. So one encoding maps
 * to one value and back, with no slack an attacker could vary while a signature stays valid.
 */
internal object Layout {
    /** An ECDSA P-256 signature in raw `r‖s` form. */
    const val SIGNATURE_SIZE: Int = 64

    /** The largest field, or tag, a `u16` length prefix can carry. */
    const val MAX_FIELD_SIZE: Int = 0xFFFF

    private const val MAX_VERSION: Int = 0xFF

    /**
     * The layout of [fields] under [tag] and [version].
     *
     * @throws IllegalArgumentException if [tag] does not start `kuilt/`, is not ASCII or is longer
     *   than [MAX_FIELD_SIZE] bytes, [version] is not a byte value, or any field is longer than
     *   [MAX_FIELD_SIZE] bytes. Each is a programming error, never a property of input from the wire.
     */
    fun encode(tag: String, version: Int, fields: List<ByteArray>): ByteArray {
        requireStatementTag(tag)
        val header = header(tag, version)
        fields.forEachIndexed { index, field -> requireFieldSize(field.size) { "field $index" } }
        val out = ByteArray(header.size + fields.sumOf { U16_SIZE + it.size })
        header.copyInto(out)
        var at = header.size
        for (field in fields) {
            writeU16(out, at, field.size)
            field.copyInto(out, at + U16_SIZE)
            at += U16_SIZE + field.size
        }
        return out
    }

    /**
     * Throws unless a field of [size] bytes fits one `u16` length prefix. [what] names the field in
     * the message.
     *
     * @throws IllegalArgumentException when [size] is more than [MAX_FIELD_SIZE].
     */
    inline fun requireFieldSize(size: Int, what: () -> String) {
        require(size <= MAX_FIELD_SIZE) {
            "${what()} is $size bytes; a u16 length prefix carries at most $MAX_FIELD_SIZE"
        }
    }

    /**
     * The [fieldCount] fields of [bytes], or `null` unless [bytes] is exactly a layout [encode]
     * would write for [tag] and [version] with that many fields. The fields are copies.
     *
     * @throws IllegalArgumentException if [tag] or [version] could not be encoded, or [fieldCount]
     *   is negative — the caller's mistake, not the input's.
     */
    fun decode(bytes: ByteArray, tag: String, version: Int, fieldCount: Int): List<ByteArray>? {
        require(fieldCount >= 0) { "fieldCount $fieldCount is negative" }
        requireStatementTag(tag)
        val header = header(tag, version)
        if (bytes.size < header.size) return null
        for (i in header.indices) if (bytes[i] != header[i]) return null
        var at = header.size
        val fields = ArrayList<ByteArray>(fieldCount)
        repeat(fieldCount) {
            if (bytes.size - at < U16_SIZE) return null
            val length = readU16(bytes, at)
            at += U16_SIZE
            if (bytes.size - at < length) return null
            fields += bytes.copyOfRange(at, at + length)
            at += length
        }
        return if (at == bytes.size) fields else null
    }

    /**
     * A statement's wire form split into its layout and its trailing [SIGNATURE_SIZE]-byte
     * signature, or `null` when [wire] is shorter than one signature. The layout half is not
     * checked here; [decode] does that.
     */
    fun split(wire: ByteArray): Pair<ByteArray, ByteArray>? {
        if (wire.size < SIGNATURE_SIZE) return null
        val cut = wire.size - SIGNATURE_SIZE
        return wire.copyOfRange(0, cut) to wire.copyOfRange(cut, wire.size)
    }

    /**
     * The tag [bytes] opens with, or `null` when they do not open with a whole header (`u16` tag
     * length, an ASCII tag, a version byte). Says nothing about the fields after it.
     */
    fun tagOrNull(bytes: ByteArray): String? {
        if (bytes.size < U16_SIZE) return null
        val length = readU16(bytes, 0)
        if (bytes.size < U16_SIZE + length + 1) return null
        val tag = CharArray(length)
        for (i in 0 until length) {
            val code = bytes[U16_SIZE + i].toInt() and 0xFF
            if (code >= 0x80) return null
            tag[i] = code.toChar()
        }
        return tag.concatToString()
    }

    /**
     * How many leading bytes of [bytes] are one layout with [fieldCount] fields — the header and
     * that many length-prefixed fields — or `null` when [bytes] ends before they do. What follows is
     * not read: a persona statement's signer list sits there. The tag, version and fields are not
     * checked here; [decode] does that.
     */
    fun prefixLength(bytes: ByteArray, fieldCount: Int): Int? {
        if (bytes.size < U16_SIZE) return null
        var at = U16_SIZE + readU16(bytes, 0) + 1
        repeat(fieldCount) {
            if (bytes.size - at < U16_SIZE) return null
            at += U16_SIZE + readU16(bytes, at)
        }
        return if (at <= bytes.size) at else null
    }

    /** A big-endian `u16` of [value], which must fit one. */
    fun u16(value: Int): ByteArray {
        requireFieldSize(value) { "a u16 value" }
        return ByteArray(U16_SIZE).also { writeU16(it, 0, value) }
    }

    /** The big-endian `u16` at [at] in [bytes], which must hold two bytes there. */
    fun u16At(bytes: ByteArray, at: Int): Int = readU16(bytes, at)

    const val U16_SIZE: Int = 2

    private const val STATEMENT_NAMESPACE = "kuilt/"

    /**
     * Refuses a statement tag outside `kuilt/`. Not in [header], which the `app/` path shares: this
     * is the rule that keeps a statement's header from ever being an app signature's (#3600).
     */
    private fun requireStatementTag(tag: String) {
        require(tag.startsWith(STATEMENT_NAMESPACE)) { "statement tag \"$tag\" does not start \"$STATEMENT_NAMESPACE\"" }
    }

    /**
     * The bytes every layout under [tag] and [version] opens with: `u16 tag length ‖ ASCII tag ‖
     * version byte`. An app signature ([signApp]) is this header for its `app/` tag, then the app's
     * message unframed.
     *
     * @throws IllegalArgumentException as [encode] does for [tag] and [version].
     */
    fun header(tag: String, version: Int): ByteArray {
        require(tag.all { it.code < 0x80 }) { "tag \"$tag\" is not ASCII" }
        require(tag.length <= MAX_FIELD_SIZE) { "tag is ${tag.length} bytes; at most $MAX_FIELD_SIZE" }
        require(version in 0..MAX_VERSION) { "version $version is not a byte value" }
        val out = ByteArray(U16_SIZE + tag.length + 1)
        writeU16(out, 0, tag.length)
        // ASCII, so one char is one byte and `encodeToByteArray` would give the same bytes.
        for (i in tag.indices) out[U16_SIZE + i] = tag[i].code.toByte()
        out[U16_SIZE + tag.length] = version.toByte()
        return out
    }

    private fun writeU16(out: ByteArray, at: Int, value: Int) {
        out[at] = (value ushr 8).toByte()
        out[at + 1] = value.toByte()
    }

    private fun readU16(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
}
