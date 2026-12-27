package us.tractat.kuilt.warp.test

/**
 * The shared malicious- and well-behaved-kernel vectors for [WasmRuntimeConformanceSuite].
 *
 * One canonical byte set for every target: Kotlin/Native and wasmJs have no classpath
 * resources, so the fixtures are embedded as byte literals and shared from `commonMain` —
 * every `WasmRuntime` implementation is verified against **identical bytes**. A vector's
 * `.wat` source lives in this module's `wat/` directory with a `wat2wasm` reproduction
 * command in its header. The `MEMORY64_*` and `TABLE_*` vectors are the exception: they splice a
 * section into another vector's bytes, and each KDoc gives the declaration as text.
 *
 * All loadable vectors declare linear memory with an explicit bounded max (the uniform
 * contract — see [us.tractat.kuilt.warp.WasmRuntime]); the deliberate exceptions are the
 * guard vectors themselves ([NO_MAX_MEMORY], [OVERSIZE_INITIAL_MEMORY], [MISSING_MEMORY],
 * [SECOND_MEMORY_NO_MAX]), plus [INITIAL_ABOVE_DECLARED_MAX], which declares a bounded max the WebAssembly spec would refuse
 * to validate against its own initial — see its KDoc for why that is the only way to reach the
 * guard it targets.
 *
 * The vectors that carry a **descriptor** rather than bare bytes — [OOB_IN_RANGE_RESULT],
 * [GROW_THEN_WRITE], [INITIAL_ABOVE_DECLARED_MAX] and [INITIAL_AT_CAP] — are `by lazy` rather
 * than eager, and that is a diagnostic decision, not a
 * performance one. Their descriptors validate themselves on construction, and an eager `val` runs
 * that validation in *this object's* initializer: measured, a fixture drifted back into the
 * high-bit region reddened 19 of 20 conformance tests as `ExceptionInInitializerError` /
 * `NoClassDefFoundError`, with the sentence naming the violated relation buried in exactly one of
 * them. Lazily, the same drift reds only the properties that use the vector, and reds them with
 * the message.
 */
public object WasmKernelFixtures {

    private fun wasm(vararg ints: Int): ByteArray = ByteArray(ints.size) { ints[it].toByte() }

