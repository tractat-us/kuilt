package us.tractat.kuilt.warp

/**
 * The most entries a module's tables may declare between them, by their maxima. A table is host memory
 * that [WasmSandboxConfig.maxMemoryPages] does not see, and a guest can grow one (#3036).
 *
 * On Chicory an entry is an `Int` and a reference, so all of them come to 512 KiB with compressed
 * references, half the default memory cap. A compiler puts one entry in a table for each function
 * called through a pointer, so a kernel of ordinary size stays far below this.
 */
internal const val MAX_TABLE_ENTRIES: Int = 65_536

private const val WASM_TABLE_SECTION_ID = 4
private const val TABLE_WITH_INITIALIZER = 0x40

/** The two reference types that are followed by a heap type, `ref null ht` and `ref ht`. */
private val TYPED_REFERENCES = 0x63..0x64

/** One table's declared size. [max] is null if it declares none. */
internal class DeclaredTableLimits(val min: Long, val max: Long?)

/**
 * Refuses a module whose tables could outgrow [MAX_TABLE_ENTRIES]. A table with no max is refused
 * whatever its size, as a memory with no max is. The engine holds the guest to a declared max.
 */
internal fun rejectTablesPastTheEntryLimit(tables: List<DeclaredTableLimits>) {
    var entries = 0L
    tables.forEach { table ->
        val max = table.max ?: throw WasmLoadException(
            "module declares a table with no explicit max (unbounded growth not allowed); " +
                "declare a max <= $MAX_TABLE_ENTRIES entries",
        )
        // Checked at each step, so the sum cannot overflow.
        entries += maxOf(table.min, max).coerceAtMost(MAX_TABLE_ENTRIES + 1L)
        if (entries > MAX_TABLE_ENTRIES) {
            throw WasmLoadException("module tables exceed the sandbox limit of $MAX_TABLE_ENTRIES entries in total")
        }
    }
}

/**
 * The declared limits of every table in [bytes], which an engine must have accepted already. Refuses an
 * entry it cannot read to the end, because the limits of any table after it would go unseen.
 */
internal fun declaredTableLimits(bytes: ByteArray): List<DeclaredTableLimits> {
    val reader = wasmSection(bytes, WASM_TABLE_SECTION_ID) ?: return emptyList()
    val tables = mutableListOf<DeclaredTableLimits>()
    var remaining = reader.leb()
    while (remaining-- > 0) tables += reader.tableLimits()
    return tables
}

private fun WasmByteReader.tableLimits(): DeclaredTableLimits {
    val type = u8()
    if (type == TABLE_WITH_INITIALIZER) {
        throw WasmLoadException("module declares a table with its own initializer, which the sandbox does not support")
    }
    if (type in TYPED_REFERENCES) leb()
    val flags = u8()
    if (flags and LIMITS_HAS_MAX_FLAG.inv() != 0) {
        throw WasmLoadException("module table limits flags $flags not supported (a shared or 64-bit table)")
    }
    val min = leb()
    return DeclaredTableLimits(min, max = if (flags == LIMITS_HAS_MAX_FLAG) leb() else null)
}
