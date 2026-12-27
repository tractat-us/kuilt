package us.tractat.kuilt.warp.test

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.warp.WasmException
import us.tractat.kuilt.warp.WasmExecutionException
import us.tractat.kuilt.warp.WasmLoadException
import us.tractat.kuilt.warp.WasmRuntime
import us.tractat.kuilt.warp.WasmSandboxConfig
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Conformance TCK for [WasmRuntime] — the uniform safety contract every implementation
 * (JVM Chicory, native wasm3, browser WebAssembly API, and any future impl) must enforce
 * against untrusted kernels. Validate an implementation by subclassing this suite and
 * overriding [newRuntime]:
 *
 * ```kotlin
 * class MyWasmRuntimeConformanceTest : WasmRuntimeConformanceSuite() {
 *     override fun newRuntime(config: WasmSandboxConfig) = MyWasmRuntime(config)
 * }
 * ```
 *
 * Every vector in [WasmKernelFixtures] is byte-identical on every target, so all
 * implementations are held to exactly the same contract:
 *
 * **Load-time guards** — each rejection is a [WasmLoadException], never a raw engine error
 * (a non-[us.tractat.kuilt.warp.WasmException] escaping `load` would bypass the executor's
 * terminal-error handling and trigger an anti-entropy retry storm on a verified-but-broken
 * kernel — a remotely-triggerable DoS):
 * - a declared import (capability violation);
 * - linear memory with no explicit max (the memory-bomb: unbounded `memory.grow`);
 * - a declared max or initial size exceeding [WasmSandboxConfig.maxMemoryPages] — two arms of one
 *   rule, and only the max arm is reachable by a spec-valid module (see
 *   [loadRejectsOversizeInitialWhoseDeclaredMaxIsWithinTheCap] for the algebra and for the vector
 *   that reaches the other one);
 * - a second linear memory, which the cap does not cover (see
 *   [loadRejectsModuleDeclaringASecondMemory]);
 * - a table with no explicit max, or tables whose maxima add up to more than 65,536 entries (see
 *   [loadRejectsTablesPastTheEntryLimit]);
 * - malformed bytes, whatever error they provoke in the engine; missing `warp_alloc`/`warp_run` ABI
 *   exports; no linear memory at all.
 *
 * **Run-time guards** — each fault is a [WasmExecutionException], never a hang or a raw error:
 * - a CPU-bomb kernel (infinite `loop`/`br`) is terminated near
 *   [WasmSandboxConfig.executionTimeout] with an error naming the exceeded budget, and the
 *   timeout must not poison subsequent invocations;
 * - a trap (`unreachable`) surfaces as an execution failure;
 * - `memory.grow` past the declared max is denied by the engine (the evidence that
 *   reject-no-max is a sufficient memory ceiling), while a grow *within* it succeeds and the
 *   bound moves with it (see [resultWrittenIntoNewlyGrownMemoryIsReadBack]);
 * - guest-controlled ABI words (alloc pointer, packed result pointer/length) with the high
 *   bit set are bounds-rejected, never sign-wrapped into host-memory access — **and so is a
 *   window that sets no high bit at all** and simply runs off the end
 *   (see [resultWindowPastMemoryEndIsBounded], which is what separates a real bounds check
 *   from a sign check).
 *
 * **Load-phase execution bound** — a module's `(start)` function runs at instantiation,
 * before any ABI call, so the invocation budget alone cannot bound it. The contract is
 * phase-agnostic: whether an impl runs `(start)` eagerly under a bounded `load` (surfacing
 * [WasmLoadException]) or defers instantiation to the first bounded invocation (surfacing
 * [WasmExecutionException]), a `(start)` CPU bomb must fail terminally near the budget —
 * never hang the host (see [startSectionCpuBombIsBoundedNotHung]).
 *
 * The CPU-bomb vectors burn REAL wall-clock CPU: the sandbox budget is dropped to 250 ms so a
 * non-conforming impl fails fast instead of wedging the test host. The `runTest` ceilings behind
 * that budget are *wedge backstops*, not measurements — a real-millisecond ceiling over real CPU
 * work measures the host as much as the code (#1739) — so they are sized with slack and must not
 * be tightened to "fail faster"; the impl's own budget is the fast detector.
 */
public abstract class WasmRuntimeConformanceSuite {

    /** A fresh runtime under test, honouring [config]. */
    public abstract fun newRuntime(config: WasmSandboxConfig): WasmRuntime

    private fun newRuntime(): WasmRuntime = newRuntime(WasmSandboxConfig())

    // ── Happy path — the guards must not over-reject a well-behaved kernel ──────────────────

    @Test
    public fun wellBehavedKernelRoundTrips(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = newRuntime().load(WasmKernelFixtures.REVERSE)
        assertContentEquals(byteArrayOf(4, 3, 2, 1), op.invoke(byteArrayOf(1, 2, 3, 4)))
    }

    @Test
    public fun emptyInputReturnsEmpty(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = newRuntime().load(WasmKernelFixtures.REVERSE)
        assertContentEquals(byteArrayOf(), op.invoke(byteArrayOf()))
    }

    @Test
    public fun repeatInvokeReusesTheInstance(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = newRuntime().load(WasmKernelFixtures.REVERSE)
        val input = "Hello, warp!".encodeToByteArray()
        val expected = input.reversedArray()
        val first = op.invoke(input)
        val second = op.invoke(input)
        assertAll(
            { assertContentEquals(expected, first) },
            { assertContentEquals(expected, second, "second invoke reuses the same instance") },
        )
    }

    // ── Load-time guards ─────────────────────────────────────────────────────────────────────

    /**
     * The import fixture's memory is bounded, so the capability violation is the only possible
     * rejection — the message assertion pins the import guard itself, not another guard firing
     * first.
     */
    @Test
    public fun loadRejectsModuleWithImports() {
        val ex = assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.IMPORTS) }
        assertContains(ex.message ?: "", "capability violation")
    }

    /**
     * An imported table is an import like any other (#4663). It is the kind an engine is likeliest to
     * leave out of what it reports: wasm3 counts imported functions, globals and memories, and loaded
     * this module.
     */
    @Test
    public fun loadRejectsAModuleThatImportsATable() {
        val ex = assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.TABLE_IMPORT) }
        assertContains(ex.message ?: "", "capability violation")
    }

    /**
     * The unified no-max rule: a module declaring linear memory with NO explicit max is
     * rejected at load on EVERY target. It is the only memory ceiling enforceable identically
     * everywhere — the browser cannot clamp a compiled module's limits after the fact — and
     * with it every loaded module carries a bounded, engine-enforced max
     * (see [growPastDeclaredMaxTraps]).
     */
    @Test
    public fun loadRejectsModuleDeclaringMemoryWithNoMax() {
        assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.NO_MAX_MEMORY) }
    }

    /**
     * The oversize-**max** arm of the size-cap rule, isolated: `bigmem.wat` declares `memory 1 64`,
     * so its max is over the cap while its initial (1 page) and its explicit max satisfy the other
     * two rules. The oversize-max guard is the only thing that can reject it, which is why this
     * property needs no message assertion — structure does the attributing.
     */
    @Test
    public fun loadRejectsModuleWithOversizeDeclaredMax() {
        assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.OVERSIZE_MAX_MEMORY) }
    }

    /**
     * A module that breaks the no-max rule **and** the size-cap rule at once is still one clean
     * [WasmLoadException] — and that is the entire claim, because this vector cannot say which
     * rule rejected it.
     *
     * [WasmKernelFixtures.OVERSIZE_INITIAL_MEMORY] declares `memory 32`: 32 initial pages, no max.
     * An impl that dropped the initial check entirely still rejects it on the no-max guard, so this
     * property is green either way — measured, not argued (#2315). It is named for what it holds
     * rather than for the guard it was once thought to pin, because an unisolatable property that
     * reads as isolated is worse than no property: a reader stops checking.
     *
     * What actually pins the two rules is elsewhere, one vector each:
     * [loadRejectsModuleDeclaringMemoryWithNoMax] (`memory 1` — in-cap initial, so only the no-max
     * rule can fire) and [loadRejectsModuleWithOversizeDeclaredMax] (`memory 1 64`). The initial
     * arm is the awkward one, and [loadRejectsOversizeInitialWhoseDeclaredMaxIsWithinTheCap]
     * explains why.
     */
    @Test
    public fun loadRejectsModuleWithNoMaxAndOversizeInitialMemory() {
        assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.OVERSIZE_INITIAL_MEMORY) }
    }

    /**
     * The oversize-**initial** arm, on the only input that can reach it.
     *
     * ### Why no spec-valid module can isolate this guard
     *
     * WebAssembly validates limits with `min <= max`. So in any valid module `initial > cap`
     * forces `max > cap` when a max is declared, and forces the no-max rule when it is not: the
     * initial arm is **subsumed** by its two neighbours, and every valid fixture that trips it
     * trips one of them too. That is not a fixture-authoring mistake to be corrected — it is
     * arithmetic, and it is why [loadRejectsModuleWithNoMaxAndOversizeInitialMemory] cannot
     * attribute its rejection however carefully it is written.
     *
     * ### So the vector is deliberately spec-invalid, and that is the case the guard is *for*
     *
     * [WasmKernelFixtures.INITIAL_ABOVE_DECLARED_MAX] declares `memory 32 16`: an explicit max
     * (no-max rule satisfied) sitting exactly at the cap (size-cap max arm satisfied) under an
     * initial of 32. Of the sandbox's three memory rules only the initial one is broken. The whole
     * reason a sandbox re-derives limits from the bytes is that it must not rest on the engine
     * doing so, and this is the input on which those two differ.
     *
     * ### The measurement, and why it makes this a tripwire rather than a live guard
     *
     * **No mutation of any shipped runtime reds this property**, and that is stated first because
     * an all-green cell read as an absence would be read as a gap. Deleting the `initial > cap`
     * check from all three impls leaves all four backends green, because each engine refuses this
     * module on its own and by a different mechanism:
     *
     * - **Chicory** — `Parser.parse` throws *"size minimum must not be greater than maximum"*;
     * - **browser** — `WebAssembly.Module()` throws *"maximum memory size (16 pages) is less than
     *   initial (32 pages)"*;
     * - **wasm3** — `m3_ParseModule` **accepts** `min > max`, and unmutated it is the sandbox's own
     *   guard that speaks (*"module initial memory 32 pages exceeds sandbox cap 16 pages"*); with
     *   the guard deleted, `m3_LoadModule` then fails to size the memory past the declared max
     *   (*"runtime ran out of memory"*). Two independent refusals, so still green.
     *
     * So the oversize-initial guard is defence in depth on every engine shipped today: subsumed
     * arithmetically for valid modules, and beaten to the punch by the engine for the one invalid
     * shape that could reach it. What this property holds is the **outcome** — a spec-invalid
     * limits pair is a terminal [WasmLoadException], never a raw engine error escaping the sealed
     * hierarchy, an input class no other vector here covers — and it reds the day a backend both
     * accepts `min > max` and sizes the initial from it. A future engine is exactly where that is
     * plausible; it is already true of one of the two wasm3 layers.
     *
     * **No message assertion**, for the same measurement: the three mechanisms word themselves
     * differently, and asserting `"initial"` would fail two conforming impls for checking limits
     * *earlier* than the sandbox does. The three preconditions below say what the vector is,
     * against the config actually used, so a drifted fixture or a changed default cap reds here
     * instead of quietly retargeting the property.
     *
     * **Mutation receipts**, measured on this branch — each applied alone and reverted, read out of
     * the results XML, tasks confirmed `EXECUTED`. Backends: `ChicoryWasmRuntimeConformanceTest`
     * (`jvmTest`), `Wasm3WasmRuntimeConformanceTest` (`macosArm64Test` and
     * `iosSimulatorArm64Test`), `BrowserWasmRuntimeConformanceTest` (`wasmJsBrowserTest`).
     *
     * | Mutation | Reds here | Reds elsewhere |
     * |---|---|---|
     * | Drop `initial > cap` from all three runtimes | **green on all four backends** — see above | nothing: 22 of 22 green on each |
     * | `initial > cap` → `initial >= cap`, all three | green — the module is refused either way | **[loadAcceptsInitialMemoryExactlyAtTheCap] on all four**, alone |
     * | **Fixture:** page count edited without the bytes (32 → 31) | [DeclaredLimitsVector]'s artefact check, at construction | nothing — the `by lazy` keeps it to this property |
     * | **Fixture:** vector regenerated coherently at `16 16` | preconditions 2 **and** 3, before the claim; precondition 1 correctly stays green | nothing |
     *
     * Row 1 is why this KDoc leads with the measurement. Row 2 is the honest limit of the property:
     * an off-by-one that *widens* the guard is invisible here, and only the boundary-acceptance
     * vector notices — the two together pin the threshold from both sides, and neither does alone.
     */
    @Test
    public fun loadRejectsOversizeInitialWhoseDeclaredMaxIsWithinTheCap() {
        // One config, used both to configure the runtime and to state the preconditions — a second
        // copy of the cap is exactly the pair that drifts.
        val config = WasmSandboxConfig()
        val vector = WasmKernelFixtures.INITIAL_ABOVE_DECLARED_MAX
        assertAll(
            {
                assertTrue(
                    vector.maxPages <= config.maxMemoryPages,
                    "the declared max must be within the cap, or the oversize-max guard rejects this " +
                        "vector too and it restates loadRejectsModuleWithOversizeDeclaredMax — " +
                        "${vector.maxPages} against ${config.maxMemoryPages}",
                )
            },
            {
                assertTrue(
                    vector.initialPages > vector.maxPages,
                    "and the initial must exceed that max, or this is an ordinary valid module and " +
                        "no rule is broken at all — ${vector.initialPages} against ${vector.maxPages}",
                )
            },
            {
                assertTrue(
                    vector.initialPages > config.maxMemoryPages,
                    "the initial must exceed the cap, or the guard under test never fires — " +
                        "${vector.initialPages} against ${config.maxMemoryPages}",
                )
            },
        )
        assertFailsWith<WasmLoadException>(
            "an over-cap initial is a memory-ceiling violation whether or not the engine also " +
                "objects to the limits, and must surface as a terminal load failure",
        ) { newRuntime(config).load(vector.bytes) }
    }

    /**
     * The size-cap rule's boundary, from below: a module declaring `memory 16 16` under a 16-page
     * cap is entirely legal and must load *and run*.
     *
     * ### Why the happy path does not already cover this
     *
     * [WasmKernelFixtures.REVERSE] declares `1 16`. Its **max** sits on the boundary, so an impl
     * that wrote `max >= cap` reds every happy-path property here — but its initial is 1, sixteen
     * pages clear of the edge, so `initial >= cap` is invisible to the entire suite. The two arms
     * of one rule are not symmetric in what the existing vectors pin, and this is the missing half:
     * the only vector whose initial touches the cap.
     *
     * It asserts a completed round trip rather than merely that `load` did not throw. On the
     * browser the guest is instantiated lazily in a worker at first invoke, so a property that
     * stopped at `load` would never allocate the 16 pages it is nominally about; the kernel's
     * `warp_run` returns a zero-length window, so the round trip is the smallest thing that proves
     * the module was really stood up at the cap.
     *
     * **What it cannot detect:** anything about *rejection*. A backend that deleted the initial
     * guard outright passes this happily — that direction belongs to
     * [loadRejectsOversizeInitialWhoseDeclaredMaxIsWithinTheCap], and the two together are what
     * pin the threshold from both sides.
     *
     * **Mutation receipts**, backends as above.
     *
     * | Mutation | Reds here | Reds elsewhere |
     * |---|---|---|
     * | `initial > cap` → `initial >= cap` — all three runtimes | **RED on all four backends**, and the red is the escaping *"module initial memory 16 pages exceeds sandbox cap 16 pages"* — the guard naming itself and both numbers | nothing: the sole failure of 22, 22, 22 and 41 |
     * | Drop `initial > cap` entirely — all three | green, correctly — this property is about over-rejection | see the sibling's table |
     * | **Fixture:** vector regenerated at `1 16` | precondition 1, before the claim | nothing |
     *
     * Row 2 is green on purpose and is the reason the pair exists: this property cannot see a guard
     * that has been deleted, and its sibling cannot see one that has been widened.
     */
    @Test
    public fun loadAcceptsInitialMemoryExactlyAtTheCap(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val config = WasmSandboxConfig()
        val vector = WasmKernelFixtures.INITIAL_AT_CAP
        assertAll(
            {
                assertEquals(
                    config.maxMemoryPages,
                    vector.initialPages,
                    "the initial must sit exactly ON the cap, or this vector pins no boundary and " +
                        "restates the happy path",
                )
            },
            {
                assertEquals(
                    config.maxMemoryPages,
                    vector.maxPages,
                    "and so must the max, or the module is not the largest one the sandbox permits",
                )
            },
        )
        val op = newRuntime(config).load(vector.bytes)
        assertContentEquals(
            byteArrayOf(),
            op.invoke(ByteArray(0)),
            "a module declaring the largest memory the sandbox permits must instantiate and run, " +
                "not merely survive load — the browser stands the guest up at first invoke",
        )
    }

    /**
     * The cap covers one memory, so a module with two is refused however well its first behaves.
     *
     * [WasmKernelFixtures.SECOND_MEMORY_NO_MAX] is a live breach rather than a shape: with no guard,
     * its `warp_run` grows the second memory by 100 pages against a 16-page cap and reports success.
     * Measured before the guard: Chicory and the browser both loaded and ran it, and only wasm3
     * refused it, because its parser allows one memory.
     */
    @Test
    public fun loadRejectsModuleDeclaringASecondMemory() {
        assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.SECOND_MEMORY_NO_MAX) }
    }

    /**
     * A table is host memory the memory cap does not see, so its size is bounded at load too (#3036).
     *
     * Measured before the guard: Chicory, V8 and wasm3 loaded all three vectors. Chicory and V8 also
     * granted a `table.grow` of 9,999,990 entries; wasm3 has no `table.grow`, and is held to the same
     * rule so that a module is not good on one peer and refused on another.
     */
    @Test
    public fun loadRejectsTablesPastTheEntryLimit() {
        assertAll(
            { assertFailsWith<WasmLoadException>("no max") { newRuntime().load(WasmKernelFixtures.TABLE_NO_MAX) } },
            { assertFailsWith<WasmLoadException>("one over") { newRuntime().load(WasmKernelFixtures.TABLE_MAX_OVER_LIMIT) } },
            {
                assertFailsWith<WasmLoadException>("over together") {
                    newRuntime().load(WasmKernelFixtures.TABLES_OVER_LIMIT_TOGETHER)
                }
            },
        )
    }

    /** The other side of [loadRejectsTablesPastTheEntryLimit]: compilers emit bounded tables, and those must run. */
    @Test
    public fun loadAcceptsATableExactlyAtTheEntryLimit(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = newRuntime().load(WasmKernelFixtures.TABLE_MAX_AT_LIMIT)
        assertContentEquals(byteArrayOf(3, 2, 1), op.invoke(byteArrayOf(1, 2, 3)))
    }

    /**
     * The evidence that checking the declared max at load is enough: the engine holds the guest to it.
     * An engine without `table.grow` (wasm3) may refuse the module instead.
     */
    @Test
    public fun tableGrowPastDeclaredMaxIsDenied(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = try {
            newRuntime().load(WasmKernelFixtures.TABLE_GROWS_PAST_MAX)
        } catch (_: WasmLoadException) {
            return@runTest
        }
        assertContentEquals(byteArrayOf(), op.invoke(ByteArray(0)), "a non-empty result means the grow was granted")
    }

    /**
     * A memory64 max too big for a 32-bit decode must still be refused: a decoder that overflows
     * reads 2^32 as 0 and 2^31 as negative, and both pass a `max > cap` check.
     *
     * **This is a non-regression pin.** Chicory calls the limits flag invalid, and V8 reports a max
     * above its 262,144-page limit, so going red there takes an engine change and a guard removal
     * together: the browser runtime's flag guard refuses memory64 before it decodes any limit. wasm3
     * reads the flag as "has a max" and lands on the sandbox's own guards, truncating 2^32 to 0 for
     * the no-max guard and leaving 2^31 for the cap guard. The decode's own reds are unit-level,
     * beside the browser runtime, where the parser lives.
     */
    @Test
    public fun loadRejectsMemory64MaxPastThe32BitRange() {
        assertAll(
            { assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.MEMORY64_MAX_2_POW_32) } },
            { assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.MEMORY64_MAX_2_POW_31) } },
        )
    }

    @Test
    public fun loadRejectsMalformedBytes() {
        assertFailsWith<WasmLoadException> { newRuntime().load(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x09)) }
    }

    /**
     * A section size of 2^31, which turns a signed 32-bit read position negative. The parser may
     * then fail with an error that is not its own type, and that error must not escape `load`: the
     * caller retries anything that is not a [us.tractat.kuilt.warp.WasmException] (#3035).
     */
    @Test
    public fun loadRejectsSectionSizePastTheSigned32BitRange() {
        assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.SECTION_SIZE_2_POW_31) }
    }

    /**
     * A name that claims 2^31 - 1 bytes in a 15-byte module. A parser that allocates the name first
     * runs out of memory, and on the JVM that is an `Error`, which a `catch (e: Exception)` misses.
     * It must still be a load failure: every retry would ask for the same memory (#4600).
     */
    @Test
    public fun loadRejectsNameLengthPastTheEndOfTheModule() {
        assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.NAME_LENGTH_2_POW_31_MINUS_1) }
    }

    /** No bytes at all: the runtime must refuse them before it takes the address of the first one. */
    @Test
    public fun loadRejectsEmptyBytes() {
        assertFailsWith<WasmLoadException> { newRuntime().load(ByteArray(0)) }
    }

    @Test
    public fun loadRejectsModuleMissingAbiExports() {
        assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.MISSING_ABI_EXPORTS) }
    }

    @Test
    public fun loadRejectsModuleMissingMemory() {
        assertFailsWith<WasmLoadException> { newRuntime().load(WasmKernelFixtures.MISSING_MEMORY) }
    }

    // ── Run-time guards ──────────────────────────────────────────────────────────────────────

    @Test
    public fun trapSurfacesAsExecutionException(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = newRuntime().load(WasmKernelFixtures.TRAP)
        assertFailsWith<WasmExecutionException> { op.invoke(ByteArray(0)) }
    }

    /**
     * The CPU-bomb defense (#965): a kernel spinning forever on a backward branch — no calls,
     * so nothing yields voluntarily — must be terminated near
     * [WasmSandboxConfig.executionTimeout] and surface [WasmExecutionException] naming the
     * exceeded budget, never hang the host. The guest burns real wall-clock CPU, so the
     * `runTest` timeout cannot pre-empt it; only the impl's own bound can.
     */
    @Test
    public fun cpuBombIsBoundedByExecutionTimeout(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val bounded = newRuntime(WasmSandboxConfig(executionTimeout = 250.milliseconds))
        val op = bounded.load(WasmKernelFixtures.CPU_BOMB)
        val ex = assertFailsWith<WasmExecutionException> { op.invoke(ByteArray(0)) }
        assertContains(ex.message ?: "", "exceeded", message = "names the budget, not a generic trap")
    }

    /**
     * The load-phase CPU bomb: a `(start)` function spinning forever runs at instantiation —
     * before any ABI call — so the per-invocation budget alone cannot bound it; an impl that
     * instantiates outside its execution budget hangs at `load` (a remotely-triggerable DoS:
     * kernels arrive from untrusted peers via lazy fetch). The contract is phase-agnostic —
     * an impl may run `(start)` under a bounded `load` (JVM, native: a load-time
     * [WasmLoadException]) or defer instantiation to the first bounded invocation (browser:
     * a run-time [WasmExecutionException]) — so the vector drives load + first invoke
     * together and accepts either [WasmException] arm, as long as it terminates near the
     * budget and names it.
     */
    @Test
    public fun startSectionCpuBombIsBoundedNotHung(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val bounded = newRuntime(WasmSandboxConfig(executionTimeout = 250.milliseconds))
        val ex = assertFailsWith<WasmException> {
            bounded.load(WasmKernelFixtures.START_CPU_BOMB).invoke(ByteArray(0))
        }
        assertContains(ex.message ?: "", "exceeded", message = "names the budget, not a generic trap")
    }

    /**
     * A `(start)` function that fails, on an instruction an engine may refuse with an error of the
     * host language rather than its own trap (see [WasmKernelFixtures.START_FILL_PAST_MEMORY]). Any
     * error that is not a [WasmException] makes the caller retry the module forever (#4600).
     *
     * Phase-agnostic like [startSectionCpuBombIsBoundedNotHung]: a runtime that instantiates in
     * `load` refuses it there with a [WasmLoadException], and one that instantiates at the first
     * invocation (browser) fails that with a [WasmExecutionException].
     */
    @Test
    public fun startSectionFailureIsTerminal(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        assertFailsWith<WasmException> {
            newRuntime().load(WasmKernelFixtures.START_FILL_PAST_MEMORY).invoke(ByteArray(0))
        }
    }

    /**
     * A timeout must not poison the runtime: the runaway op times out AGAIN on its next
     * invocation (whatever the impl's recovery mechanism — a cleared interrupt, a re-armed
     * deadline, a respawned worker — it must re-enforce the budget), and a well-behaved op on
     * the SAME runtime still produces correct bytes afterwards.
     *
     * ## Why the well-behaved arm asserts eventual success (#1739)
     *
     * Both arms share one runtime and therefore one [WasmSandboxConfig.executionTimeout]. The
     * runaway arm needs it *tight* (250 ms) or a non-conforming impl burns the test host; the
     * well-behaved arm needs it *generous*, because reversing three bytes costs microseconds of
     * guest work but its deadline also covers being scheduled onto a CPU. The well-behaved arm
     * lost that argument twice on 2026-07-27, false-timing-out at 1-minute load averages of 41
     * and 71.6 and passing in isolation both times — a budget on the *innocent* op asserts
     * "this host is not busy", not "the runtime recovered".
     *
     * Since one config cannot be both tight and generous, the scenario is retried instead —
     * and **only** on a budget overrun. Nothing this test protects is weakened, but the reason
     * is *not* that a poisoned runtime reads differently: an unreset deadline is mapped to an
     * overrun message by at least one impl. It is that (i) wrong bytes and a non-firing
     * `assertFailsWith` never reach the retry (they are [AssertionError]s, not
     * [WasmExecutionException]s), (ii) a trap, an interrupt or a dead worker carries different
     * message text, and (iii) any real recovery failure is **persistent**, so every attempt
     * overruns and the bounded retry still fails. See [retryingOnlyBudgetOverruns] for the
     * ordered argument, and for what an absorbed retry now reports (#1810). #1802's
     * residual-drain skew is no longer among what it absorbs — it is fixed at the source.
     *
     * One runtime is reused across attempts deliberately: each extra attempt puts two more
     * timeouts in front of the well-behaved invoke, which strengthens the recovery assertion,
     * and a common-code suite cannot close a [WasmRuntime] to reclaim a discarded one.
     */
    @Test
    public fun timeoutDoesNotPoisonSubsequentInvokes(): TestResult = runTest(timeout = WEDGE_BACKSTOP) {
        // One literal, used both to configure the runtime and to name the budget in the failure
        // message — editing them apart would make the diagnosis lie about what it diagnosed.
        val budget = 250.milliseconds
        val bounded = newRuntime(WasmSandboxConfig(executionTimeout = budget))
        val runaway = bounded.load(WasmKernelFixtures.CPU_BOMB)
        val reverse = bounded.load(WasmKernelFixtures.REVERSE)
        retryingOnlyBudgetOverruns(
            what = "a well-behaved op on a runtime that has just recovered from a timeout",
            budget = budget,
            prepareReference = {
                // Construct + load OUTSIDE the returned lambda: parse and instantiate dominate a
                // three-byte reverse, and the measurement this is compared against times the
                // invoke alone (#1810).
                val op = newRuntime(WasmSandboxConfig(executionTimeout = REFERENCE_BUDGET))
                    .load(WasmKernelFixtures.REVERSE)
                val invoke: suspend () -> Unit = { op.invoke(byteArrayOf(1, 2, 3)) }
                invoke
            },
        ) {
            assertFailsWith<WasmExecutionException> { runaway.invoke(ByteArray(0)) }
            assertFailsWith<WasmExecutionException>("recovered guest must time out again") {
                runaway.invoke(ByteArray(0))
            }
            assertContentEquals(byteArrayOf(3, 2, 1), reverse.invoke(byteArrayOf(1, 2, 3)))
        }
    }

    /**
     * Evidence that reject-no-max is a sufficient memory ceiling (#978): the engine must
     * enforce a module's DECLARED max at grow time. The kernel converts a denied
     * `memory.grow` into `unreachable`; if the engine did NOT honour the declared max the
     * grow would succeed, no trap would fire, and this test would fail — the signal that
     * load-time rejection alone does not bound that target's memory.
     */
    @Test
    public fun growPastDeclaredMaxTraps(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = newRuntime().load(WasmKernelFixtures.GROW_PAST_DECLARED_MAX)
        assertFailsWith<WasmExecutionException> { op.invoke(ByteArray(0)) }
    }

    // ── Guest-controlled ABI words (the OOB sandbox-escape vectors) ──────────────────────────

    @Test
    public fun resultPointerWithHighBitSetIsBounded(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = newRuntime().load(WasmKernelFixtures.HIGH_BIT_RESULT_POINTER)
        assertFailsWith<WasmExecutionException> { op.invoke(ByteArray(0)) }
    }

    @Test
    public fun resultLengthWithHighBitSetIsBounded(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = newRuntime().load(WasmKernelFixtures.HIGH_BIT_RESULT_LENGTH)
        assertFailsWith<WasmExecutionException> { op.invoke(ByteArray(0)) }
    }

    @Test
    public fun allocPointerWithHighBitSetIsBounded(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val op = newRuntime().load(WasmKernelFixtures.HIGH_BIT_ALLOC_POINTER)
        assertFailsWith<WasmExecutionException> { op.invoke(byteArrayOf(1, 2, 3, 4)) }
    }

    /**
     * A result window that is **in range and past the end** — an ordinary positive pointer
     * addressing real linear memory, whose `ptr + len` leaves it — is bounds-rejected.
     *
     * ### Why the three vectors above do not already cover this
     *
     * They all fail the same way: **bit 31 set**. An implementation whose entire guard is
     * `if (word < 0) reject` passes every one of them, and then reads 94 bytes past the end of
     * linear memory on `(resPtr = 65530, resLen = 100)` — a benign-looking pair no fixture in
     * [WasmKernelFixtures] could produce before this one. A bounds-check suite in which every
     * out-of-bounds vector happens to set the sign bit cannot tell a real bounds check from a
     * sign check, and this is a sandbox boundary: it is the thing that stops code another peer
     * sent you from reaching memory it should not.
     *
     * The in-range-past-end case *is* covered one layer down, by `WarpAbiResultTest` over
     * `requireInBounds` in `:kuilt-warp`. That proves the shared decoder is correct; it does not
     * prove any given runtime routes through it, which is precisely what every impl's KDoc
     * promises ("never a hand-rolled unpack") with nothing behind it.
     *
     * Three preconditions, then the claim. **1** neither ABI word has bit 31 set, so a sign-only
     * guard cannot be what rejects this; **2** the pointer itself addresses real memory, so a
     * guard that only clamps the pointer cannot be either; **3** the window really does leave
     * memory. They run **first**, and a failure among them ends the test before the claim, because
     * a claim about the wrong vector is not evidence. Then **4**: the impl surfaces
     * [WasmExecutionException] — a guest runtime fault, never an OOB host access and never a raw
     * error escaping the sealed hierarchy.
     *
     * 1–3 are the fixture's own preconditions, restated here so a reader of the property can see
     * what makes it different from its siblings; [InRangePastEndVector] makes a fixture that fails
     * them unconstructible, and cross-checks all three against the module bytes.
     *
     * **Mutation receipts**, measured on this branch — each applied alone, reverted, and read out
     * of the results XML. Three backends: `ChicoryWasmRuntimeConformanceTest` (`jvmTest`),
     * `Wasm3WasmRuntimeConformanceTest` (`macosArm64Test`), `BrowserWasmRuntimeConformanceTest`
     * (`wasmJsBrowserTest`).
     *
     * | Mutation | Reds here | Reds elsewhere |
     * |---|---|---|
     * | The hand-rolled signed unpack every impl's KDoc forbids: `requireInBounds` narrows to `Int` and checks only the sign — `:kuilt-warp` | **native RED**; JVM **green**; browser unreachable | 1 of 9 `WarpAbiResultTest`. **All three high-bit siblings stay green, on every backend** |
     * | The same defect in the browser's JS mirror — `asUintN` → `asIntN`, a sign check, and a clamping `slice` in place of the bounded view | **browser RED** | nothing: 19 of 20 green, siblings included |
     * | Drop the range arm but keep the words unsigned (`ptr < 0 \|\| len < 0`) | native: **the test binary crashed** | 4 of 9 `WarpAbiResultTest`; crashed the native runner on `allocPointerWithHighBitSetIsBounded` |
     * | **Fixture:** `resultPointer` back into the high-bit region | precondition, at construction | nothing |
     * | **Fixture:** `resultLength` shrunk until the window fits | precondition, at construction | nothing |
     * | **Fixture:** `resultLength` off by one from the module's own `i64.const` | the artefact cross-check, at construction | nothing |
     *
     * **Rows 1 and 2 are the finding**, and together they are #2314 demonstrated rather than
     * argued: on two of the three backends, an implementation that keeps a sign check and loses
     * the range check passes every pre-existing out-of-bounds vector in this suite and reds only
     * this one. On wasm3 the decode ends in raw pointer arithmetic (`base[ptr + i]` over
     * `m3_GetMemory`), so [InRangePastEndVector]'s window is read straight out of host memory and
     * handed back; in the browser the clamping `slice` silently returns a short array where the
     * bounded `Uint8Array(buffer, ptr, len)` view would have thrown.
     *
     * **The JVM cell is green, and that is worth saying out loud rather than leaving as an
     * absence.** Chicory's `Memory` API re-checks the narrowed index natively and throws, which
     * `ChicoryWasmRuntime` wraps — so the guard is layered there and no mutation of the shared
     * decoder *alone* reds this property on that backend. What it holds on the JVM is the contract
     * term (the fault surfaces as [WasmExecutionException], not a hang or a raw engine error);
     * what it holds for the *next* implementation is everything, because a new backend inherits
     * wasm3's shape — a raw memory view with no second opinion — far more often than Chicory's.
     *
     * Row 3 is the clumsy neighbour of row 1 and is reported because its shape is the argument:
     * dropping the range check while leaving the words unsigned lets a `0x8000_0000` alloc pointer
     * through as a positive `Long`, and wasm3 writes there — the native test binary died rather
     * than failing. It is *not* the mutation this property exists for, because it reds a sibling
     * too; row 1 is the discriminating one.
     *
     * The last three rows are the vacuity guards — the edits a fixture author commits by accident.
     * All three fail at [InRangePastEndVector]'s construction, before any assertion, and each
     * names the relation it broke. The last of them is the one no relational check could catch:
     * every number in the descriptor stays mutually consistent, and only the cross-check against
     * the module's own constant notices that it is describing a vector nobody is running.
     */
    @Test
    public fun resultWindowPastMemoryEndIsBounded(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val vector = WasmKernelFixtures.OOB_IN_RANGE_RESULT
        val op = newRuntime().load(vector.bytes)
        assertAll(
            {
                assertTrue(
                    vector.resultPointer < ABI_WORD_SIGN_BIT && vector.resultLength < ABI_WORD_SIGN_BIT,
                    "neither ABI word may set bit 31, or a sign-only guard rejects this vector for " +
                        "the wrong reason and it restates its three siblings — " +
                        "${vector.resultPointer} / ${vector.resultLength}",
                )
            },
            {
                assertTrue(
                    vector.resultPointer in 1 until vector.memoryBytes,
                    "the pointer must address real linear memory, or a guard that only clamps the " +
                        "pointer catches this too — ${vector.resultPointer} against ${vector.memoryBytes}",
                )
            },
            {
                assertTrue(
                    vector.resultPointer + vector.resultLength > vector.memoryBytes,
                    "and the window must leave it, or there is nothing out of bounds here — " +
                        "${vector.resultPointer + vector.resultLength} against ${vector.memoryBytes}",
                )
            },
        )
        assertFailsWith<WasmExecutionException>(
            "an in-range pointer whose window runs past the memory end is a bounds violation like " +
                "any other, and must surface as a guest runtime fault",
        ) { op.invoke(ByteArray(0)) }
    }

    /**
     * A guest that **successfully** grows linear memory mid-call and writes its result into the
     * new region gets those exact bytes back.
     *
     * ### Why a suite of refusals needs one success
     *
     * Every other loadable vector either never calls `memory.grow` or grows past its declared max
     * and traps ([growPastDeclaredMaxTraps]), so no property here has ever asked an implementation
     * to notice that the bound **moved**. A suite that only drives refusals is satisfied by an
     * implementation that refuses everything — and more to the point, the failure a legitimate
     * grow provokes is *silent corruption*, not an exception: a `ByteBuffer` whose backing store
     * moved on the JVM, a detached `ArrayBuffer` in the browser, a base pointer from
     * `m3_GetMemory` that a `realloc` invalidated on wasm3. All three shipped impls re-fetch after
     * the guest call and each says so in a comment; nothing held them to it.
     *
     * So this property asserts **content**, not absence of an exception. A host reading through a
     * stale handle either throws (which reds) or hands back other bytes (which also reds).
     *
     * ### How it proves its own rig fired
     *
     * "A grow happened" is not observable through [us.tractat.kuilt.warp.Op] — the result is
     * bytes — and a vector that quietly stopped growing would still return *something*, in bounds,
     * and pass. The kernel therefore writes the result pointer into the first four bytes of its own
     * result, and assertion 3 demands that pointer sit at or above the pre-grow memory end. It is a
     * self-report rather than a claim because the host read those bytes *from that address*. The
     * kernel also traps on a denied grow instead of falling through, so an engine that refuses the
     * grow reds rather than reverting this vector to a plain in-bounds read.
     *
     * Four assertions: **1** the result is the size the kernel promises; **2** the marker bytes
     * survive the round trip — the content claim; **3** the result was written at or above the
     * pre-grow memory end — the rig-fired claim; **4** and within the grown memory, so the
     * self-report is a real address rather than an arbitrary number.
     *
     * **Mutation receipts**, measured on this branch — each applied alone and reverted. Backends
     * as above.
     *
     * | Mutation | Reds here | Reds elsewhere |
     * |---|---|---|
     * | Bound the result against the memory size read **before** the guest call — `ChicoryWasmRuntime.runAbi` | RED: `window [65536, 65544) outside [0, 65536)` escapes `invoke` | nothing else in `jvmTest` |
     * | The same on native — `Wasm3WasmRuntime.runAbi` | RED, same window | nothing else in `macosArm64Test` |
     * | Cache `exports.memory.buffer` **before** `warp_run` — `BrowserWasmRuntime`'s worker | RED: *"Cannot perform Construct on a detached ArrayBuffer"* | nothing else in `wasmJsBrowserTest` |
     * | Cache the linear-memory **base pointer** before the guest call — `Wasm3WasmRuntime.runAbi` | **green** | nothing |
     * | **Fixture:** write the result at offset 0 instead of into the new page | **assertion 3 only** — *"0 against 65536"* | nothing |
     *
     * The first three rows are the property earning its place: each is the *exact* mechanism that
     * backend's own comment says it avoids, and before this vector existed each was held by the
     * comment alone. The browser row is the one to read twice — the detached-`ArrayBuffer` message
     * is the failure mode named in `BrowserWasmRuntime`'s KDoc, arriving as a real red.
     *
     * **Row 4 is green, and it is the more interesting measurement.** Caching wasm3's base pointer
     * across the grow — the stale-base bug `Wasm3WasmRuntime.memoryBaseFor`'s KDoc exists to
     * prevent — changes nothing, because m3 grew a 64 KiB arena to 128 KiB **in place** and the
     * cached pointer stayed valid. So this property does not pin that half of the contract on that
     * backend, and no property expressible over [us.tractat.kuilt.warp.Op] could: a base that is
     * still correct is indistinguishable from a base that was re-fetched. It is stated here rather
     * than left for a reader to assume the green row proves something. See [GrowThenWriteVector].
     *
     * Row 5 is the vacuity guard, and the one that matters day to day: it is the fixture edit that
     * turns this back into an ordinary round-trip property, and assertion 3 is the only thing that
     * notices.
     */
    @Test
    public fun resultWrittenIntoNewlyGrownMemoryIsReadBack(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val vector = WasmKernelFixtures.GROW_THEN_WRITE
        val result = newRuntime().load(vector.bytes).invoke(ByteArray(0))
        assertAll(
            {
                assertEquals(
                    vector.resultSize,
                    result.size,
                    "the kernel returns a self-reported pointer plus its marker; a different size " +
                        "means it never reached its return, so nothing below is readable",
                )
            },
            {
                assertContentEquals(
                    vector.marker,
                    vector.markerOf(result),
                    "the marker must survive the round trip — a host reading through a handle the " +
                        "grow invalidated hands back other bytes, and that is silent corruption " +
                        "rather than an exception",
                )
            },
            {
                assertTrue(
                    vector.reportedPointer(result) >= vector.memoryEndBeforeGrow,
                    "the result must have been written at or above the PRE-GROW memory end, or this " +
                        "vector never exercised newly-grown memory and is an ordinary round trip — " +
                        "${vector.reportedPointer(result)} against ${vector.memoryEndBeforeGrow}",
                )
            },
            {
                assertTrue(
                    vector.reportedPointer(result) + vector.resultSize <= vector.memoryEndAfterGrow,
                    "and inside the grown memory, or the self-reported pointer is an arbitrary " +
                        "number rather than the address these bytes came from — " +
                        "${vector.reportedPointer(result)} against ${vector.memoryEndAfterGrow}",
                )
            },
        )
    }

    private companion object {
        /**
         * The `runTest` ceiling for [timeoutDoesNotPoisonSubsequentInvokes]. A wedge backstop only:
         * it catches an impl that hangs where its own [WasmSandboxConfig.executionTimeout] should
         * have fired, and it has to cover several retried attempts on a contended host, so it is
         * deliberately far larger than the work it bounds (#1739).
         */
        val WEDGE_BACKSTOP: Duration = 60.seconds

        /**
         * The generous budget the exhaustion-path reference invocation runs under. Strictly smaller
         * than [WEDGE_BACKSTOP], and by a wide margin: the retried attempts have already spent part
         * of that ceiling by the time the reference runs, so a reference sharing the ceiling's value
         * could never complete before `runTest` fired — yielding an opaque timeout in place of the
         * diagnostic report. Five seconds is ~1400x the measured reference cost on an idle host.
         */
        val REFERENCE_BUDGET: Duration = 5.seconds
    }
}
