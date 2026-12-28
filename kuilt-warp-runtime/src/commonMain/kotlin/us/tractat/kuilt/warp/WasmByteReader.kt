package us.tractat.kuilt.warp

private const val WASM_HEADER_SIZE = 8
private const val LEB_PAYLOAD_MASK = 0x7F
private const val LEB_CONTINUATION_BIT = 0x80
private const val LEB_SHIFT = 7
private const val LEB_MAX_SHIFT = 56

/** The bit of a limits flags byte that says a max follows the min. */
internal const val LIMITS_HAS_MAX_FLAG: Int = 0x01

/**
 * A reader over the first section with [sectionId] and nothing after it, or null if the module has none.
 *
 * For the two engines that leave out what the sandbox has to check: V8 for declared limits, and wasm3 for
 * tables, declared or imported. Call it only on bytes the engine has accepted. That is not enough on wasm3, which drops the
 * bits above 32 in a section's size: it can accept a module whose sizes read differently here. A size
 * with such a bit runs past the end of any module, so that is refused rather than read as "no section".
 */
internal fun wasmSection(bytes: ByteArray, sectionId: Int): WasmByteReader? {
    if (bytes.size < WASM_HEADER_SIZE) return null
    val reader = WasmByteReader(bytes, WASM_HEADER_SIZE)
    while (reader.hasMore()) {
        val id = reader.u8()
        val size = reader.leb()
        val section = reader.section(size)
        if (id == sectionId) return section
    }
    return null
}

/**
 * Cursor over a WASM binary, with minimal unsigned-LEB128 and section helpers.
 *
 * Every read moves forwards or throws a [WasmLoadException], so no input makes a caller loop. V8 has
 * validated what is read here, but wasm3 skips the table section without looking inside it.
 */
internal class WasmByteReader(private val bytes: ByteArray, start: Int, private val end: Int = bytes.size) {
    private var pos = start

    fun hasMore(): Boolean = pos < end

    fun u8(): Int {
        if (!hasMore()) throw WasmLoadException("malformed WASM module: ends in the middle of a section")
        return bytes[pos++].toInt() and 0xFF
    }

    /** A reader over the next [size] bytes, which this one moves past. */
    fun section(size: Long): WasmByteReader {
        if (size > end - pos) throw WasmLoadException("malformed WASM module: a section runs past the end")
        val start = pos
        pos += size.toInt()
        return WasmByteReader(bytes, start, pos)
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