    /**
     * `reverse.wat` (145 bytes) — the well-behaved kernel: exports the full warp ABI and
     * reverses its input bytes. Memory declared `1 16` (explicit max = the default sandbox
     * cap), so every load-time guard passes; the guards must not over-reject it.
     */
    public val REVERSE: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
        0x10, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
        0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
        0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x4a, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x43, 0x01, 0x02,
        0x7f, 0x41, 0x80, 0x20, 0x21, 0x03, 0x41, 0x00, 0x21, 0x02, 0x02, 0x40, 0x03, 0x40, 0x20, 0x02,
        0x20, 0x01, 0x4f, 0x0d, 0x01, 0x20, 0x03, 0x20, 0x02, 0x6a, 0x20, 0x00, 0x20, 0x01, 0x41, 0x01,
        0x6b, 0x20, 0x02, 0x6b, 0x6a, 0x2d, 0x00, 0x00, 0x3a, 0x00, 0x00, 0x20, 0x02, 0x41, 0x01, 0x6a,
        0x21, 0x02, 0x0c, 0x00, 0x0b, 0x0b, 0x42, 0x80, 0x20, 0x42, 0x20, 0x86, 0x20, 0x01, 0xad, 0x84,
        0x0b,
    )

    /**
     * The WebAssembly header, then a custom section (id 0) whose size is 2^31 (`80 80 80 80 08`)
     * with no bytes behind it. A parser that adds the size to its position as a signed `Int` gets
     * a negative position, and can fail with an error of the host language, not its own (#3035).
     */
    public val SECTION_SIZE_2_POW_31: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x00, 0x80, 0x80, 0x80, 0x80, 0x08,
    )

    /**
     * The WebAssembly header, then a custom section whose name claims to be 2^31 - 1 bytes long
     * (`ff ff ff ff 07`) with no bytes behind it. A parser that allocates the name before it checks
     * what is left runs out of memory on this 15-byte module (#4600).
     */
    public val NAME_LENGTH_2_POW_31_MINUS_1: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x00, 0x05, 0xff, 0xff, 0xff, 0xff, 0x07,
    )

    /**
     * `nomax.wat` (144 bytes) — the memory-bomb vector: the [REVERSE] kernel with memory
     * declared `1` (min 1 page, NO explicit max). A complete warp-ABI module, so the no-max
     * guard is the only thing that can reject it — disabling that guard on any target would
     * let it load and `memory.grow` unbounded (~4 GiB).
     */
    public val NO_MAX_MEMORY: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x03, 0x01, 0x00, 0x01,
        0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61, 0x72,
        0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f, 0x72,
        0x75, 0x6e, 0x00, 0x01, 0x0a, 0x4a, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x43, 0x01, 0x02, 0x7f,
        0x41, 0x80, 0x20, 0x21, 0x03, 0x41, 0x00, 0x21, 0x02, 0x02, 0x40, 0x03, 0x40, 0x20, 0x02, 0x20,
        0x01, 0x4f, 0x0d, 0x01, 0x20, 0x03, 0x20, 0x02, 0x6a, 0x20, 0x00, 0x20, 0x01, 0x41, 0x01, 0x6b,
        0x20, 0x02, 0x6b, 0x6a, 0x2d, 0x00, 0x00, 0x3a, 0x00, 0x00, 0x20, 0x02, 0x41, 0x01, 0x6a, 0x21,
        0x02, 0x0c, 0x00, 0x0b, 0x0b, 0x42, 0x80, 0x20, 0x42, 0x20, 0x86, 0x20, 0x01, 0xad, 0x84, 0x0b,
    )

    /**
     * `imports.wat` (100 bytes) — the capability-violation vector: declares one imported host
     * function (`env.host`). Memory is bounded (`1 1`) so the import is the ONLY violation and
     * the rejection message must name the capability violation.
     */
    public val IMPORTS: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x10, 0x03, 0x60, 0x01, 0x7f, 0x00, 0x60,
        0x01, 0x7f, 0x01, 0x7f, 0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x02, 0x0c, 0x01, 0x03, 0x65, 0x6e,
        0x76, 0x04, 0x68, 0x6f, 0x73, 0x74, 0x00, 0x00, 0x03, 0x03, 0x02, 0x01, 0x02, 0x05, 0x04, 0x01,
        0x01, 0x01, 0x01, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a,
        0x77, 0x61, 0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x01, 0x08, 0x77, 0x61, 0x72,
        0x70, 0x5f, 0x72, 0x75, 0x6e, 0x00, 0x02, 0x0a, 0x0b, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x04,
        0x00, 0x42, 0x00, 0x0b,
    )

    /**
     * `bigmem.wat` (82 bytes) — declares memory `1 64`: an explicit max of 64 pages, exceeding
     * the default 16-page sandbox cap ([us.tractat.kuilt.warp.WasmSandboxConfig.maxMemoryPages]).
     */
    public val OVERSIZE_MAX_MEMORY: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
        0x40, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
        0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
        0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x0b, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x04, 0x00, 0x42,
        0x00, 0x0b,
    )

    /**
     * The [OVERSIZE_MAX_MEMORY] kernel with its memory section's payload replaced, for limits
     * `wat2wasm` needs extra flags to emit. The two offsets bound that section: id `0x05` at 27,
     * through the max byte at 32.
     */
    private fun kernelWithMemoryPayload(vararg payload: Int): ByteArray =
        OVERSIZE_MAX_MEMORY.copyOfRange(0, 27) + wasm(0x05, payload.size, *payload) +
            OVERSIZE_MAX_MEMORY.copyOfRange(33, OVERSIZE_MAX_MEMORY.size)

    /**
     * `(memory i64 1 4294967296)`: a memory64 max of 2^32 pages (`80 80 80 80 10`). A parser that
     * decodes LEB128 into an `Int` overflows this to 0, which passes any `max > cap` check.
     */
    public val MEMORY64_MAX_2_POW_32: ByteArray =
        kernelWithMemoryPayload(0x01, 0x05, 0x01, 0x80, 0x80, 0x80, 0x80, 0x10)

    /**
     * `(memory i64 1 2147483648)`: a memory64 max of 2^31 pages (`80 80 80 80 08`). The same `Int`
     * decode makes this negative, which also passes a `max > cap` check.
     */
    public val MEMORY64_MAX_2_POW_31: ByteArray =
        kernelWithMemoryPayload(0x01, 0x05, 0x01, 0x80, 0x80, 0x80, 0x80, 0x08)

    /** `(memory i64 1 16)`: memory64 with limits inside the cap, so its flag is the only thing wrong. */
    public val MEMORY64_WITHIN_CAP: ByteArray = kernelWithMemoryPayload(0x01, 0x05, 0x01, 0x10)

    /**
     * `secondmem.wat` (88 bytes) — the multi-memory feature: the first memory is an exemplary `1 16`
     * and the second has no max, so a guard reading only the first entry never sees the unbounded
     * one. `warp_run` grows that second memory by 100 pages and returns the old size as the result
     * length, so a run that returns one byte means the grow succeeded past the cap.
     */
    public val SECOND_MEMORY_NO_MAX: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x06, 0x02, 0x01, 0x01,
        0x10, 0x00, 0x01, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a,
        0x77, 0x61, 0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72,
        0x70, 0x5f, 0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x0f, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x08,
        0x00, 0x41, 0xe4, 0x00, 0x40, 0x01, 0xad, 0x0b,
    )

    /**
     * `(import "a" "b" (table 1 funcref))`: an import that is neither a function, a global nor a memory,
     * so an engine that counts only those three lets it through (#4663). The import section (id `0x02`)
     * sits after the types. The rest is [REVERSE], so the import is the only thing wrong.
     */
    public val TABLE_IMPORT: ByteArray = REVERSE.copyOfRange(0, 22) +
        wasm(0x02, 0x09, 0x01, 0x01, 0x61, 0x01, 0x62, 0x01, 0x70, 0x00, 0x01) +
        REVERSE.copyOfRange(22, REVERSE.size)

    /** [REVERSE] with a table section (id `0x04`) holding [payload], put where the format wants it: before memory. */
    private fun kernelWithTablePayload(vararg payload: Int): ByteArray =
        REVERSE.copyOfRange(0, 27) + wasm(0x04, payload.size, *payload) + REVERSE.copyOfRange(27, REVERSE.size)

    /**
     * `(table 1 funcref)`: a table with no max, which a guest can grow outside the memory cap (#3036).
     * The rest is [REVERSE], so the table is the only thing wrong.
     */
    public val TABLE_NO_MAX: ByteArray = kernelWithTablePayload(0x01, 0x70, 0x00, 0x01)

    /** `(table 1 65537 funcref)`: a declared max one entry over the limit. */
    public val TABLE_MAX_OVER_LIMIT: ByteArray = kernelWithTablePayload(0x01, 0x70, 0x01, 0x01, 0x81, 0x80, 0x04)

    /**
     * `(table 1 32769 funcref) (table 1 32769 funcref)`: each is inside the limit and the two together
     * are over it, so a check that looks at one table at a time lets this through.
     */
    public val TABLES_OVER_LIMIT_TOGETHER: ByteArray =
        kernelWithTablePayload(0x02, 0x70, 0x01, 0x01, 0x81, 0x80, 0x02, 0x70, 0x01, 0x01, 0x81, 0x80, 0x02)

    /** `(table 1 65536 funcref)`: a declared max exactly at the limit. Must load and reverse its input. */
    public val TABLE_MAX_AT_LIMIT: ByteArray = kernelWithTablePayload(0x01, 0x70, 0x01, 0x01, 0x80, 0x80, 0x04)

    /**
     * `(table 1 65536 funcref)` whose `warp_run` grows the table by 65,536 entries, one past its max:
     * `ref.null func, i32.const 65536, table.grow 0, i32.const -1, i32.ne, i64.extend_i32_u`. The result
     * is empty if the engine denied the grow and one byte long if it granted it.
     */
    public val TABLE_GROWS_PAST_MAX: ByteArray =
        TABLE_MAX_AT_LIMIT.copyOfRange(0, 78) + wasm(
            0x0a, 0x16, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x0f, 0x00, 0xd0, 0x70, 0x41, 0x80, 0x80, 0x04,
            0xfc, 0x0f, 0x00, 0x41, 0x7f, 0x47, 0xad, 0x0b,
        )

    /**
     * `largeinit.wat` (81 bytes) — declares memory `32`: an INITIAL size of 32 pages exceeding the
     * default 16-page sandbox cap, and **no explicit max**.
     *
     * It therefore breaks two rules at once, and a rejection cannot be attributed to either: the
     * no-max guard rejects it just as readily, so an impl that never checks the initial size keeps
     * every test using this vector green. That is not a fixture written carelessly — WebAssembly
     * validates limits with `min <= max`, so no *spec-valid* module can carry an over-cap initial
     * without also carrying an over-cap max or no max at all. See
     * [INITIAL_ABOVE_DECLARED_MAX] for the vector that can reach the initial guard, and
     * [WasmRuntimeConformanceSuite.loadRejectsModuleWithNoMaxAndOversizeInitialMemory] for what
     * this one does and does not hold (#2315).
     */
    public val OVERSIZE_INITIAL_MEMORY: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x03, 0x01, 0x00, 0x20,
        0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61, 0x72,
        0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f, 0x72,
        0x75, 0x6e, 0x00, 0x01, 0x0a, 0x0b, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x04, 0x00, 0x42, 0x00,
        0x0b,
    )

    /**
     * `initovermax.wat` (82 bytes) — declares memory `32 16`: an initial of 32 pages above the
     * default 16-page cap, with an explicit max sitting exactly **at** the cap.
     *
     * It is the only shape in which the oversize-initial guard could be the sole *sandbox* rule a
     * module breaks: the max is present (so the no-max rule is satisfied) and within the cap (so
     * the oversize-max rule is satisfied). Reaching it costs spec validity — `min <= max` is a
     * WebAssembly validity condition, and `wat2wasm` needs `--no-check` to emit this — which is
     * exactly the case the guard is for: an engine that does not check limits itself.
     *
     * Measured, all three shipped engines do check, by three different mechanisms, so the guard is
     * unreachable-as-sole-cause everywhere today. That is worth an executable record rather than a
     * comment, and this vector is it. See
     * [WasmRuntimeConformanceSuite.loadRejectsOversizeInitialWhoseDeclaredMaxIsWithinTheCap] for the
     * per-engine measurements and what the property therefore does and does not pin.
     */
    public val INITIAL_ABOVE_DECLARED_MAX: DeclaredLimitsVector by lazy {
        DeclaredLimitsVector(
            bytes = wasm(
                0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
                0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x20,
                0x10, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
                0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
                0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x0b, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x04, 0x00, 0x42,
                0x00, 0x0b,
            ),
            initialPages = 32,
            maxPages = 16,
        )
    }

    /**
     * `capinit.wat` (82 bytes) — declares memory `16 16`: an initial *and* a max sitting exactly on
     * the default 16-page cap. Wholly legal, so it must load and run.
     *
     * It is the only vector whose **initial** touches the boundary, and so the only one that can
     * tell `initial > cap` from `initial >= cap`. [REVERSE] declares `1 16`, which pins the *max*
     * boundary (an impl rejecting `max >= cap` reds every happy-path property) and pins nothing
     * about the initial one — its initial is 1, sixteen pages clear of the edge. See
     * [WasmRuntimeConformanceSuite.loadAcceptsInitialMemoryExactlyAtTheCap].
     */
    public val INITIAL_AT_CAP: DeclaredLimitsVector by lazy {
        DeclaredLimitsVector(
            bytes = wasm(
                0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
                0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x10,
                0x10, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
                0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
                0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x0b, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x04, 0x00, 0x42,
                0x00, 0x0b,
            ),
            initialPages = 16,
            maxPages = 16,
        )
    }

    /**
     * `noabi.wat` (26 bytes) — well-formed (no imports, bounded memory `1 1`) but omits the
     * `warp_alloc`/`warp_run` ABI exports. Must be a TERMINAL load rejection, never a raw
     * engine error that escapes the sealed exception hierarchy.
     */
    public val MISSING_ABI_EXPORTS: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x05, 0x04, 0x01, 0x01, 0x01, 0x01, 0x07, 0x0a,
        0x01, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00,
    )

    /**
     * `nomemory.wat` (67 bytes) — exports the ABI functions but declares no linear memory;
     * the warp ABI needs memory to marshal args/results, so load must reject it.
     */
    public val MISSING_MEMORY: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x07, 0x19, 0x02, 0x0a, 0x77,
        0x61, 0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70,
        0x5f, 0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x0b, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x04, 0x00,
        0x42, 0x00, 0x0b,
    )

    /**
     * `loop.wat` (87 bytes) — the CPU bomb: `warp_run` spins forever on a backward branch
     * (`loop`/`br`) with NO function call in the loop body, so only the execution-time bound
     * can stop it. Memory declared `1 16` so every load-time guard passes.
     */
    public val CPU_BOMB: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
        0x10, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
        0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
        0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x10, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x09, 0x00, 0x03,
        0x40, 0x0c, 0x00, 0x0b, 0x42, 0x00, 0x0b,
    )

    /**
     * `startbomb.wat` (97 bytes) — the load-phase CPU bomb: a `(start)` function spinning
     * forever on a backward branch (`loop`/`br`), run at *instantiation* — before any ABI
     * call — so only a load-phase execution bound can stop it. Otherwise a complete
     * well-behaved warp kernel (memory `1 16`, both ABI exports), so every load-time guard
     * passes.
     */
    public val START_CPU_BOMB: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0f, 0x03, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x60, 0x00, 0x00, 0x03, 0x04, 0x03, 0x00, 0x01, 0x02, 0x05,
        0x04, 0x01, 0x01, 0x01, 0x10, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02,
        0x00, 0x0a, 0x77, 0x61, 0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77,
        0x61, 0x72, 0x70, 0x5f, 0x72, 0x75, 0x6e, 0x00, 0x01, 0x08, 0x01, 0x02, 0x0a, 0x13, 0x03, 0x04,
        0x00, 0x41, 0x00, 0x0b, 0x04, 0x00, 0x42, 0x00, 0x0b, 0x07, 0x00, 0x03, 0x40, 0x0c, 0x00, 0x0b,
        0x0b,
    )

    /**
     * `startfill.wat` (105 bytes) — the [START_CPU_BOMB] kernel whose `(start)` function runs
     * `memory.fill` over 2^31 - 1 bytes of a one-page memory. The spec makes that a trap. An engine
     * that finds out by failing inside its own code can throw an error of the host language instead,
     * where a plain `unreachable` gives its ordinary trap (#4600).
     */
    public val START_FILL_PAST_MEMORY: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0f, 0x03, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x60, 0x00, 0x00, 0x03, 0x04, 0x03, 0x00, 0x01, 0x02, 0x05,
        0x04, 0x01, 0x01, 0x01, 0x10, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02,
        0x00, 0x0a, 0x77, 0x61, 0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77,
        0x61, 0x72, 0x70, 0x5f, 0x72, 0x75, 0x6e, 0x00, 0x01, 0x08, 0x01, 0x02, 0x0a, 0x1b, 0x03, 0x04,
        0x00, 0x41, 0x00, 0x0b, 0x04, 0x00, 0x42, 0x00, 0x0b, 0x0f, 0x00, 0x41, 0x01, 0x41, 0x00, 0x41,
        0xff, 0xff, 0xff, 0xff, 0x07, 0xfc, 0x0b, 0x00, 0x0b,
    )

    /**
     * `trap.wat` (81 bytes) — `warp_run` immediately executes `unreachable`, trapping at
     * runtime. Memory declared `1 1` so it loads past every guard.
     */
    public val TRAP: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
        0x01, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
        0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
        0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x0a, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x03, 0x00, 0x00,
        0x0b,
    )

    /**
     * `growmax.wat` (93 bytes) — memory declared `1 1`; `warp_run` executes `memory.grow(1)`
     * (which would need 2 pages) and converts the engine's grow denial (`-1`) into
     * `unreachable`. Proves the engine enforces a module's DECLARED max at grow time — the
     * evidence that reject-no-max is a sufficient memory ceiling.
     */
    public val GROW_PAST_DECLARED_MAX: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
        0x01, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
        0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
        0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x16, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x0f, 0x00, 0x41,
        0x01, 0x40, 0x00, 0x41, 0x7f, 0x46, 0x04, 0x40, 0x00, 0x0b, 0x42, 0x00, 0x0b,
    )

    /**
     * `oobresptr.wat` (91 bytes) — `warp_run` returns packed `(resPtr = 0x8000_0000, resLen = 4)`:
     * a result pointer with bit 31 set. Signed-int narrowing would wrap it negative and read
     * host memory below the linear-memory base — a sandbox-escape OOB read.
     */
    public val HIGH_BIT_RESULT_POINTER: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
        0x01, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
        0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
        0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x14, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x0d, 0x00, 0x42,
        0x84, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x7f, 0x0b,
    )

    /**
     * `badreslen.wat` (86 bytes) — `warp_run` returns packed `(resPtr = 0, resLen = 0x8000_0000)`:
     * a result length with bit 31 set. Signed-int narrowing would wrap it negative and hit a raw
     * negative-size allocation escaping the sealed exception hierarchy.
     */
    public val HIGH_BIT_RESULT_LENGTH: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
        0x01, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
        0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
        0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x0f, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x08, 0x00, 0x42,
        0x80, 0x80, 0x80, 0x80, 0x08, 0x0b,
    )

    /**
     * `ooballoc.wat` (86 bytes) — `warp_alloc` returns `0x8000_0000`: an alloc pointer with
     * bit 31 set. Signed-int narrowing would wrap it negative and WRITE the marshalled args
     * below the linear-memory base — a sandbox-escape OOB host-memory write.
     */
    public val HIGH_BIT_ALLOC_POINTER: ByteArray = wasm(
        0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
        0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
        0x01, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
        0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
        0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x0f, 0x02, 0x08, 0x00, 0x41, 0x80, 0x80, 0x80, 0x80, 0x78,
        0x0b, 0x04, 0x00, 0x42, 0x00, 0x0b,
    )

    /**
     * `oobinrange.wat` (88 bytes) — the vector the three high-bit siblings above cannot express:
     * `warp_run` returns `(resPtr = 65530, resLen = 100)` on a one-page memory. **Neither word
     * has bit 31 set**, the pointer is an ordinary offset *inside* linear memory, and the window
     * `[65530, 65630)` runs 94 bytes past the end of it.
     *
     * [HIGH_BIT_RESULT_POINTER], [HIGH_BIT_RESULT_LENGTH] and [HIGH_BIT_ALLOC_POINTER] all fail
     * the same way — bit 31 set — so a host whose only guard is `if (word < 0) reject` passes
     * every one of them and still reads past the end of linear memory here. That is the whole
     * reason this vector exists; see
     * [WasmRuntimeConformanceSuite.resultWindowPastMemoryEndIsBounded].
     */
    public val OOB_IN_RANGE_RESULT: InRangePastEndVector by lazy {
        InRangePastEndVector(
            bytes = wasm(
                0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
                0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
                0x01, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
                0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
                0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x11, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x0a, 0x00, 0x42,
                0xe4, 0x80, 0x80, 0x80, 0xa0, 0xff, 0x3f, 0x0b,
            ),
            declaredPages = 1,
            resultPointer = 65530L,
            resultLength = 100L,
        )
    }

    /**
     * `growwrite.wat` (136 bytes) — memory declared `1 2`; `warp_run` grows it by one page
     * mid-call, writes its result entirely inside the page that did not exist a moment ago, and
     * returns a pointer into it.
     *
     * Every other loadable vector here either never grows or grows past its declared max and traps
     * ([GROW_PAST_DECLARED_MAX]), so a **successful** grow was unreachable — and the failure it
     * provokes is silent corruption rather than an exception (a stale `ByteBuffer` on the JVM, a
     * detached `ArrayBuffer` in the browser, a stale base pointer from `m3_GetMemory` on wasm3).
     * A suite that only ever drives refusals is also satisfied by a host that refuses everything;
     * this is the one vector that proves the bound *moves*. See
     * [WasmRuntimeConformanceSuite.resultWrittenIntoNewlyGrownMemoryIsReadBack].
     */
    public val GROW_THEN_WRITE: GrowThenWriteVector by lazy {
        GrowThenWriteVector(
            bytes = wasm(
                0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00, 0x01, 0x0c, 0x02, 0x60, 0x01, 0x7f, 0x01, 0x7f,
                0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7e, 0x03, 0x03, 0x02, 0x00, 0x01, 0x05, 0x04, 0x01, 0x01, 0x01,
                0x02, 0x07, 0x22, 0x03, 0x06, 0x6d, 0x65, 0x6d, 0x6f, 0x72, 0x79, 0x02, 0x00, 0x0a, 0x77, 0x61,
                0x72, 0x70, 0x5f, 0x61, 0x6c, 0x6c, 0x6f, 0x63, 0x00, 0x00, 0x08, 0x77, 0x61, 0x72, 0x70, 0x5f,
                0x72, 0x75, 0x6e, 0x00, 0x01, 0x0a, 0x41, 0x02, 0x04, 0x00, 0x41, 0x00, 0x0b, 0x3a, 0x01, 0x02,
                0x7f, 0x41, 0x01, 0x40, 0x00, 0x21, 0x02, 0x20, 0x02, 0x41, 0x7f, 0x46, 0x04, 0x40, 0x00, 0x0b,
                0x20, 0x02, 0x41, 0x80, 0x80, 0x04, 0x6c, 0x21, 0x03, 0x20, 0x03, 0x20, 0x03, 0x36, 0x02, 0x00,
                0x20, 0x03, 0x41, 0x04, 0x6a, 0x41, 0xd7, 0x82, 0xc9, 0x82, 0x05, 0x36, 0x02, 0x00, 0x20, 0x03,
                0xad, 0x42, 0x20, 0x86, 0x42, 0x08, 0x84, 0x0b,
            ),
            initialPages = 1,
            maxPages = 2,
            markerWord = 0x5052_4157,
        )
    }

}

