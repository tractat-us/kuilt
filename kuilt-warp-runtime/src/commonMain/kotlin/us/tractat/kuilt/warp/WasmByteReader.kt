package us.tractat.kuilt.warp

private const val WASM_HEADER_SIZE = 8
private const val LEB_PAYLOAD_MASK = 0x7F
private const val LEB_CONTINUATION_BIT = 0x80
private const val LEB_SHIFT = 7
private const val LEB_MAX_SHIFT = 56

/** The bit of a limits flags byte that says a max follows the min. */
internal const val LIMITS_HAS_MAX_FLAG: Int = 0x01

/**
 * A reader at the start of the first section with [sectionId], or null if the module has none.
 *
 * For the two engines that tell the host nothing about a module's declared limits: V8, and wasm3 for
 * tables. Call it only on bytes the engine has accepted. The walk ends on any bytes, but on others it
 * could read a section where the engine sees something else.
 */
internal fun wasmSection(bytes: ByteArray, sectionId: Int): WasmByteReader? {
    if (bytes.size < WASM_HEADER_SIZE) return null
    val reader = WasmByteReader(bytes, WASM_HEADER_SIZE)
    while (reader.hasMore()) {
        val id = reader.u8()
        val size = reader.leb()
        if (id == sectionId) return reader
        reader.skip(size)
    }
    return null
}

/**
 * Cursor over a WASM binary, with minimal unsigned-LEB128 and section helpers.
 *
 * Every read moves forwards or throws a [WasmLoadException], so no input makes a caller loop. V8 has
 * validated what is read here, but wasm3 skips the table section without looking inside it.
 */
internal class WasmByteReader(private val bytes: ByteArray, start: Int) {
    private var pos: Long = start.toLong()

    fun hasMore(): Boolean = pos < bytes.size

    fun u8(): Int {
        if (!hasMore()) throw WasmLoadException("malformed WASM module: ends in the middle of a section")
        return bytes[(pos++).toInt()].toInt() and 0xFF
    }

    fun skip(count: Long) {
        pos += count
    }

    /** Never negative: eight payload groups of seven bits, and more is refused. */
    fun leb(): Long {
        var result = 0L
        var shift = 0
        while (shift < LEB_MAX_SHIFT) {
            val byte = u8()
            result = result or ((byte and LEB_PAYLOAD_MASK).toLong() shl shift)
            if (byte and LEB_CONTINUATION_BIT == 0) return result
            shift += LEB_SHIFT
        }
        throw WasmLoadException("malformed WASM module: a number is too long")
    }
}