/** Bytes per WASM linear-memory page. Fixed by the WebAssembly spec at 64 KiB. */
public const val WASM_PAGE_BYTES: Long = 65_536L

/**
 * The lowest value with bit 31 set. A guest-controlled ABI word at or above this is what the
 * three high-bit vectors carry, and what a sign-only guard already rejects — so an
 * [InRangePastEndVector] must stay strictly below it or it proves nothing the siblings do not.
 *
 * Public so [WasmRuntimeConformanceSuite] states the same threshold rather than a second copy of
 * the number: a suite-local constant and a fixture-local one are exactly the pair that drifts.
 */
public const val ABI_WORD_SIGN_BIT: Long = 0x8000_0000L

/**
 * A complete, well-behaved warp kernel whose **declared linear-memory limits** are the whole point
 * of the vector: nothing else about it can trip a load guard, so a property over it is reasoning
 * about [initialPages] and [maxPages] alone.
 *
 * ### What is checked here, and what is deliberately left to the property
 *
 * The two page counts are *claims about a byte literal*, and a regenerated literal with a stale
 * descriptor beside it is the defect one level up — so [init] reads the module's memory section and
 * requires it to declare exactly these limits, **with an explicit max** (the encoder emits the
 * limits flag `0x01`, so a fixture that quietly lost its max is not a value this constructor can be
 * handed, and the no-max rule is ruled out structurally rather than by assertion).
 *
 * What is *not* checked here is every relation involving the sandbox cap — whether the initial is
 * over it, whether the max is under it, whether either sits exactly on it. The cap is a
 * [us.tractat.kuilt.warp.WasmSandboxConfig] value, not a property of the module, and a descriptor
 * that hardcoded one would answer a question the property is supposed to ask of the config it
 * actually runs under. Each property therefore asserts its own cap relations against the config it
 * hands [WasmRuntimeConformanceSuite.newRuntime], which is also what makes a change to the default
 * cap red the affected properties instead of silently retargeting them.
 *
 * @property initialPages the module's declared initial linear memory, in pages.
 * @property maxPages the module's declared max, in pages — always explicit.
 */
public class DeclaredLimitsVector internal constructor(
    public val bytes: ByteArray,
    public val initialPages: Int,
    public val maxPages: Int,
) {
    init {
        check(bytes.containsSequence(memorySection(initialPages, maxPages))) {
            "the module must declare memory `$initialPages $maxPages` with an explicit max, or " +
                "both page counts this fixture reports are claims about a different module"
        }
    }
}

/**
 * A kernel whose `warp_run` returns a result window that is **in range and past the end**: both
 * ABI words are ordinary small positive numbers, the pointer addresses real linear memory, and
 * only `ptr + len` crosses the memory end.
 *
 * ### Why this takes the geometry rather than a boolean
 *
 * The claim "this window is past the end" is a *relation* between three numbers — the pointer,
 * the length and the live memory size — and a fixture carrying it as an answer can be handed the
 * wrong one. So the descriptor takes the **inputs** ([declaredPages], [resultPointer],
 * [resultLength]) and derives the relation in [init]; a vector that has drifted into the siblings'
 * high-bit region, or whose window no longer leaves memory, is not a value this constructor can be
 * handed.
 *
 * ### What is checked against the artefact, and what is not
 *
 * The three numbers are *claims about a byte literal*, and a regenerated literal with a stale
 * descriptor beside it is the same defect one level up. [init] therefore also reads the module:
 * it requires the memory section to declare exactly [declaredPages] as both min and max, and the
 * `i64.const` the kernel returns to be exactly `(resultPointer shl 32) or resultLength`.
 *
 * What that still cannot see is whether `warp_run` *returns* that constant rather than merely
 * containing it — a kernel could push it and drop it. Nothing short of executing the module
 * settles that, and executing it is what the property does: an impl that rejects the window
 * proves the constant reached the host decoder.
 *
 * @param declaredPages the module's declared linear-memory size, in pages — min and max alike.
 * @property resultPointer the `resPtr` word `warp_run` returns.
 * @property resultLength the `resLen` word `warp_run` returns.
 */
public class InRangePastEndVector internal constructor(
    public val bytes: ByteArray,
    declaredPages: Int,
    public val resultPointer: Long,
    public val resultLength: Long,
) {
    /** The live linear-memory size this window is measured against — the module never grows. */
    public val memoryBytes: Long = declaredPages * WASM_PAGE_BYTES

    init {
        check(resultPointer > 0L && resultLength > 0L) {
            "both ABI words must be ordinary positive numbers — $resultPointer / $resultLength"
        }
        check(resultPointer < ABI_WORD_SIGN_BIT && resultLength < ABI_WORD_SIGN_BIT) {
            "neither word may have bit 31 set, or this vector is the high-bit siblings restated " +
                "and a sign-only guard rejects it for the wrong reason — $resultPointer / $resultLength"
        }
        check(resultPointer < memoryBytes) {
            "the POINTER must address real linear memory — a pointer already past the end is also " +
                "caught by a guard that only clamps the pointer — $resultPointer against $memoryBytes"
        }
        check(resultPointer + resultLength > memoryBytes) {
            "and the WINDOW must leave it, or there is nothing out of bounds here — " +
                "${resultPointer + resultLength} against $memoryBytes"
        }
        check(bytes.containsSequence(memorySection(declaredPages, declaredPages))) {
            "the module must declare memory `$declaredPages $declaredPages`, or memoryBytes is a " +
                "claim about a different module than the one this fixture hands out"
        }
        check(bytes.containsSequence(i64Const((resultPointer shl 32) or resultLength))) {
            "the module must return the packed word this descriptor names, or the property's " +
                "preconditions describe a vector nobody is running"
        }
    }
}

/**
 * A kernel that **successfully** grows linear memory mid-call and writes its result into the page
 * that did not exist before the grow.
 *
 * ### The payload is self-reporting, so the property can prove its own rig fired
 *
 * "A grow happened" is not observable through [us.tractat.kuilt.warp.Op] — the result is bytes.
 * So the kernel writes the result pointer *into* the result: the first four bytes are that pointer
 * as a little-endian `i32` ([reportedPointer]), followed by [marker]. The property asserts the
 * reported pointer sits at or above [memoryEndBeforeGrow], which is the difference between "this
 * read came from newly-grown memory" and "this read happened to succeed" — and it is an honest
 * self-report rather than a claim, because the host read those very bytes *from that address*.
 *
 * The kernel also traps on a denied grow rather than falling through, so an engine that refuses
 * the grow reds loudly instead of quietly reverting the vector to a plain in-bounds read.
 *
 * ### What it cannot detect
 *
 * It cannot distinguish an impl that re-fetches its memory handle from one that never cached a
 * stale handle to begin with — both simply pass. This is a property about the *observable*
 * contract, and "you must re-fetch" is an implementation strategy, not a contract term.
 *
 * Nor can it tell whether a host re-read a *correct* size but a stale **base** that happened to
 * still be valid, and that is measured rather than supposed: caching `Wasm3WasmRuntime`'s base
 * pointer across the grow leaves this property green, because m3 grew a 64 KiB arena to 128 KiB in
 * place. A base that is still correct is indistinguishable from one that was re-fetched, so no
 * property over [us.tractat.kuilt.warp.Op] closes it. What the vector *does* reach is every impl
 * where the handle really is invalidated — a stale memory **size** on any of the three, and a
 * detached `ArrayBuffer` in the browser — and each of those is a measured red.
 *
 * @param initialPages the module's declared initial linear memory, in pages.
 * @param maxPages the module's declared max, in pages — exactly one page of headroom, so the
 *   single grow the kernel performs is the last one the engine can allow.
 * @param markerWord the `i32` the kernel stores after the pointer; [marker] is its little-endian
 *   bytes, derived here rather than restated, so the two cannot disagree.
 */
public class GrowThenWriteVector internal constructor(
    public val bytes: ByteArray,
    initialPages: Int,
    maxPages: Int,
    markerWord: Int,
) {
    /** The linear-memory end **before** the grow — the boundary the result must sit above. */
    public val memoryEndBeforeGrow: Long = initialPages * WASM_PAGE_BYTES

    /** The linear-memory end **after** the grow, and the module's declared ceiling. */
    public val memoryEndAfterGrow: Long = maxPages * WASM_PAGE_BYTES

    /** The bytes the kernel stores after the self-reported pointer. */
    public val marker: ByteArray = ByteArray(I32_BYTES) { (markerWord ushr (8 * it)).toByte() }

    /** How many bytes `warp_run` claims to return: the self-reported pointer plus [marker]. */
    public val resultSize: Int = I32_BYTES + marker.size

    init {
        check(maxPages == initialPages + 1) {
            "the module must declare exactly one page of headroom, so the kernel's single grow is " +
                "the last one the engine can allow — $initialPages then $maxPages"
        }
        check(bytes.containsSequence(memorySection(initialPages, maxPages))) {
            "the module must declare memory `$initialPages $maxPages`, or both boundaries this " +
                "fixture reports are claims about a different module"
        }
        check(bytes.containsSequence(i32Const(markerWord))) {
            "the module must store the marker this descriptor names, or the content assertion is " +
                "comparing the result against bytes nothing ever wrote"
        }
    }

    /**
     * The result pointer the kernel wrote into the first four bytes of [result], little-endian.
     *
     * @throws IllegalStateException if [result] is not [resultSize] bytes — a short result means
     *   the kernel did not run to completion, and reading a pointer out of it would report a
     *   number rather than the failure.
     */
    public fun reportedPointer(result: ByteArray): Long {
        check(result.size == resultSize) {
            "the kernel returns $resultSize bytes; got ${result.size}, so there is no pointer to read"
        }
        return (0 until I32_BYTES).fold(0L) { acc, i -> acc or ((result[i].toLong() and 0xFF) shl (8 * i)) }
    }

    /**
     * The marker bytes carried by [result], for comparison against [marker].
     *
     * @throws IllegalStateException if [result] is not [resultSize] bytes (see [reportedPointer]).
     */
    public fun markerOf(result: ByteArray): ByteArray {
        check(result.size == resultSize) {
            "the kernel returns $resultSize bytes; got ${result.size}, so there is no marker to read"
        }
        return result.copyOfRange(I32_BYTES, resultSize)
    }

    private companion object {
        /** Width of the self-reported pointer, and of the marker: one WASM `i32`. */
        const val I32_BYTES: Int = 4
    }
}

/**
 * The WASM memory section declaring one memory with an explicit max: section id `0x05`, four
 * payload bytes, one memory, limits flag `0x01` (max present), then min and max as LEB128.
 *
 * Both page counts are below 128, so each LEB128 is a single byte and the section is one exact
 * subsequence to look for. A page count that outgrows a byte would silently stop matching, which
 * is why [InRangePastEndVector] and [GrowThenWriteVector] `check` the result rather than assuming.
 */
private fun memorySection(minPages: Int, maxPages: Int): ByteArray {
    check(minPages in 0..0x7F && maxPages in 0..0x7F) {
        "this encoder is single-byte-LEB128 only — $minPages / $maxPages"
    }
    return byteArrayOf(0x05, 0x04, 0x01, 0x01, minPages.toByte(), maxPages.toByte())
}

/** The `i64.const` opcode followed by [value] as signed LEB128 — what `wat2wasm` emits. */
private fun i64Const(value: Long): ByteArray = byteArrayOf(0x42) + sleb128(value)

/** The `i32.const` opcode followed by [value] as signed LEB128 — what `wat2wasm` emits. */
private fun i32Const(value: Int): ByteArray = byteArrayOf(0x41) + sleb128(value.toLong())

/** Signed LEB128, the encoding every WASM `*.const` immediate uses. */
private fun sleb128(value: Long): ByteArray {
    val out = mutableListOf<Byte>()
    var remaining = value
    while (true) {
        val septet = (remaining and 0x7FL).toInt()
        remaining = remaining shr 7
        val signBitSet = septet and 0x40 != 0
        val done = (remaining == 0L && !signBitSet) || (remaining == -1L && signBitSet)
        out += (if (done) septet else septet or 0x80).toByte()
        if (done) return out.toByteArray()
    }
}

/** Whether [needle] appears in this array as a contiguous run. */
private fun ByteArray.containsSequence(needle: ByteArray): Boolean =
    (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }
