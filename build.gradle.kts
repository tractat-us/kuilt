plugins {
    alias(libs.plugins.kover)
    alias(libs.plugins.dokka)
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.androidLibrary) apply false
}

// Root aggregation for both doc/coverage tools:
//   - Kover: `koverXmlReport`/`koverHtmlReport` → one merged coverage report.
//   - Dokka: `dokkaGenerate` → ONE browsable HTML API site at build/dokka/html/
//     listing all modules (without it the root task renders only the empty root).
// Each module gets the aggregation dependency only if it actually applies the
// tool — `plugins.withId` adds it lazily per applied plugin. This excludes
// `:kuilt-bom` (a Gradle `java-platform` with no sources/coverage and neither
// plugin) and any future platform module. A plain
// `subprojects.forEach { kover(it) }` instead fails to resolve the BOM's
// non-existent `kover`/`dokka` variant.
subprojects.forEach { sub ->
    sub.plugins.withId("org.jetbrains.kotlinx.kover") {
        dependencies { kover(sub) }
    }
    sub.plugins.withId("org.jetbrains.dokka") {
        dependencies { dokka(sub) }
    }
}

val kuiltVersionLine: String = providers.gradleProperty("kuiltVersionLine").get()

allprojects {
    // CI passes -Pversion=${kuiltVersionLine}.0-dev.<run_number> (see publish.yml).
    // Local builds get a non-releasable -dev marker derived from the same line.
    group = "us.tractat.kuilt"
    version = (findProperty("version") as? String)
        ?.takeIf { it.isNotBlank() && it != "unspecified" } ?: "$kuiltVersionLine.0-dev"
}

// Categorical test backstops — applied to every JVM test task in every subproject.
//
// 1. Timeout: kill any hung JVM test process after 15 min so CI surfaces a failure
//    at the task level (with a named stack trace) rather than waiting for the
//    30-min job cancel that produces no actionable signal. 15 min is generous for
//    any single module's test task (kuilt-crdt:jvmTest peaks at ~9 min on a cold
//    build) while still catching a true hang well before the job-level 30-min cap.
//    See #329 for the incident.
//
// 2. kotlinx.coroutines.debug: names every coroutine with its launch call-site.
//    When a runTest timeout fires, the JVM dump (from the jstack watchdog in
//    ci.yml) shows "Coroutine …, created at …" instead of anonymous threads,
//    making the hung coroutine immediately identifiable.
subprojects {
    tasks.withType<Test>().configureEach {
        timeout.set(java.time.Duration.ofMinutes(15))
        systemProperty("kotlinx.coroutines.debug", "")
    }
    // 3. Elapsed-vs-ceiling on timeout-shaped failures — see TimeoutShape below (#1931).
    //    On EVERY test task, not just the JVM ones: `Test` does not cover the Kotlin/Native or
    //    Kotlin/JS test tasks (they extend `AbstractTestTask` directly), and Native is the platform
    //    whose console rendering is worst.
    tasks.withType<AbstractTestTask>().configureEach {
        addTestListener(TimeoutShapedFailureReporter(reports.junitXml.outputLocation.locationOnly.map { it.asFile.path }))
    }
    // 4. A stress-probe run always executes (#3865). `-Pconcurrency.stress.tests=true` is how every
    //    module un-gates its `*ConcurrencyTest` probes, and how the `concurrency-probes`,
    //    `nw-concurrency-probes` and `capability-probes` CI jobs and apple-nightly select them. A probe
    //    samples a different thread interleaving on each run, so a result replayed from the build
    //    cache, or a task skipped as up to date, is a green row that sampled nothing: before this,
    //    six `main` runs carried one byte-identical `kuilt-heddle` results timestamp. Gradle never
    //    caches a failure, so only the greens were affected. Keyed on the flag alone, so an ordinary
    //    test task's caching is untouched. With the flag on, a whole test task is uncacheable,
    //    ordinary tests included, unless `--tests` narrows it, as every CI step does.
    if (providers.gradleProperty("concurrency.stress.tests").orNull == "true") {
        tasks.withType<AbstractTestTask>().configureEach {
            outputs.doNotCacheIf("a -Pconcurrency.stress.tests run samples a fresh interleaving every time (#3865)") { true }
            outputs.upToDateWhen { false }
        }
    }
}

// ─── Timeout-shaped failures print elapsed-vs-ceiling (#1931) ────────────────────────────────────
//
// Gradle renders a failed test on the console as `<exception class> at <file>:<line>` and NOTHING
// else — no message. For a `runTest` wall-clock trip on Kotlin/Native that is
//
//     kotlinx.coroutines.test.UncompletedCoroutinesError at null:-1
//
// which reads as "the stack is missing" and makes the failure look undiagnosable. It is not. The
// archived results XML already carries the full stack, the exception MESSAGE, and a `time=`
// attribute. The gap is the console, not the data — so this is a REPORTING fix and adds nothing to
// any test.
//
// Two values decide "slow box or genuinely wedged", and both are in hand at `afterTest`:
//
//   * ELAPSED — `TestResult.endTime - startTime`, millisecond granularity (the results XML's
//     `time=` to 3 decimal places is computed from the same pair).
//   * The CEILING — Gradle does not know it (it is a Kotlin-level value), but the coroutines library
//     puts it in the exception MESSAGE verbatim. Four shapes, all parsed below, all pinned to
//     kotlinx-coroutines 1.11.0 sources; re-check them on an upgrade, because a reworded message
//     silently degrades this to elapsed-only rather than failing:
//       "After waiting for 5s, …"                    `test/TestBuilders.kt:343` and `:547`
//       "Timed out waiting for 5000 ms"              `Timeout.kt:275` (real-time `withTimeout`)
//       "Timed out waiting for 5s"                   `flow/operators/Delay.kt:403` (`Flow.timeout`)
//       "Timed out after 750ms of _virtual_ …"       `test/TestDispatcher.kt:46`
//     When none matches, elapsed is printed alone rather than a guess — that is still most of the
//     value, because the reader can compare it to the constant in the test source.
//
// Read the percentage as "did this consume its whole budget?", NOT as a precise overshoot — the two
// platforms bracket 100% from opposite sides, measured here on an idle box (load ~2.4):
//
//   * JVM — elapsed runs slightly OVER (2.193 s against a 2 s ceiling, 110%).
//   * Kotlin/Native — elapsed runs a constant ~0.7 s UNDER, so it approaches 100% from below as the
//     ceiling grows: 1.333 s / 2 s (67%), 5.267 s / 6 s (88%), 11.233 s / 12 s (94%). The K/N test
//     runner's clock starts after the ceiling's does; the same understated value is what Gradle
//     writes into the results XML's `time=`, so this is a property of the data, not of this code.
//
// Honesty about what the ratio means: when a `runTest` ceiling trips, elapsed is ~always within a
// second of the ceiling, so the percentage is near-tautologically ~100%. What the line actually buys
// is (a) the ceiling is NAMED, without opening the source to chase a named backstop constant;
// (b) the message is surfaced, and its variants are the real discriminator — "the test completed,
// but only after the timeout" is a slow box, "the test body did not run to completion" is a wedge,
// "active child jobs" is a leak; and (c) elapsed separates a ceiling trip (elapsed ≈ ceiling) from a
// teardown-leak `UncompletedCoroutinesError` (elapsed ≪ ceiling), which carries no ceiling in its
// message at all. For a real-time `withTimeout` the ratio is not tautological and reads normally; for
// the VIRTUAL-time variant the percentage is suppressed outright, since comparing wall-clock elapsed
// to a virtual budget is a category error (a 750 ms virtual ceiling trips in 4 ms of wall clock).
//
// Deliberately scoped to TIMEOUT-SHAPED failures: an ordinary assertion failure already renders a
// line in the test's own source and needs no help; a `runTest` trip renders a line inside the
// coroutines library. Known and accepted over-trigger: a test asserting ON one of these message
// texts, should it fail, matches the phrase predicate and gets an extra informational line. Known
// gap: the task-level `timeout` above kills the whole task and produces no per-test result, so a
// task timeout is out of a test listener's reach by construction.
//
// THE HOST SLEPT (#3901). When a Mac sleeps mid-run, every wall-clock budget that spans the sleep
// trips, and `← slow box or wedge?` sends the reader after a defect that is not there: #3888 was an
// open bug for a day before `pmset -g log` showed the host asleep for most of the run. So on macOS,
// for a wall-clock budget, the block gains one line saying how long the host slept inside it:
//
//     host slept 25m 2s during this test (pmset, 9 spells): wall-clock budgets are not meaningful here
//
// Why `pmset` and not two JVM clocks. On JDK 25 macOS, `System.nanoTime()` is `mach_absolute_time()`
// (HotSpot `os_bsd.cpp`, `os::javaTimeNanos`), which Apple documents as not advancing during sleep,
// while `currentTimeMillis()` is the wall clock. Measured without sleeping anything: a JDK 25.0.2
// JVM 99,606 s old by the wall reported 48,511 s of `VM.uptime`, a 51,095 s gap, and `pmset` puts
// 51,610 s of sleep in that span. So the clocks would work, but only over an interval the daemon
// brackets itself, and the interval that matters can begin before Gradle hears of the test (next
// paragraph). `pmset`'s events carry timestamps, so any window can be searched after the fact.
//
// The window is [recorded start, recorded end], widened back to `end - ceiling` when that is
// earlier (`budgetStart`). Kotlin/Native's recorded times are when the Gradle daemon READ each
// `##teamcity[testStarted …]`/`[testFinished …]` line: the runner's lines carry no `timestamp=`,
// so KGP's `TCServiceMessagesClient` stamps them with `System.currentTimeMillis()` and ignores the
// runner's `duration=`. That is a wall clock, so #3888's 1.007 s is not a sleep-stopped clock: the
// two lines reached Gradle a second apart, and a sleep before the first is outside [start, end].
//
// A dark wake counts as awake. The CPU runs in one, and so do the build and its tests: the
// clock gap above matches `pmset` to 1% with dark wakes counted awake and is 3,400–5,600 s off
// counted asleep. So the 2026-11-30 run that #3888 came from slept 25m 2s, though the lid was shut
// from 13:47:11 to 14:19:55 (32m 44s); the other 7m 42s were ten dark wakes of up to 132 s each.
//
// `pmset -g log` is read once per timeout-shaped failure, never per test, bounded at 10 s (it
// takes ~2 s for ~8 MB here). Off macOS, or when it is missing, slow or fails, the block is
// exactly what it was. `TimeoutShapeControls` replays the 2026-11-30 log through all of it.
//
// Declared as a top-level object/class rather than script-level functions for the same reason
// `KotlinCodeScanner` is (see "Guard plumbing" below): a script-level `fun` referenced from a lazily
// executed body captures the `Build_gradle` script instance, which the configuration cache cannot
// serialize. A top-level class in a Kotlin script compiles to a STATIC nested class and captures
// nothing.
object TimeoutShape {
    /** Exception simple names that mean "a duration budget was exceeded". */
    private val TIMEOUT_TYPES = listOf("UncompletedCoroutinesError", "TimeoutCancellationException")

    /** One `Duration.toString()` component (`1.5s`, `500ms`) or a `<n> ms` pair. Longest unit first. */
    private const val TOKEN = """\d+(?:\.\d+)?\s*(?:ms|us|ns|d|h|m|s)"""

    /** The declared ceiling as the coroutines library writes it, e.g. `After waiting for 1m 30s,`. */
    private val CEILING =
        Regex("""(?:After waiting for|Timed out waiting for|Timed out after)\s+($TOKEN(?:\s+$TOKEN)*)""")

    private val COMPONENT = Regex("""(\d+(?:\.\d+)?)\s*(ms|us|ns|d|h|m|s)""")

    /**
     * `TestDispatcher.timeoutMessage` (1.11.0 `TestDispatcher.kt:46`) marks a budget spent in VIRTUAL
     * time. Wall-clock elapsed is not comparable to it — the budget was consumed by advancing the test
     * clock, not by the box — so the percentage is suppressed rather than printed as a category error.
     */
    private const val VIRTUAL_MARKER = "of _virtual_ (kotlinx.coroutines.test) time"

    /** True when [className] or [message] identifies a duration-budget failure. */
    fun isTimeoutShaped(className: String?, message: String?): Boolean =
        TIMEOUT_TYPES.any { className.orEmpty().contains(it) || message.orEmpty().contains(it) } ||
            CEILING.containsMatchIn(message.orEmpty())

    /** The ceiling exactly as the message spells it (`5s`, `1m 30s`, `5000 ms`), or null. */
    fun ceilingText(message: String?): String? = CEILING.find(message.orEmpty())?.groupValues?.get(1)

    /** [ceilingText] in milliseconds, or null when it does not parse. */
    fun ceilingMillis(ceiling: String): Double? {
        var total = 0.0
        var matched = false
        for (m in COMPONENT.findAll(ceiling)) {
            val value = m.groupValues[1].toDoubleOrNull() ?: return null
            total += value * when (m.groupValues[2]) {
                "d" -> 86_400_000.0
                "h" -> 3_600_000.0
                "m" -> 60_000.0
                "s" -> 1_000.0
                "ms" -> 1.0
                "us" -> 0.001
                else -> 0.000_001 // "ns"
            }
            matched = true
        }
        return if (matched) total else null
    }

    /**
     * `<class>: <message>`, without repeating the class when the message already carries it —
     * Kotlin/Native reports the message as the full `toString()` where the JVM reports it bare.
     */
    fun describe(className: String?, message: String?): String {
        val type = className.orEmpty()
        val text = message.orEmpty()
        return when {
            type.isEmpty() -> text
            text.startsWith("$type:") -> text
            else -> "$type: $text"
        }
    }

    /**
     * The console block for one timeout-shaped failure, or null when [result] is not one.
     *
     * [hostSleep] answers "how long was the host asleep between these two wall-clock instants?" and
     * is asked at most once, only for a wall-clock budget; the default never asks, which is today's
     * output exactly.
     */
    fun render(
        qualifiedName: String,
        result: TestResult,
        resultsDir: String,
        hostSleep: (fromMs: Long, toMs: Long) -> HostSleep? = { _, _ -> null },
    ): String? {
        val failure = result.failures.firstOrNull { isTimeoutShaped(it.details.className, it.details.message) }
            ?: return null
        val elapsedMs = (result.endTime - result.startTime).coerceAtLeast(0)
        val elapsed = "%.3fs".format(java.util.Locale.ROOT, elapsedMs / 1000.0)
        val ceiling = ceilingText(failure.details.message)
        val ceilingMs = ceiling?.let(::ceilingMillis)
        val virtual = failure.details.message.orEmpty().contains(VIRTUAL_MARKER)
        val budget = when {
            ceiling == null ->
                "elapsed $elapsed, no ceiling in the message — compare it with the timeout in the test source"
            virtual ->
                "elapsed $elapsed wall-clock, ceiling $ceiling of VIRTUAL time — not comparable; " +
                    "the budget went on advancing the test clock, not on the box"
            ceilingMs == null -> "elapsed $elapsed vs ceiling $ceiling"
            else ->
                "elapsed $elapsed vs ceiling $ceiling (${Math.round(elapsedMs / ceilingMs * 100)}%)" +
                    "  ← slow box or wedge?"
        }
        val slept = if (virtual) null else
            hostSleep(budgetStart(result.startTime, result.endTime, ceilingMs), result.endTime)
        return buildString {
            appendLine("TIMEOUT-SHAPED FAILURE  $qualifiedName — $budget")
            if (slept != null) appendLine(sleepNote(slept))
            appendLine("    ${describe(failure.details.className, failure.details.message)}")
            append("    full stack + per-test timings: $resultsDir")
        }
    }

    // ── Host sleep (#3901) — see "The host slept" in the header above ──

    /** Time the host spent asleep inside a window, and in how many separate spells. */
    class HostSleep(val millis: Long, val spells: Int) {
        override fun toString(): String = "HostSleep(${millis}ms, $spells spells)"
        override fun equals(other: Any?): Boolean =
            other is HostSleep && other.millis == millis && other.spells == spells
        override fun hashCode(): Int = millis.hashCode() * 31 + spells
    }

    /**
     * Where the window to search for sleep starts: the recorded start, or [ceilingMs] before the
     * recorded end when that is earlier. A budget that tripped at `end` began at least its ceiling
     * before, on any clock that runs no faster than the wall, so the widened window never reaches
     * outside the budget. It matters on Kotlin/Native, whose recorded start can be the moment a line
     * reached Gradle rather than the moment the test began.
     */
    fun budgetStart(startMs: Long, endMs: Long, ceilingMs: Double?): Long =
        if (ceilingMs == null) startMs else minOf(startMs, endMs - ceilingMs.toLong())

    /**
     * One `pmset -g log` line: the timestamp with its UTC offset, the event-type column, then the
     * details. The type is padded with spaces and ended by a tab; a copy off a terminal has only the
     * spaces, so either ends it. The lazy type stops at the first gap, so `Wake Requests` stays one
     * type instead of reading as a `Wake`.
     */
    private val PMSET_EVENT =
        Regex("""^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d [-+]\d{4}) (\S+(?: \S+)*?)(?: *\t| {2,})(.*)$""")

    private val PMSET_TIME =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss Z", java.util.Locale.ROOT)

    /**
     * How long the host slept between [fromMs] and [toMs] (epoch milliseconds), read from the lines
     * of `pmset -g log`; null when under a second. A `Sleep` event starts a spell unless its details
     * say `Entering DarkWake`; a `Wake` or `DarkWake` ends it. A dark wake counts as AWAKE: the CPU
     * runs and so do the build and its tests. Every other event type is ignored. A spell still open
     * at the end of the log is clipped at [toMs].
     */
    fun hostSleep(pmsetLog: Sequence<String>, fromMs: Long, toMs: Long): HostSleep? {
        val events = pmsetLog.mapNotNull { line ->
            val (time, type, details) = PMSET_EVENT.matchEntire(line)?.destructured ?: return@mapNotNull null
            val asleep = when (type) {
                "Sleep" -> !details.startsWith("Entering DarkWake")
                "Wake", "DarkWake" -> false
                else -> return@mapNotNull null
            }
            java.time.OffsetDateTime.parse(time, PMSET_TIME).toInstant().toEpochMilli() to asleep
        }.sortedBy { it.first } // stable: events logged in the same second keep the log's order
        var asleepSince: Long? = null
        var total = 0L
        var spells = 0
        fun wake(at: Long) {
            val since = asleepSince ?: return
            val overlap = minOf(at, toMs) - maxOf(since, fromMs)
            if (overlap > 0) {
                total += overlap
                spells++
            }
            asleepSince = null
        }
        for ((at, asleep) in events) {
            if (!asleep) wake(at) else if (asleepSince == null) asleepSince = at
        }
        wake(toMs)
        return if (total >= 1_000) HostSleep(total, spells) else null
    }

    /** `1h 2m 3s`, `25m 2s`, `29s` — whole seconds, largest unit first. */
    fun formatDuration(millis: Long): String {
        val seconds = millis / 1_000
        val (h, m, s) = Triple(seconds / 3_600, seconds % 3_600 / 60, seconds % 60)
        return when {
            h > 0 -> "${h}h ${m}m ${s}s"
            m > 0 -> "${m}m ${s}s"
            else -> "${s}s"
        }
    }

    /** The line [render] adds when the host slept during the budget. */
    fun sleepNote(slept: HostSleep): String {
        val spells = if (slept.spells > 1) ", ${slept.spells} spells" else ""
        return "    host slept ${formatDuration(slept.millis)} during this test (pmset$spells): " +
            "wall-clock budgets are not meaningful here"
    }
}

/**
 * Reads `pmset -g log` for [TimeoutShape.hostSleep], and only when a timeout-shaped failure is being
 * rendered. Off macOS, or when `pmset` is missing, fails, or outlasts [TIMEOUT_SECONDS], the answer
 * is null and the block prints as it always did; nothing here can fail the build or the test task.
 * Runs at execution time from a test listener, so the configuration cache never sees the process.
 */
object PmsetHostSleep {
    private const val PMSET = "/usr/bin/pmset"
    private const val TIMEOUT_SECONDS = 10L
    private val logger = Logging.getLogger("kuilt.timeout-shape")

    fun during(fromMs: Long, toMs: Long): TimeoutShape.HostSleep? {
        if (!System.getProperty("os.name").orEmpty().startsWith("Mac")) return null
        if (!java.io.File(PMSET).canExecute()) return null
        // To a file rather than a pipe: `pmset -g log` writes megabytes, and a pipe nobody drains
        // while waiting would block it until the timeout.
        var out: java.io.File? = null
        return try {
            val file = java.io.File.createTempFile("kuilt-pmset-", ".log").also { out = it }
            val process = ProcessBuilder(PMSET, "-g", "log")
                .redirectOutput(file)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
            when {
                !process.waitFor(TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS) -> {
                    process.destroyForcibly()
                    logger.info("pmset -g log took over ${TIMEOUT_SECONDS}s; no host-sleep note")
                    null
                }
                process.exitValue() != 0 -> {
                    logger.info("pmset -g log exited ${process.exitValue()}; no host-sleep note")
                    null
                }
                else -> file.useLines { TimeoutShape.hostSleep(it, fromMs, toMs) }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (e: Exception) {
            logger.info("pmset -g log unreadable ($e); no host-sleep note")
            null
        } finally {
            out?.delete()
        }
    }
}

/** Prints [TimeoutShape.render] for every timeout-shaped failure on the task it is attached to. */
class TimeoutShapedFailureReporter(private val resultsDir: Provider<String>) : TestListener {
    override fun beforeSuite(suite: TestDescriptor): Unit = Unit
    override fun afterSuite(suite: TestDescriptor, result: TestResult): Unit = Unit
    override fun beforeTest(testDescriptor: TestDescriptor): Unit = Unit

    override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {
        if (result.resultType != TestResult.ResultType.FAILURE) return
        val qualifiedName = listOfNotNull(testDescriptor.className, testDescriptor.name).joinToString(".")
        // The DIRECTORY, never a constructed file name: the results XML is `TEST-<class>.xml` on the
        // JVM but `TEST-<task>.<class>.xml` on Kotlin/Native, and a wrong path is worse than none.
        val block = TimeoutShape.render(qualifiedName, result, resultsDir.get(), PmsetHostSleep::during) ?: return
        Logging.getLogger("kuilt.timeout-shape").lifecycle(block)
    }
}

// The host-sleep note's POSITIVE CONTROL (#3901), run by `verifyTimeoutShapeHostSleep` below and so
// by `rootGuards`. In the task rather than a test source set for the reason
// `ConstructionLaunchControls` gives: nothing can compile against this script but the script.
//
// The fixture is `pmset -g log` from the run #3888 came from, 2026-11-30 13:41–14:29 -0500, copied
// from `pmset -g log | grep -E '^2026-11-30 1[34]:'` keeping the `Sleep`, `Wake` and `DarkWake`
// lines and two of its nine `Wake Requests` lines, the ones that land inside a sleep: misread as a
// `Wake`, either would end that sleep early and cut the run's total. The tab after the type column
// is shown as a space, as a terminal shows it, and trailing padding is trimmed; the `realTab` arm
// puts the tab back.
//
// The expected values were computed outside this code, by a separate Python reading of the same
// lines, not by hand and not by this parser.
object TimeoutShapeControls {
    private val log = """
            2026-11-30 13:47:11 -0500 Sleep                Entering DarkWake state due to 'Clamshell Sleep':TCPKeepAlive=active Using AC (Charge:100%)
            2026-11-30 13:47:16 -0500 Sleep                Entering Sleep state due to 'Clamshell Sleep':TCPKeepAlive=active Using Batt (Charge:100%) 383 secs
            2026-11-30 13:47:16 -0500 Wake Requests        [process=mDNSResponder request=Maintenance deltaSecs=7199 wakeAt=2026-11-30 15:47:16 info="upkeep wake"] [process=dasd request=SleepService deltaSecs=981 wakeAt=2026-11-30 14:03:38 info="com.apple.dasd:501:com.apple.intelligenceflow.toolbox.update.fastpass"] [process=powerd request=TCPKATurnOff deltaSecs=316859 wakeAt=2026-12-04 05:48:16] [process=powerd request=CSPNEvaluation deltaSecs=7254 wakeAt=2026-11-30 15:48:11] [*process=powerd request=UserWake deltaSecs=594 wakeAt=2026-11-30 13:57:11 info="com.apple.alarm.user-invisible-com.apple.acmd.alarm,549"]
            2026-11-30 13:53:39 -0500 DarkWake             DarkWake from Deep Idle [CDNP] : due to smc.sysState.Wake(0x70070000) wifibt SMC.OutboxNotEmpty/ Using BATT (Charge:100%) 45 secs
            2026-11-30 13:54:24 -0500 Sleep                Entering Sleep state due to 'Maintenance Sleep':TCPKeepAlive=active Using Batt (Charge:100%) 167 secs
            2026-11-30 13:57:11 -0500 DarkWake             DarkWake from Deep Idle [CDNP] : due to NUB.SPMI0Sw3IRQ nub-spmi0.0x02 rtc/Maintenance Using BATT (Charge:100%) 45 secs
            2026-11-30 13:57:56 -0500 Sleep                Entering Sleep state due to 'Maintenance Sleep':TCPKeepAlive=active Using Batt (Charge:100%) 129 secs
            2026-11-30 14:00:05 -0500 DarkWake             DarkWake from Deep Idle [CDNP] : due to smc.sysState.Wake(0x70070000) wifibt SMC.OutboxNotEmpty/ Using BATT (Charge:100%) 45 secs
            2026-11-30 14:00:50 -0500 Sleep                Entering Sleep state due to 'Maintenance Sleep':TCPKeepAlive=active Using Batt (Charge:100%) 18 secs
            2026-11-30 14:01:08 -0500 DarkWake             DarkWake from Deep Idle [CDNP] : due to smc.sysState.Wake(0x70070000) wifibt SMC.OutboxNotEmpty/ Using BATT (Charge:100%) 45 secs
            2026-11-30 14:01:53 -0500 Sleep                Entering Sleep state due to 'Maintenance Sleep':TCPKeepAlive=active Using Batt (Charge:100%) 61 secs
            2026-11-30 14:02:54 -0500 DarkWake             DarkWake from Deep Idle [CDNP] : due to smc.sysState.Wake(0x70070000) wifibt SMC.OutboxNotEmpty/ Using BATT (Charge:100%) 45 secs
            2026-11-30 14:03:39 -0500 Sleep                Entering Sleep state due to 'Maintenance Sleep':TCPKeepAlive=active Using Batt (Charge:100%) 674 secs
            2026-11-30 14:14:53 -0500 DarkWake             DarkWake from Deep Idle [CDNP] : due to smc.sysState.Wake(0x70070000) wifibt SMC.OutboxNotEmpty/ Using BATT (Charge:100%) 132 secs
            2026-11-30 14:17:05 -0500 Sleep                Entering Sleep state due to 'Maintenance Sleep':TCPKeepAlive=active Using Batt (Charge:100%) 36 secs
            2026-11-30 14:17:41 -0500 DarkWake             DarkWake from Deep Idle [CDNP] : due to smc.sysState.Wake(0x70070000) wifibt SMC.OutboxNotEmpty/ Using BATT (Charge:100%) 45 secs
            2026-11-30 14:18:26 -0500 Sleep                Entering Sleep state due to 'Maintenance Sleep':TCPKeepAlive=active Using Batt (Charge:100%) 8 secs
            2026-11-30 14:18:34 -0500 DarkWake             DarkWake from Deep Idle [CDNP] : due to smc.sysState.Wake(0x70070000) wifibt SMC.OutboxNotEmpty/ Using BATT (Charge:100%) 45 secs
            2026-11-30 14:19:19 -0500 Sleep                Entering Sleep state due to 'Maintenance Sleep':TCPKeepAlive=active Using Batt (Charge:100%) 26 secs
            2026-11-30 14:19:20 -0500 Wake Requests        [process=mDNSResponder request=Maintenance deltaSecs=7199 wakeAt=2026-11-30 16:19:19 info="upkeep wake"] [*process=dasd request=SleepService deltaSecs=973 wakeAt=2026-11-30 14:35:33 info="com.apple.dasd:501:com.apple.intelligenceflow.toolbox.update.fastpass"] [process=powerd request=TCPKATurnOff deltaSecs=314936 wakeAt=2026-12-04 05:48:16] [process=powerd request=CSPNEvaluation deltaSecs=5331 wakeAt=2026-11-30 15:48:11] [process=powerd request=UserWake deltaSecs=1670 wakeAt=2026-11-30 14:47:10 info="com.apple.alarm.user-invisible-com.apple.acmd.alarm,549"]
            2026-11-30 14:19:45 -0500 DarkWake             DarkWake from Deep Idle [CDNP] : due to smc.sysState.Wake(0x70070000) wifibt SMC.OutboxNotEmpty/ Using BATT (Charge:100%) 10 secs
            2026-11-30 14:19:55 -0500 Wake                 DarkWake to FullWake from Deep Idle [CDNVA] : due to HID Activity Using BATT (Charge:100%)
    """.trimIndent()

    /** The same lines as `pmset` writes them, the type column ended by a tab. */
    private val realTab = log.lines().joinToString("\n") {
        it.replaceFirst(Regex("""^(.{25} \S+(?: \S+)?) {2,}"""), "$1\t")
    }

    /** Epoch milliseconds for a time on 2026-11-30 at -0500, parsed as ISO rather than as pmset's. */
    private fun at(hms: String): Long = java.time.OffsetDateTime.parse("2026-11-30T$hms-05:00").toInstant().toEpochMilli()

    private fun slept(text: String, from: String, to: String) = TimeoutShape.hostSleep(text.lineSequence(), at(from), at(to))

    private val identityEnd = at("14:19:47")
    private val identityStart = identityEnd - 1_007

    private val cases: List<Triple<String, Any?, Any?>> get() = listOf(
        Triple("the #3888 run, 13:41:43–14:29:48", slept(log, "13:41:43", "14:29:48"), TimeoutShape.HostSleep(1_502_000, 9)),
        Triple("the realTab rig put a tab on every line", realTab.count { it == '\t' }, log.lines().size),
        Triple("the #3888 run with real tabs", slept(realTab, "13:41:43", "14:29:48"), TimeoutShape.HostSleep(1_502_000, 9)),
        Triple("before the lid closed, 13:41:43–13:47:10", slept(log, "13:41:43", "13:47:10"), null),
        Triple("wholly inside one sleep, 14:05:00–14:10:00", slept(log, "14:05:00", "14:10:00"), TimeoutShape.HostSleep(300_000, 1)),
        Triple("wholly inside a dark wake, 14:15:00–14:17:00", slept(log, "14:15:00", "14:17:00"), null),
        Triple("a Sleep line entering DarkWake is awake, 13:47:11–13:47:16", slept(log, "13:47:11", "13:47:16"), null),
        Triple(
            "a sleep still open at the end of the log is clipped at the window's end",
            slept(log.lines().takeWhile { !it.startsWith("2026-11-30 14:19:45") }.joinToString("\n"), "14:19:00", "14:19:30"),
            TimeoutShape.HostSleep(11_000, 1),
        ),
        Triple(
            "a recorded 1.007 s that began after the wake, widened by its 30 s ceiling",
            TimeoutShape.hostSleep(log.lineSequence(), TimeoutShape.budgetStart(identityStart, identityEnd, 30_000.0), identityEnd),
            TimeoutShape.HostSleep(26_000, 1),
        ),
        Triple(
            "the same recorded 1.007 s, not widened",
            TimeoutShape.hostSleep(log.lineSequence(), identityStart, identityEnd),
            null,
        ),
        Triple("budgetStart keeps a recorded start already earlier than end - ceiling", TimeoutShape.budgetStart(0, 383_100, 60_000.0), 0L),
        Triple("budgetStart without a ceiling", TimeoutShape.budgetStart(5, 10, null), 5L),
        Triple("text that is not a pmset log", TimeoutShape.hostSleep("BUILD FAILED in 48m 5s".lineSequence(), 0, Long.MAX_VALUE), null),
        Triple(
            "the note for the #3888 run",
            TimeoutShape.sleepNote(TimeoutShape.HostSleep(1_502_000, 9)),
            "    host slept 25m 2s during this test (pmset, 9 spells): wall-clock budgets are not meaningful here",
        ),
        Triple(
            "the note for one spell over an hour",
            TimeoutShape.sleepNote(TimeoutShape.HostSleep(3_723_000, 1)),
            "    host slept 1h 2m 3s during this test (pmset): wall-clock budgets are not meaningful here",
        ),
    )

    fun failures(): List<String> = cases.mapNotNull { (name, actual, expected) ->
        if (actual == expected) null else "$name — expected $expected, got $actual"
    }

    val arms: Int get() = cases.size
}

val verifyTimeoutShapeHostSleep by tasks.registering {
    group = "verification"
    description = "Replays the 2026-11-30 pmset log through the timeout reporter's host-sleep note (#3901)."
    // No inputs: the fixture and the code under test are both this script, which Gradle already folds
    // into the task's implementation hash. The stamp is what lets it be UP-TO-DATE (see "Guard plumbing").
    val stamp = layout.buildDirectory.file("verification/verify-timeout-shape-host-sleep.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    doLast {
        val failures = TimeoutShapeControls.failures()
        if (failures.isNotEmpty()) {
            error(
                "The timeout reporter's host-sleep note does not agree with its positive control (#3901), " +
                    "so a host that slept would read as a slow box or a wedge again:\n  " +
                    failures.joinToString("\n  "),
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("positive control agreed on all ${TimeoutShapeControls.arms} arms\n")
    }
}

// ─── Guard plumbing ─────────────────────────────────────────────────────────────────────────
//
// Every guard below is a `check`-wired verification task, and every one of them carries a stamp
// file as its single output. A stamp may record measurements; its EXISTENCE is what lets
// Gradle do up-to-date checking at all — a task with inputs but no outputs has no basis for it
// and re-runs on every single build (#1827). Do not delete a stamp as dead weight: without it the
// guard silently becomes the reason someone deletes the guard.
//
// A stamp is only safe if the declared inputs are HONEST — a guard that caches a stale success has
// stopped guarding, which is strictly worse than one that re-runs needlessly. So each `forbid*`
// guard declares the exact Kotlin FILES it reads (not merely the directories that contain them)
// via the helper below, and then walks that same lazily-resolved set in `doLast`. Declared input
// and scanned set are the same object, so they cannot drift apart, and a newly-added violating
// file always invalidates the cached success.
//
// `verifyDocCitations` is the ONE exception and does not use the helper: it reads `.md` as well as
// `.kt`, so it declares its doc and source roots as whole DIRECTORIES (`inputs.dir` per root,
// which over-declares — more re-runs, never fewer). What keeps that honest is not the input
// declaration but its in-task `inputRoots` check, which fails loudly on a citation pointing
// outside every declared root rather than letting it be silently exempt from invalidation. Its
// third scanned surface — every `<module>/module.md` — is declared as FILES, via the shared
// `moduleDocFiles()` provider below, and does follow the helper discipline: declared input and
// walked set are the same object.
//
// One more thing the cache key depends on that is easy to move by accident: the ALLOWLISTS in
// `forbidPortProbeRebind` / `forbidUnboundedSwatchDelivery` are covered only because they are
// literals in this script, and so are folded into the task-action implementation hash. Editing one
// re-runs the guard. Moving an allowlist to `gradle.properties`, a resource file, or any other
// external source would silently drop it out of the key and reintroduce exactly the stale-green
// class these stamps were made safe against — if you externalise one, declare it as an input too.
//
// TAKING A MUTATION RECEIPT ON A GUARD WHOSE INPUT IS THE MODULE SET (#2272). Several guards here
// take the subproject set as an input — `verifyModuleTable` and `forbidSourcelessKmpTarget` among
// them — and the obvious receipt is "add a module to `settings.gradle.kts`, watch it go red". It does go
// red. It reds on something else, and the red NAMES YOUR PROBE, which is what makes it so easy to
// tick off. Two things pre-empt the guard, in this order: Gradle refuses to configure a project
// whose directory does not exist, and then `kuilt-bom/build.gradle.kts`'s completeness check fails
// at CONFIGURATION time, before any task runs at all.
//
// The shape that works is a flag, not an edit:
//
//     ./gradlew <theGuardUnderTest> -PguardProbeModule=:kuilt-zzz-probe
//
// `settings.gradle.kts` includes that path against a directory under `build/` and `kuilt-bom`
// accounts for it, so configuration succeeds and the guard under test is the only thing left that
// can fail. Nothing tracked is edited, so there is nothing to revert — which also retires the
// follow-on trap of the hand-edited version, where a `deliberatelyUnpublished` entry that outlives
// the probe trips `staleExclusions` on the NEXT run, a second red about a second unrelated thing.
// For a guard that needs the probe to CARRY something — a source scan wants Kotlin files under
// `src/` — write it into `build/guard-probe/src/`, which is gitignored for the same reason the
// probe directory is.
//
// SCOPE THE INVOCATION to the guard under test. Task-level guards never pre-empt one another, but
// they do all report: a probe module reds `verifyModuleTable` (it has no AGENTS.md row) whatever
// else you were proving, so `./gradlew build` hands back two reds of which one is noise.
//
// The complementary receipt needs no probe at all — REMOVE an `include`. Nothing pre-empts a module
// going away, and it exercises the same input property from the other side.
//
// DISTRUST THE GREEN AT LEAST AS HARD AS THE RED. Everything above is about a red that names the
// wrong thing, which at least makes you look. The worse verdict this probe can hand you is a GREEN,
// and it has: the probe path used to be a caller-chosen string, and `-PguardProbeModule=:zzz-probe`
// returned BUILD SUCCESSFUL from `verifyModuleTable` — because that guard filters on `:kuilt-`, so
// the probe was included, exempted, and INVISIBLE, on a cache key identical to the no-probe run.
// A receipt-shaped nothing. That is why the path is now a reserved literal rather than a shape
// (see `settings.gradle.kts`), and it generalises past this one flag: a FREE KNOB ON A FIXTURE
// DRIFTS TO THE ONE SETTING WHERE THE PROPERTY CANNOT FAIL. Before recording a 🟢, name what would
// have had to be true for it to be a 🔴, and confirm the task actually EXECUTED — `UP-TO-DATE` or
// `FROM-CACHE` on a mutation run is not a verdict, it is the previous verdict replayed. Re-take
// control arms with `--rerun-tasks` and demand the word EXECUTED, not merely the absence of
// `FROM-CACHE`: `--no-build-cache` suppresses only the cache and leaves the stamp-based
// `UP-TO-DATE` check fully in force, which is the mode a receipt-taker actually hits, because they
// re-run in a warm worktree. Measured here — two `--no-build-cache` runs in a row report
// `2 up-to-date`; `--rerun-tasks` reports `2 executed`. (Add `--no-build-cache` on top if a task
// still says `FROM-CACHE`; the local cache is shared across worktrees.)
//
// WHY THE BOM CHECK IS NOT JUST MOVED TO A TASK, since that is the reflex on reading the above:
// `publish` does not run `check`. A task-wired completeness check would let a module that forgot
// `kuilt.publish` be absent from a PUBLISHED BOM's constraints with nothing failing — the exact
// drift #1044 exists to end, traded away to make a rare receipt cheaper. WHAT NONE OF THIS COVERS,
// stated rather than implied: a NEW configuration-time failure added anywhere in the build would
// pre-empt the probe again, and the only thing that detects that is reading the red you got.
//
// ANCHOR EVERY CATALOG/TOML KEY LOOKUP WITH `(?m)^\s*` — mandatory for any future scanner, not a
// style preference. A key regex is a *line* lookup, and unanchored it matches as a SUBSTRING, so a
// neighbour alias ENDING in the scanned one (`legacy-android-gradlePlugin`) satisfies it and `find`
// takes the leftmost hit.
//
// BE PRECISE ABOUT WHAT THAT COSTS, because every scanner below was written and reviewed under a
// wrong severity claim (#2701, #2702: "a false GREEN"), and a decoy measurement reds. What
// each scanner returns feeds ONLY its own confirmation comparison and the text of the messages —
// never the verdict, which is computed from the `libs.versions.*` accessor and the resolved probe.
// So the substring hit's real cost is a MISLEADING RED: the guard fails naming the cause its error
// text names (a plugin adopted under a new alias), when the cause is a neighbour alias, and sends
// the reader at the wrong fix. The silent case is narrower — a neighbour that happens to agree with
// the accessor exactly makes the confirmation VACUOUS, which matters only when the real entry has
// also moved, i.e. in exactly the drift the confirmation exists to catch. Both are worth the anchor;
// neither is the false green three separate write-ups asserted. Trace a value to its USE before
// writing down what its being wrong would do.
//
// `KotlinCatalogScanner` is the reference shape (#2700); copy it. The same applies to the
// `version.ref` → `[versions]` resolution, which both already anchor. Where a real parser
// exists, prefer it outright — `forbidCleanGateMeasurementSkew` reads `gradle.properties` through
// `java.util.Properties` and so has no substring exposure at all.
fun kotlinSourcesIn(roots: List<java.io.File>, pattern: String = "**/*.kt"): FileTree =
    files(roots).asFileTree.matching { include(pattern) }

// The same, for a guard whose scope needs more than one Ant pattern. `forbidProductionDispatcherInTests`
// wants every TEST source set, and that is two shapes, not one: the KMP layout's `src/<target>Test/` and
// the plain-JVM layout's `src/test/` (`:kuilt-scale`, `:demo-cli`, `:examples`). A single pattern can
// express either, and the one that expresses the KMP shape silently drops three modules.
fun kotlinSourcesIn(roots: List<java.io.File>, patterns: List<String>): FileTree =
    files(roots).asFileTree.matching { include(patterns) }

// Every subproject's `module.md`: the Dokka per-module doc surface, and a doc root in its own right.
//
// It is the FIRST page a reader meets a module through, it is where both of the things this build
// script checks in prose meet — `<!-- verbatim from … -->` citations, and `@sample` tags, which are
// REJECTED here because Dokka renders them literally in a module doc (#2206) — and it lives under
// neither `docs/` nor `Writerside/`. `verifySampleLinks` (#2259) had to reach for it on day one; `verifyDocCitations` did not, and so spent its whole life unable to see a citation written
// there (#2256). One provider, two guards: the set of files they cover is now the same object, and
// a reader can see at a glance that it is.
//
// A lazily-resolved `fileTree` rather than a `listOf(File)` filtered by `isFile`, and the reason is
// COST, not correctness — the tempting correctness argument is false and was checked before being
// written here. Gradle 9.4.1 records a configuration-time `isFile` probe as a configuration-cache
// filesystem input, so the filtered-list version does NOT go stale: creating a `module.md` prints
// `configuration cache cannot be reused because the file system entry '…/module.md' has been
// created`, reconfigures, and catches the citation. What it costs to get there is a full task-graph
// recalculation for the whole build; this version touches no filesystem at configuration time, so
// the same edit is an ordinary input change — `Configuration cache entry reused`, one task re-runs.
//
// The patterns are derived from the subproject list rather than globbed as `*/module.md`, so a
// module nested a level down (`demo/web` is `:demo-web`) is covered the moment it grows one.
// Adding a module edits `settings.gradle.kts`, which re-runs configuration, so the derivation
// cannot go stale either. One consequence to know about: `:spike` is a subproject only under
// `-PincludeSpike`, which CI does not pass, so a `spike/module.md` would not be in this set on the
// required gate. `verifyDocCitations`' unscanned-citation check is what keeps that from being a
// silent hole — it fails loudly on a citation in any `.md` this set does not reach.
fun moduleDocFiles(): FileTree {
    val patterns = subprojects.map {
        "${it.projectDir.relativeTo(rootDir).invariantSeparatorsPath}/module.md"
    }
    return fileTree(rootDir) { include(patterns) }
}

// Shared lexical scanner for the guards that must distinguish CODE from prose.
//
// Replace every comment, string and char literal with equivalent blank space, preserving newlines
// (hence line numbers) so a brace or an identifier in prose or in a literal cannot be mistaken for
// the real thing — the hazard #1799's citation checker hit. Block comments nest, as they do in
// Kotlin. `forbidRunCatchingCancellableUnderNonCancellable` (#1803) needs it so a `{` in a string
// cannot fool its brace walk; `forbidBareRunCatching` (#1329) needs it because `runCatching`
// appears in PROSE in several scanned files, including a `[runCatching]` KDoc link inside
// `RunCatchingCancellable.kt` itself.
//
// The `$`-template handling (re-entering code mode inside a hole) is what keeps it sound, and it
// exists because both failure directions were observed: `"A${f(x = "{")}B"` used to emit a stray
// `{` and flag correct code (a false POSITIVE, which on a `check`-wired guard blocks a correct PR),
// and its dual (`"}"`) used to hide a real violation. Both are fixed. If you touch this, re-verify
// BOTH directions with a mutation receipt on EVERY guard that calls it — only one direction is loud.
//
// Declared as an `object` rather than a top-level `fun` deliberately: the callers invoke it from
// inside `doLast`, and a script-level function reference there would capture the `Build_gradle`
// script instance, which the configuration cache (on in `gradle.properties`) cannot serialize.
// Object member access compiles to a static reference and captures nothing.
object KotlinCodeScanner {
    fun stripNonCode(text: String): String {
        val out = StringBuilder(text.length)
        // Frame kinds: 0 = outermost code, 1 = template code (a string-template hole), 2 = string,
        // 3 = raw string.
        val kinds = ArrayList<Int>().apply { add(0) }
        val depths = ArrayList<Int>().apply { add(0) }
        fun push(kind: Int, depth: Int) { kinds.add(kind); depths.add(depth) }
        fun pop() { kinds.removeAt(kinds.size - 1); depths.removeAt(depths.size - 1) }
        var i = 0
        var blockDepth = 0
        while (i < text.length) {
            val kind = kinds[kinds.size - 1]
            val c = text[i]
            val next = if (i + 1 < text.length) text[i + 1] else ' '
            if (kind >= 2) { // inside a string literal
                when {
                    kind == 3 && text.startsWith("\"\"\"", i) -> { pop(); i += 3 }
                    kind == 2 && c == '\\' -> i += 2
                    kind == 2 && c == '"' -> { pop(); i++ }
                    c == '$' && next == '{' -> { push(1, 1); i += 2 }
                    c == '\n' -> {
                        out.append('\n')
                        if (kind == 2) pop() // malformed single-line string; recover, don't run away
                        i++
                    }
                    else -> i++
                }
                continue
            }
            when {
                blockDepth > 0 -> when {
                    c == '/' && next == '*' -> { blockDepth++; i += 2 }
                    c == '*' && next == '/' -> { blockDepth--; i += 2 }
                    else -> { if (c == '\n') out.append('\n'); i++ }
                }
                c == '/' && next == '*' -> { blockDepth = 1; i += 2 }
                c == '/' && next == '/' -> while (i < text.length && text[i] != '\n') i++
                text.startsWith("\"\"\"", i) -> { push(3, 0); i += 3 }
                c == '"' -> { push(2, 0); i++ }
                c == '\'' -> { // char literal: no templates, bounded to its line
                    i++
                    while (i < text.length && text[i] != '\'' && text[i] != '\n') {
                        if (text[i] == '\\') i++
                        i++
                    }
                    if (i < text.length && text[i] == '\'') i++
                }
                c == '{' -> {
                    if (kind == 1) depths[depths.size - 1] = depths[depths.size - 1] + 1
                    out.append('{'); i++
                }
                c == '}' -> {
                    if (kind == 1 && depths[depths.size - 1] - 1 == 0) {
                        pop(); i++ // the template's own closer; its opener was not emitted either
                    } else {
                        if (kind == 1) depths[depths.size - 1] = depths[depths.size - 1] - 1
                        out.append('}'); i++
                    }
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }
}

// The INVERSE projection of `KotlinCodeScanner.stripNonCode`, for the one guard that has to read
// PROSE rather than code: `verifySampleLinks` (#2259), whose subject — a `@sample` tag — lives only
// inside KDoc. Everything OUTSIDE a `/** … */` block is blanked to spaces with newlines preserved,
// so line N of the result is line N of the source carrying just its KDoc text.
//
// Plain `//` and non-doc `/* */` comments are blanked too, and that is a rule rather than an
// oversight: Dokka reads KDoc only, so a `@sample` written in an ordinary comment is inert, and
// reporting it would be a false alarm on a line that documents nothing.
//
// String and char literals are tracked for the same reason the sibling scanner tracks them — a
// `"/**"` inside a literal must not open a comment — and an escape at end-of-line consumes only the
// backslash, so a line number can never be swallowed. `object` for the same configuration-cache
// reason as its sibling; see that scanner's note.
object KdocScanner {
    fun kdocOnly(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var depth = 0 // block-comment nesting depth; 0 = not inside one
        var isKdoc = false // the outermost open block comment began with `/**`
        var inRaw = false
        var inStr = false
        var inChar = false
        fun blank(n: Int) { repeat(n) { out.append(' ') } }
        // An escape sequence: blank the backslash, then its escapee unless that is the newline
        // (which must reach the output, or every later line number shifts by one).
        fun escape() {
            blank(1)
            i++
            if (i < text.length && text[i] != '\n') { blank(1); i++ }
        }
        while (i < text.length) {
            val c = text[i]
            val next = if (i + 1 < text.length) text[i + 1] else ' '
            if (c == '\n') {
                out.append('\n')
                inStr = false // a malformed single-line string; recover, don't run away
                inChar = false
                i++
                continue
            }
            when {
                inRaw ->
                    if (text.startsWith("\"\"\"", i)) { inRaw = false; blank(3); i += 3 } else { blank(1); i++ }
                inStr -> if (c == '\\') escape() else { if (c == '"') inStr = false; blank(1); i++ }
                inChar -> if (c == '\\') escape() else { if (c == '\'') inChar = false; blank(1); i++ }
                depth > 0 -> when {
                    c == '/' && next == '*' -> { depth++; if (isKdoc) out.append("/*") else blank(2); i += 2 }
                    c == '*' && next == '/' -> {
                        depth--
                        if (isKdoc) out.append("*/") else blank(2)
                        if (depth == 0) isKdoc = false
                        i += 2
                    }
                    else -> { if (isKdoc) out.append(c) else blank(1); i++ }
                }
                // `/**` opens KDoc — but `/**/` is merely an empty block comment, not a doc one.
                c == '/' && next == '*' -> {
                    depth = 1
                    isKdoc = text.getOrNull(i + 2) == '*' && text.getOrNull(i + 3) != '/'
                    if (isKdoc) { out.append("/**"); i += 3 } else { blank(2); i += 2 }
                }
                c == '/' && next == '/' -> while (i < text.length && text[i] != '\n') { blank(1); i++ }
                text.startsWith("\"\"\"", i) -> { inRaw = true; blank(3); i += 3 }
                c == '"' -> { inStr = true; blank(1); i++ }
                c == '\'' -> { inChar = true; blank(1); i++ }
                else -> { blank(1); i++ }
            }
        }
        return out.toString()
    }
}

// Locates `runTest(…)` calls whose `timeout =` argument is a BARE DURATION LITERAL, for
// `forbidTightRunTestTimeout` below. Same `object` rationale as `KotlinCodeScanner`: the caller
// invokes it from inside `doLast`, where a script-level function reference would capture the
// unserializable `Build_gradle` instance.
//
// The argument list is walked with a PAREN COUNTER, not a regex. `runTest\([^)]*timeout` looks
// right and is wrong: `[^)]*` cannot cross the `)` in `runTest(StandardTestDispatcher(), …)`, so it
// misses the idiomatic form — which is ~all of them. Measuring the population that way undercounted
// it 5×. Depth tracking also keeps a nested `timeout =` (an argument of an argument) from being
// read as `runTest`'s own.
//
// "Bare literal" is decided by asking whether the value expression contains a DIGIT, not by
// matching `5.seconds`. That is the whole point: a rule keyed to the number 5 is satisfied by 4.
// A named constant contains no digit and passes; `5.seconds`, `4.seconds` and `2 * SOMETHING` do
// not. Known edge, stated rather than fixed: a POSITIONAL timeout (`runTest(dispatcher, 5.seconds)`)
// is not detected — `runTest`'s parameter order makes it unwritable by accident, and zero sites in
// the tree use it.
object RunTestTimeoutScanner {
    private val call = Regex("""(?<![A-Za-z0-9_])runTest\s*\(""")
    private val named = Regex("""(?<![A-Za-z0-9_])timeout\s*=""")
    private val digit = Regex("""[0-9]""")

    /** 1-based line numbers, in source order, of every violating call in already-stripped [code]. */
    fun violations(code: String): List<Int> {
        val out = mutableListOf<Int>()
        for (m in call.findAll(code)) {
            val open = m.range.last // index of the '('
            var i = open + 1
            var depth = 1
            while (i < code.length && depth > 0) {
                when (code[i]) {
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> depth--
                }
                i++
            }
            if (depth != 0) continue // unbalanced: malformed source, leave it to the compiler
            if (hasLiteralTimeout(code.substring(open + 1, i - 1))) {
                out += code.take(m.range.first).count { it == '\n' } + 1
            }
        }
        return out
    }

    private fun hasLiteralTimeout(args: String): Boolean =
        splitTopLevel(args).any { arg ->
            val name = named.find(arg) ?: return@any false
            depthAt(arg, name.range.first) == 0 && digit.containsMatchIn(arg.substring(name.range.last + 1))
        }

    private fun splitTopLevel(args: String): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        var depth = 0
        args.forEachIndexed { idx, c ->
            when (c) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) { parts += args.substring(start, idx); start = idx + 1 }
            }
        }
        parts += args.substring(start)
        return parts
    }

    private fun depthAt(text: String, index: Int): Int {
        var depth = 0
        for (k in 0 until index) {
            when (text[k]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
            }
        }
        return depth
    }
}

// Locates the WRAPPER shape `RunTestTimeoutScanner` is structurally blind to (#1739): a function
// that feeds `runTest`'s own timeout from one of its PARAMETERS, whose DEFAULT is a bare duration
// literal. There is no literal at the `runTest(` call site — it reads `timeout = timeout` — so the
// call-site scanner cannot flag it and cannot vouch for it either. One such wrapper silently applies
// its ceiling to every call site that takes the default, which is normally all of them.
//
// The anchor that keeps this from firing on the many legitimate APIs that take a timeout
// (`HeartbeatConfig(timeout = …)`, `awaitCommit(within = 2.seconds)`, `assertAborts…(timeout =
// 5.seconds)` — a VIRTUAL `withTimeout` bound, which is the thing #1739 wants) is that the parameter
// must belong to a declaration that itself calls `runTest(`. Nothing but a `runTest` wrapper does.
//
// Ownership is resolved by taking the NEAREST PRECEDING `fun` keyword rather than by computing a
// declaration's extent: all four in-tree wrappers are expression-bodied (`): TestResult = runTest(`),
// for which no brace walk gives an extent at all. A plain `@Test fun t() = runTest(timeout = X)`
// resolves to `t`, which has no parameters, so it contributes nothing.
//
// Two rules, unioned, both keyed to "the default CONTAINS A DIGIT" for the same reason the sibling
// scanner is — a rule naming `5.seconds` is satisfied by `4.seconds`, and every sanctioned constant
// (`TEST_WEDGE_BACKSTOP`, `RAFT_SIM_WEDGE_BACKSTOP`, `WARP_SIM_WEDGE_BACKSTOP`) is digit-free:
//   (a) FORWARDING — a parameter whose name appears inside the `runTest(` call's own top-level
//       `timeout =` argument. Name-agnostic on purpose: `fun sim(wedge: Duration = 5.seconds) =
//       runTest(timeout = wedge)` is the same defect, and a rule keyed to the NAME `timeout` would be
//       evaded by renaming exactly as a rule keyed to `5` is evaded by writing `4`.
//   (b) NAME — a parameter called `timeout` in a `runTest`-calling declaration, which catches the
//       POSITIONAL forward (`runTest(dispatcher, timeout)`) that (a) cannot see because there is no
//       `timeout =` argument to read.
// Locates a cancellation RETHROW placed directly around a `withTimeout` bound, for
// `forbidCancellationRethrowAroundBound` below (#2292). Same `object` rationale as the sibling
// scanners: it is invoked from inside `doLast`, where a script-level function reference would
// capture the unserializable `Build_gradle` instance.
//
// THE DEFECT. `TimeoutCancellationException` **is a** `CancellationException`. So a
// `catch (e: CancellationException) { throw e }` sitting above a `withTimeout` intercepts the bound's
// OWN expiry — the one condition the handler beneath it was written for — and the handler becomes
// dead code. `runCatchingCancellable { withTimeout(…) }` is the same defect spelled with the helper:
// it rethrows on exactly the outcome its `getOrElse`/`onFailure` names. Both shapes shipped here.
//
// THREE RULES, and what CLEARS each.
//   A. A `try` whose block contains a bare `withTimeout(`, followed by a `catch` naming
//      `CancellationException` whose body throws. Cleared by exactly one thing: an EARLIER `catch`
//      naming `TimeoutCancellationException`, which takes the bound's own expiry before the rethrow
//      can. That clearance only keeps a site from being reported twice: rule C refuses the earlier
//      clause itself, so no production site clears rule A this way any more (#4406).
//      An `ensureActive()` in the catch body is deliberately NOT a clearance, though the tempting
//      symmetry with the sibling guard says it should be: `catch (e: CancellationException) {
//      ensureActive(); throw e }` is still the whole defect — when the exception is the minted
//      timeout, `ensureActive` falls through and the `throw e` rethrows it anyway. Honouring it
//      would clear a defective shape silently. The cost is the converse: a correct
//      `ensureActive(); throw Converted(e)` is flagged. Zero in-tree sites have it, and a false
//      positive here is loud and cleared in one line by writing `catch (e: Throwable)` — the
//      trade `forbidBareRunCatching` makes for the same reason.
//   B. `runCatchingCancellable {` whose block contains a bare `withTimeout(`. Nothing clears it —
//      the helper rethrows unconditionally. Convert to `withTimeoutOrNull` plus an explicit throw.
//   C. Any `catch` naming `TimeoutCancellationException` (#4393), whether or not a `withTimeout` is
//      in sight. The type does not say WHOSE bound expired. A caller's own shorter `withTimeout`
//      arrives as the same type, and so does a `withTimeout` inside the block, so the clause reports
//      either as its own. `NwLoom.weave` told a caller who gave up at 10 s that no peer was reached
//      "within 30s", and four published test helpers did the like. NOTHING clears it (#4406). An
//      `ensureActive()` in the clause was accepted until then, and it answers only the first case: it
//      throws when the CALLER cancelled this job, and falls through on a timeout from inside the block,
//      because that one leaves this job active. `runConcurrencyStress { withTimeout(50.ms) { … } }`
//      reported the body's 50 ms timeout as "HUNG past cap". The remedy is `withTimeoutOrNull`, which
//      answers `null` only for its own expiry and leaves nothing to catch. Mind a block that can
//      itself return `null`: bound its type `T : Any`, or wrap the result, so the two stay apart.
// `withTimeoutOrNull` is not matched by either rule and needs no exemption: `\bwithTimeout\s*[({]`
// requires a `(` or `{` immediately after the name, which `withTimeoutOrNull(` does not supply.
// That is load-bearing — a sweep that treated the two alike would false-positive on ~all of them.
object CancellationRethrowAroundBoundScanner {
    private val tryBlock = Regex("""(?<![A-Za-z0-9_])try\s*\{""")
    private val helper = Regex("""(?<![A-Za-z0-9_])runCatchingCancellable\s*\{""")
    private val clause = Regex("""^\s*(catch\s*\([^)]*\)\s*\{|finally\s*\{)""")
    private val bound = Regex("""(?<![A-Za-z0-9_])withTimeout\s*[({]""")
    private val timeoutClause = Regex("""(?<![A-Za-z0-9_])catch\s*\([^)]*\bTimeoutCancellationException\s*\)\s*\{""")

    /** One offending site: where the guard is written, and which rule it broke. */
    data class Violation(val line: Int, val rule: String, val detail: String)

    /** In source order, over already-stripped [code]. */
    fun violations(code: String): List<Violation> {
        val out = mutableListOf<Violation>()
        for (m in tryBlock.findAll(code)) {
            val open = code.indexOf('{', m.range.first)
            val end = closingBrace(code, open) ?: continue
            if (!bound.containsMatchIn(code.substring(open, end))) continue
            var pos = end
            var timeoutHandled = false
            while (true) {
                val next = clause.find(code.substring(pos)) ?: break
                val start = pos + next.range.first
                val brace = code.indexOf('{', start)
                val close = closingBrace(code, brace) ?: break
                val header = code.substring(start, brace)
                val body = code.substring(brace, close)
                when {
                    header.contains("TimeoutCancellationException") -> timeoutHandled = true
                    header.contains("CancellationException") && !timeoutHandled &&
                        body.contains("throw") ->
                        out += Violation(
                            lineOf(code, start),
                            "A",
                            "catch (…: CancellationException) { throw } directly over a `withTimeout`",
                        )
                }
                pos = close
            }
        }
        for (m in helper.findAll(code)) {
            val open = code.indexOf('{', m.range.first)
            val end = closingBrace(code, open) ?: continue
            if (bound.containsMatchIn(code.substring(open, end))) {
                out += Violation(lineOf(code, m.range.first), "B", "runCatchingCancellable { … withTimeout(…) … }")
            }
        }
        for (m in timeoutClause.findAll(code)) {
            out += Violation(lineOf(code, m.range.first), "C", "catch (…: TimeoutCancellationException)")
        }
        return out.sortedBy { it.line }
    }

    // The positive control, run on every execution. Each arm: a source, and the rules it must break.
    private val cases: List<Triple<String, String, List<String>>> = listOf(
        Triple(
            "A: a rethrow over a bound",
            "try { withTimeout(t) { f() } } catch (e: CancellationException) { throw e } catch (e: Throwable) { g() }",
            listOf("A"),
        ),
        Triple("B: the helper over a bound", "runCatchingCancellable { withTimeout(t) { f() } }", listOf("B")),
        Triple(
            "C: a bound's expiry caught by type",
            "try { withTimeout(t) { f() } } catch (_: TimeoutCancellationException) { throw Unreachable() }",
            listOf("C"),
        ),
        Triple(
            "C: a callee's expiry caught by type, fully qualified",
            "try { pull() } catch (e: kotlinx.coroutines.TimeoutCancellationException) { report(e) }",
            listOf("C"),
        ),
        Triple(
            "C, not A: the expiry clause sits above a rethrow",
            "try { withTimeout(t) { f() } } catch (e: TimeoutCancellationException) { g() } " +
                "catch (e: CancellationException) { throw e }",
            listOf("C"),
        ),
        Triple(
            "an `ensureActive()` after the clause does not clear it",
            "try { withTimeout(t) { f() } } catch (e: TimeoutCancellationException) { g() }\nensureActive()",
            listOf("C"),
        ),
        Triple(
            "an `ensureActive()` in the clause does not clear it: a timeout from inside the block passes it (#4406)",
            "try { withTimeout(t) { f() } } catch (e: TimeoutCancellationException) { " +
                "currentCoroutineContext().ensureActive(); g() } catch (e: CancellationException) { throw e }",
            listOf("C"),
        ),
        Triple(
            "a broad catch that asks",
            "try { withTimeout(t) { f() } } catch (e: Throwable) { currentCoroutineContext().ensureActive(); g() }",
            emptyList(),
        ),
        Triple("withTimeoutOrNull", "withTimeoutOrNull(t) { f() } ?: throw Unreachable()", emptyList()),
        Triple("prose naming the clause", "// catch (e: TimeoutCancellationException) { g() }\nval n = 1", emptyList()),
    )

    fun selfTestFailures(): List<String> = cases.mapNotNull { (name, source, expected) ->
        val actual = violations(KotlinCodeScanner.stripNonCode(source)).map { it.rule }
        if (actual == expected) null else "$name — expected $expected, got $actual"
    }

    val arms: Int get() = cases.size

    /** Index just PAST the `}` matching the `{` at [open], or null if unbalanced. */
    private fun closingBrace(code: String, open: Int): Int? {
        if (open < 0 || open >= code.length || code[open] != '{') return null
        var depth = 0
        var i = open
        while (i < code.length) {
            if (code[i] == '{') depth++ else if (code[i] == '}') depth--
            if (depth == 0) return i + 1
            i++
        }
        return null
    }

    private fun lineOf(code: String, index: Int): Int = code.take(index).count { it == '\n' } + 1
}

object RunTestWrapperTimeoutScanner {
    private val call = Regex("""(?<![A-Za-z0-9_])runTest\s*\(""")
    private val funKeyword = Regex("""(?<![A-Za-z0-9_])fun(?![A-Za-z0-9_])""")
    private val named = Regex("""(?<![A-Za-z0-9_])timeout\s*=""")
    private val digit = Regex("""[0-9]""")
    private val ident = Regex("""[A-Za-z_][A-Za-z0-9_]*""")

    /** One offending wrapper parameter: where it is declared, what it is called, what it defaults to. */
    data class Violation(val line: Int, val parameter: String, val default: String)

    private data class Param(val name: String, val default: String, val offset: Int)

    /** In source order, deduplicated by declaration site, over already-stripped [code]. */
    fun violations(code: String): List<Violation> {
        val funs = funKeyword.findAll(code).map { it.range.first }.toList()
        val out = linkedMapOf<Int, Violation>()
        for (m in call.findAll(code)) {
            val owner = funs.lastOrNull { it < m.range.first } ?: continue
            val literalDefaults = parameters(code, owner).filter { digit.containsMatchIn(it.default) }
            if (literalDefaults.isEmpty()) continue
            val close = matchingBracket(code, m.range.last) ?: continue
            val timeoutArg = timeoutArgument(code.substring(m.range.last + 1, close))
            val mentioned = timeoutArg?.let { arg -> ident.findAll(arg).map { it.value }.toSet() }.orEmpty()
            literalDefaults
                .filter { it.name in mentioned || it.name == "timeout" }
                .forEach { p ->
                    out[p.offset] = Violation(
                        line = code.take(p.offset).count { it == '\n' } + 1,
                        parameter = p.name,
                        default = p.default,
                    )
                }
        }
        return out.values.sortedBy { it.line }
    }

    /** The top-level `timeout = …` argument's value expression, or `null` if the call has none. */
    private fun timeoutArgument(args: String): String? =
        topLevelParts(args, 0, args.length)
            .map { args.substring(it.first, it.last + 1) }
            .firstNotNullOfOrNull { arg ->
                named.find(arg)?.takeIf { depthOf(arg, it.range.first) == 0 }?.let { arg.substring(it.range.last + 1) }
            }

    /** Parameters of the declaration whose `fun` keyword starts at [funStart], defaults included. */
    private fun parameters(code: String, funStart: Int): List<Param> {
        var i = funStart + "fun".length
        while (i < code.length && code[i] != '(') {
            if (code[i] == '{' || code[i] == '}' || code[i] == ';') return emptyList()
            i++
        }
        val close = matchingBracket(code, i) ?: return emptyList()
        return topLevelParts(code, i + 1, close).mapNotNull { param(code, it) }
    }

    // `name: Type = default`, both separators taken at depth 0. Angle brackets are NOT tracked, so a
    // generic argument list splits a parameter in two (`Map<String` / `Int> = mapOf()`); the halves
    // simply fail to parse as a parameter, and every OTHER parameter in the list still resolves —
    // degrading to a miss on that one parameter rather than to a wrong verdict on the declaration.
    private fun param(code: String, range: IntRange): Param? {
        var depth = 0
        var colon = -1
        var eq = -1
        for (i in range) {
            when (code[i]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ':' -> if (depth == 0 && colon < 0) colon = i
                '=' -> if (depth == 0 && eq < 0 && code.getOrNull(i + 1) != '=' &&
                    code.getOrNull(i - 1) !in setOf('=', '!', '<', '>')
                ) {
                    eq = i
                }
            }
        }
        if (colon < 0 || eq < colon) return null // no type, or no default: not a defaulted parameter
        val name = ident.findAll(code.substring(range.first, colon)).lastOrNull() ?: return null
        return Param(
            name = name.value,
            default = code.substring(eq + 1, range.last + 1).trim(),
            offset = range.first + name.range.first,
        )
    }

    /** Comma-separated spans of `code[from until until]` at bracket depth 0, as absolute ranges. */
    private fun topLevelParts(code: String, from: Int, until: Int): List<IntRange> {
        val parts = mutableListOf<IntRange>()
        var start = from
        var depth = 0
        for (i in from until until) {
            when (code[i]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
                ',' -> if (depth == 0) { parts += start until i; start = i + 1 }
            }
        }
        parts += start until until
        return parts.filter { !it.isEmpty() }
    }

    /** Index of the bracket closing the one at [open], or `null` when the source is unbalanced. */
    private fun matchingBracket(code: String, open: Int): Int? {
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> { depth--; if (depth == 0) return i }
            }
        }
        return null
    }

    private fun depthOf(text: String, index: Int): Int {
        var depth = 0
        for (k in 0 until index) {
            when (text[k]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> depth--
            }
        }
        return depth
    }
}

// Guard: forbid unbounded Swatch delivery channels (fabric-backpressure epic, #701/#741).
// Every in-process fabric must deliver inbound frames through a bounded buffer, which is the `Spool` primitive
// or the `AppInbox` of a mesh, which counts bytes too;
// a raw `Channel<Swatch>(... UNLIMITED ...)` reintroduces the unbounded inbound backlog that
// caused the #655 OOM. The single sanctioned exception is `FaultySeam` (deterministic loss
// injection — a test fixture, not a capacity policy). Type-scoped to `Channel<Swatch>` so it
// catches delivery buffers without flagging legitimate non-delivery channels. Line-based
// (matches the idiomatic single-line declaration).
val forbidUnboundedSwatchDelivery by tasks.registering {
    group = "verification"
    description = "Fails if any source declares an unbounded Channel<Swatch> — use a bounded Spool<Swatch>."
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") })
    inputs.files(sources).withPropertyName("kotlinSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a function of file NAMES (the allowlist) and file CONTENTS only, both of which a RELATIVE
    // fingerprint captures — so a cache hit genuinely means "this exact source was verified green".
    val stamp = layout.buildDirectory.file("verification/forbid-unbounded-swatch-delivery.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    val allowlist = setOf("FaultySeam.kt")
    doLast {
        val ctor = Regex("""Channel<Swatch>\s*\(""")
        val offenders = sources.files.sortedBy { it.invariantSeparatorsPath }.asSequence()
            .filter { it.name !in allowlist }
            .flatMap { file ->
                file.readLines().asSequence().withIndex()
                    .filter { (_, line) -> ctor.containsMatchIn(line) && "UNLIMITED" in line }
                    .map { (i, line) -> "${file.relativeTo(rootPath)}:${i + 1}  ${line.trim()}" }
            }.toList()
        if (offenders.isNotEmpty()) {
            error(
                "Unbounded Swatch delivery channel(s) found — deliver through a bounded Spool<Swatch> " +
                    "instead (FaultySeam is the only allowed exception):\n  " + offenders.joinToString("\n  "),
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${sources.files.size} Kotlin sources scanned\n")
    }
}

// Guard: forbid the probe-a-free-port-then-re-bind-it TOCTOU (#1590, first seen as #1586).
//
//     val port = ServerSocket(0).use { it.localPort }   // allocates, then CLOSES
//     …later: bind that number                          // anything can have taken it by now
//
// The probe socket is released before the real bind, so any other process on the box can win the
// port inside that window. It is invisible when a module runs alone and shows up as
// `BindException: Address already in use` under concurrent builds — routine here, since several
// sessions build in parallel on one machine. It is a flake *generator*: every site eventually costs
// someone a debugging session for a defect that is not in their change.
//
// The fix is to never release the port: bind 0 and read back what you actually got —
//   Ktor:  embeddedServer(Netty, port = 0).start(wait = false)
//          val port = server.engine.resolvedConnectors().first().port
//   Ktor sockets: aSocket(selector).tcp().bind("127.0.0.1", 0)
//          val port = (serverSocket.localAddress as InetSocketAddress).port
//
// Detection is deliberately narrow — the *closing* probe only. A `ServerSocket(0)` held open for the
// life of the fixture (e.g. the loopback proxies in the half-open tests) reports a port it still
// owns and is fine; so is a `use { }` block that accepts on the socket it opened. The trip-wire is
// `ServerSocket(0)` + `.use` + a `localPort` read inside the first few lines of the block, i.e. "the
// only thing taken out of this socket is its number, and then it is closed".
//
// The allowlist was the #1590 backlog, never an escape hatch. It is now EMPTY (#1749): every known
// site is converted, so the guard applies to the whole tree with no exceptions. Keep it that way —
// an entry here is a file the guard cannot see, so do NOT add one; bind 0 instead.
//
// The last group to land was the mDNS tests, deferred because the port is an *input* to the
// advertisement and the `embeddedServer` module lambda runs during `start()`, strictly before
// `resolvedConnectors()` can answer. The restructure that unblocks them: give the lambda no body,
// and mount the route on `server.application` AFTER `start()`, once the real port is known.
// `EmbeddedServer.application` is the same `Application` the lambda receives, and `KtorServerLoom`'s
// route + plugin install works on a started application — `MDNSConformanceTest` drives all 30
// `SeamConformanceSuite` cases over a route mounted that way.
val forbidPortProbeRebind by tasks.registering {
    group = "verification"
    description = "Fails if a source probes a free port with ServerSocket(0) and then re-binds it (#1590)."
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") })
    inputs.files(sources).withPropertyName("kotlinSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: stamp ⇒ UP-TO-DATE (#1827). Same reasoning as the sibling guard —
    // the verdict reads only file names (the allowlist) and file contents.
    val stamp = layout.buildDirectory.file("verification/forbid-port-probe-rebind.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    // The #1590 backlog, drained to empty by #1749. It shrank as sites landed and never grows: a
    // name here is a file this guard stops reading, so a new one is a regression, not a deferral.
    val allowlist = emptySet<String>()
    doLast {
        // Matches the aliased import too (`JvmServerSocket(0)` contains `ServerSocket(0)`).
        val probe = Regex("""ServerSocket\(\s*0\s*\)""")
        val lookahead = 3
        // Code only — a line of prose that *describes* the banned idiom (this comment, the
        // explanatory notes at each converted site) is not the idiom.
        fun codeOf(raw: String): String {
            val t = raw.trimStart()
            return if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) "" else raw.substringBefore("//")
        }
        val offenders = sources.files.sortedBy { it.invariantSeparatorsPath }.asSequence()
            .filter { it.name !in allowlist }
            .flatMap { file ->
                val code = file.readLines().map(::codeOf)
                code.asSequence().withIndex()
                    .filter { (i, line) ->
                        probe.containsMatchIn(line) && ".use" in line &&
                            code.subList(i, minOf(i + lookahead, code.size)).any { "localPort" in it }
                    }
                    .map { (i, line) -> "${file.relativeTo(rootPath)}:${i + 1}  ${line.trim()}" }
            }.toList()
        if (offenders.isNotEmpty()) {
            error(
                "Free-port probe then re-bind (TOCTOU) found — the probe socket is closed before the " +
                    "real bind, so another process can take the port in that window (#1590). Bind port 0 " +
                    "and read back the port you actually got: Ktor " +
                    "`server.engine.resolvedConnectors().first().port` after `start(wait = false)`, or " +
                    "`(serverSocket.localAddress as InetSocketAddress).port` for a Ktor socket:\n  " +
                    offenders.joinToString("\n  "),
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${sources.files.size} Kotlin sources scanned\n")
    }
}

// Guard: forbid a test server that binds the wildcard by default and is dialled over loopback
// (#3783; the mechanism is #3754, the first two sites were fixed by #3774).
//
//     embeddedServer(Netty, port = 0) { … }        // Ktor's default host is "0.0.0.0"
//     …dial ws://localhost:$port/…                  // or 127.0.0.1
//
// On macOS a second socket may bind `127.0.0.1:P` while this server holds `*:P`: Java sets
// `SO_REUSEADDR`, and BSD then lets the more specific address share the port. That socket takes
// every loopback dial to `P`, `localhost` included, and the test's handshake gets a 404 or sees the
// connection close, with nothing in either error naming the listener that answered. Binding
// `127.0.0.1` holds the exact address the thief needs, so the thief's bind fails instead
// (`assertLoopbackThiefRefused` in `:kuilt-websocket`'s jvmTest is the receipt).
//
// WHAT IT FLAGS: a test-source `embeddedServer(` whose OWN argument list (up to its matching `)`,
// so a `configure = { … }` block counts and the trailing module lambda does not) says `port = 0`
// and names no `host =`. `configure = { tapTlsConnector(identity, port = 0) }` is caught, because
// that connector's `host` defaults to the wildcard too; `connector { this.host = h; this.port = 0 }`
// is cleared by its `host =`.
//
// WHY LEXICAL, per AGENTS.md § Remedy shape. The default that causes the exposure lives in a
// third-party signature (Ktor's `embeddedServer(…, host: String = "0.0.0.0", …)`), so no kuilt type
// can change it. A type was considered and rejected: a test-support `loopbackServer(…)` wrapper
// would need a JVM test-fixture module shared by six modules (`:kuilt-websocket`, `:kuilt-mdns`,
// `:kuilt-cluster`, `:kuilt-otel-otlp`, `:kuilt-warp`, `:examples`), and its signature would have
// to carry everything the sites pass through today (TLS connectors, post-start route mounting). It
// still would not be enforced: nothing stops a test calling `embeddedServer(` directly, so the
// wrapper needs this same lexical ban on the raw call. It moves the scan without removing it. A
// type-resolving linter could check the resolved `host` argument, but there is none (#2540).
//
// THE ESCAPE HATCH is a line-tight marker with a MANDATORY reason, on the `embeddedServer(` line or
// the line above, for a server that must be reachable off loopback:
//
//     // ALLOW-wildcardBind: advertised over real multicast at the host's LAN address
//
// An EMPTY reason is itself a violation.
//
// THE POSITIVE CONTROL is `WildcardBindScanner.selfTestFailures()`, run on every execution before
// the tree is scanned. Its arms red the shapes above and clear the near misses, so a scanner that
// stops matching fails loudly rather than going green by absence.
//
// KNOWN COVERAGE EDGES, stated rather than found later:
//   * An explicit `host =` of ANY value clears the site, the wildcard included
//     (`HandshakeForensicsTest`'s steal arm passes `host = host`, whose default is "0.0.0.0", on
//     purpose). The guard catches the DEFAULT, the bind nobody chose; a spelled-out wildcard is a
//     choice a reviewer can see.
//   * A positional port (`embeddedServer(Netty, 0)`) and a port held in a variable are not seen.
//   * A `host =` ANYWHERE in the argument list clears the site, even inside a nested lambda that
//     belongs to a different call (`configure = { foo(host = "x") }`, or a module lambda reading
//     `val host = call.request.host()`).
//   * Explicit type arguments (`embeddedServer<…>(Netty, port = 0)`) evade the call regex.
//   * A trailing marker on line N also clears a call on line N+1.
//   * Other listeners are not seen: a raw `ServerSocket(0)` (the loopback proxies bind one), a
//     Ktor `aSocket(…).bind()`, and production servers a test starts through a kuilt API
//     (`KtorRoomHost`, `ServerCluster`).
//   * Production `*Main` sources are not scanned: a relay that binds the wildcard is correct there.
//   * `:spike`, `build-logic/` and `*.kts` are unscanned, as with every sibling guard.
object WildcardBindScanner {
    /** One flagged call: its 1-based [line], and its marker's reason (`null` with no marker, `""` blank). */
    data class Site(val line: Int, val reason: String?)

    private val call = Regex("""\bembeddedServer\s*\(""")
    private val portZero = Regex("""\bport\s*=\s*0(?![\w.])""")
    private val hostArg = Regex("""\bhost\s*=(?!=)""")
    private val marker = Regex("""//\s*ALLOW-wildcardBind:(.*)""")

    /** Every `embeddedServer(` in [raw] whose own argument list says `port = 0` and names no `host`. */
    fun sites(raw: String): List<Site> {
        val code = KotlinCodeScanner.stripNonCode(raw)
        val rawLines = raw.lines()
        return call.findAll(code).mapNotNull { match ->
            val open = match.range.last
            val args = code.substring(open + 1, closingParen(code, open))
            if (!portZero.containsMatchIn(args) || hostArg.containsMatchIn(args)) return@mapNotNull null
            // `stripNonCode` keeps newlines, so a line in the stripped text is the same line in the
            // raw text, where the marker (a comment) still is.
            val line = code.take(match.range.first).count { it == '\n' } + 1
            val reasons = listOfNotNull(rawLines.getOrNull(line - 1), rawLines.getOrNull(line - 2))
                .mapNotNull { marker.find(it)?.groupValues?.get(1)?.trim() }
            Site(line, reasons.firstOrNull { it.isNotEmpty() } ?: reasons.firstOrNull())
        }.toList()
    }

    private fun closingParen(code: String, open: Int): Int {
        var depth = 0
        for (k in open until code.length) {
            when (code[k]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> if (--depth == 0) return k
            }
        }
        return code.length
    }

    // Each arm: a source, and the sites it must yield as (line, reason).
    private val cases: List<Triple<String, String, List<Pair<Int, String?>>>> = listOf(
        Triple("the default wildcard", "val s = embeddedServer(Netty, port = 0) { }\n", listOf(1 to null)),
        Triple(
            "a multi-line call",
            "val s = embeddedServer(\n    Netty,\n    port = 0,\n) { }\n",
            listOf(1 to null),
        ),
        Triple(
            "a TLS connector whose host defaults to the wildcard",
            "val s = embeddedServer(Netty, configure = { tapTlsConnector(id, port = 0) }) { }\n",
            listOf(1 to null),
        ),
        Triple("an explicit host", "val s = embeddedServer(Netty, port = 0, host = \"127.0.0.1\") { }\n", emptyList()),
        Triple(
            "a connector that sets its host",
            "val s = embeddedServer(Netty, configure = { connector { this.host = h; this.port = 0 } }) { }\n",
            emptyList(),
        ),
        Triple(
            "a host in the module lambda does not clear the bind",
            "val s = embeddedServer(Netty, port = 0) { val host = \"x\" }\n",
            listOf(1 to null),
        ),
        Triple(
            "a port 0 in the module lambda is not the bind",
            "val s = embeddedServer(Netty, port = 8080) { val port = 0 }\n",
            emptyList(),
        ),
        Triple("a fixed port", "val s = embeddedServer(Netty, port = 8080) { }\n", emptyList()),
        Triple(
            "a comparison is not a host argument",
            "val s = embeddedServer(Netty, port = 0, watchPaths = listOf(if (host == a) \"x\" else \"y\")) { }\n",
            listOf(1 to null),
        ),
        Triple(
            "a marker with a reason, on the line above",
            "// ALLOW-wildcardBind: advertised over multicast\nval s = embeddedServer(Netty, port = 0) { }\n",
            listOf(2 to "advertised over multicast"),
        ),
        Triple(
            "a trailing marker with a reason",
            "val s = embeddedServer(Netty, port = 0) { } // ALLOW-wildcardBind: LAN peers dial it\n",
            listOf(1 to "LAN peers dial it"),
        ),
        Triple(
            "a reasonless marker",
            "// ALLOW-wildcardBind:\nval s = embeddedServer(Netty, port = 0) { }\n",
            listOf(2 to ""),
        ),
        Triple(
            "a marker two lines up is not line-tight",
            "// ALLOW-wildcardBind: too far away\n\nval s = embeddedServer(Netty, port = 0) { }\n",
            listOf(3 to null),
        ),
        Triple("KDoc naming the call", "/** `embeddedServer(Netty, port = 0)` binds the wildcard. */\nval n = 1\n", emptyList()),
        Triple("a string naming the call", "val s = \"embeddedServer(Netty, port = 0)\"\n", emptyList()),
    )

    fun selfTestFailures(): List<String> = cases.mapNotNull { (name, source, expected) ->
        val actual = sites(source).map { it.line to it.reason }
        if (actual == expected) null else "$name — expected $expected, got $actual"
    }

    val arms: Int get() = cases.size
}

val forbidWildcardBoundTestServer by tasks.registering {
    group = "verification"
    description = "Fails if a test embeddedServer binds port 0 on Ktor's default wildcard host without an ALLOW-wildcardBind marker (#3783)."
    // Both test-source layouts: the KMP `src/<target>Test/` and the plain-JVM `src/test/` (`:examples`).
    val sources = kotlinSourcesIn(
        subprojects.map { it.projectDir.resolve("src") },
        listOf("*Test/**/*.kt", "test/**/*.kt"),
    )
    inputs.files(sources).withPropertyName("kotlinTestSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict is
    // a pure function of file contents (the markers live in the sources), so a RELATIVE fingerprint
    // hit genuinely means "this exact source was verified".
    val stamp = layout.buildDirectory.file("verification/forbid-wildcard-bound-test-server.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val selfTest = WildcardBindScanner.selfTestFailures()
        if (selfTest.isNotEmpty()) {
            error(
                "The wildcard-bind scanner does not agree with its own positive control, so this " +
                    "guard's verdict, in EITHER direction, means nothing:\n  " + selfTest.joinToString("\n  "),
            )
        }
        val unmarked = mutableListOf<String>()
        val reasonless = mutableListOf<String>()
        var marked = 0
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            if ("embeddedServer" !in raw) return@forEach
            val rawLines = raw.lines()
            WildcardBindScanner.sites(raw).forEach { site ->
                val where = "${file.relativeTo(rootPath)}:${site.line}  " +
                    rawLines.getOrElse(site.line - 1) { "" }.trim()
                when {
                    site.reason == null -> unmarked += where
                    site.reason.isEmpty() -> reasonless += where
                    else -> marked++
                }
            }
        }
        if (unmarked.isNotEmpty() || reasonless.isNotEmpty()) {
            val detail = buildString {
                if (unmarked.isNotEmpty()) append("\n  ").append(unmarked.joinToString("\n  "))
                if (reasonless.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-wildcardBind:` marker with an EMPTY reason is itself a ")
                    append("violation. Say why this server must be reachable off loopback:\n  ")
                    append(reasonless.joinToString("\n  "))
                }
            }
            error(
                "A test server binds port 0 on Ktor's default host, the wildcard (#3783). On macOS a " +
                    "socket bound to 127.0.0.1 on the same port then takes every loopback dial, and the " +
                    "test's handshake gets a 404 or a closed connection from a listener it never named " +
                    "(#3754). Bind loopback and dial that same address:\n" +
                    "      embeddedServer(Netty, port = 0, host = \"127.0.0.1\") { … }   // dial ws://127.0.0.1:\$port/…\n" +
                    "  If the server must be reachable off loopback (a LAN or multicast advertisement), " +
                    "say so on this line or the line above:\n" +
                    "      // ALLOW-wildcardBind: <why a peer dials it at a non-loopback address>" +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${sources.files.size} Kotlin test sources scanned, $marked marked wildcard bind(s); " +
                "positive control agreed on all ${WildcardBindScanner.arms} arms\n",
        )
    }
}

// Guard: forbid declaring a KMP target you have no source for (#1014).
//
// A module that applies `kuilt.kmp-library` gets the full target set (jvm, android,
// iosArm64, iosSimulatorArm64, macosArm64, wasmJs). If a target's MAIN compilation has
// no Kotlin source anywhere in its source-set closure, the native/wasm compilation is
// `NO-SOURCE` — a clean no-op under `./gradlew build`, so `ci-required` stays green — but
// it produces no `.klib`, and `generateMetadataFileFor<Target>Publication` (which runs
// ONLY in the post-merge publish workflow, never in `ci-required`) then throws
// `FileNotFoundException`. That broke publish for weeks (#1014): `:kuilt-otel-logback`
// put all its source in a manual `jvmAndAndroidMain` intermediate with an empty
// `commonMain`, so its native/wasm targets compiled nothing. The fix (#1017) was
// `kuilt.jvmAndroidOnly=true`, which stops declaring those targets. This guard makes the
// whole class impossible to merge by catching a source-less declared target PRE-merge,
// host-independently, under `check`.
//
// Timing: the KMP source-set hierarchy (the `jvmMain -> commonMain` dependsOn edges that
// make `commonMain` part of the jvm main compilation's closure) is only fully wired after
// ALL projects are evaluated — at each subproject's own `afterEvaluate`, a leaf
// compilation's `allKotlinSourceSets` still returns just the leaf set, missing `commonMain`
// (which would falsely flag every module). So we resolve the closure inside
// `gradle.projectsEvaluated`, not per-project `afterEvaluate`.
//
// CC-friendliness: the typed KGP extension objects aren't configuration-cache serializable,
// so we snapshot a `List<Pair<targetLabel, sourceTree>>` here at configuration time and do
// the emptiness check in `doLast`.
val srclessTargetProbes = mutableListOf<Pair<String, FileTree>>()
gradle.projectsEvaluated {
    rootProject.subprojects.forEach { sub ->
        val kmp = sub.extensions.findByType(org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension::class.java)
            ?: return@forEach // e.g. :kuilt-bom (java-platform), :kuilt-scale (plain kotlinJvm)
        kmp.targets.forEach { target ->
            // Skip the metadata/common target — it has no published klib of its own.
            if (target is org.jetbrains.kotlin.gradle.plugin.mpp.KotlinMetadataTarget) return@forEach
            if (target.platformType == org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.common) return@forEach
            val main = target.compilations.findByName("main") ?: return@forEach
            // DECLARED source only — anything under the module's `build/` is dropped (#2374).
            // `kuilt.warp-ops` puts `build/generated/ksp/metadata/commonMain/kotlin` in commonMain,
            // and scanning it cost two things: Gradle 9 failed a module-scoped
            // `:kuilt-warp-test:build` on an implicit dependency on `kspCommonMainKotlinMetadata`
            // (`srcDirs` is a `Set<File>` — nowhere to carry a producer), and, measured rather than
            // theorised, a genuinely source-less target went GREEN as soon as one file sat under
            // `build/`. What the filter costs, stated as a cost: a target whose only Kotlin is
            // generated now reads as source-less — a FALSE POSITIVE, since its compilation would
            // produce a klib and publish fine. Acceptable today because no target here is in that
            // position (the filtered probe going green across every declared target is the proof)
            // and it is unreachable for `kuilt.warp-ops`, whose KSP run generates from `@WarpOp`
            // declarations in hand-written `commonMain`. A judgement call — scanning generated dirs
            // and adding a `dependsOn` on the generator has no false positive, but puts the verdict
            // back at the mercy of whether the generator ran, the dishonesty #2374 exists to end.
            val buildRoot = sub.layout.buildDirectory.get().asFile.toPath()
            val srcDirs = main.allKotlinSourceSets.flatMap { it.kotlin.srcDirs }
                .filterNot { it.toPath().startsWith(buildRoot) }
            val label = "${sub.path} target '${target.targetName}' (${target.platformType})"
            srclessTargetProbes += label to kotlinSourcesIn(srcDirs)
        }
    }
    tasks.named("forbidSourcelessKmpTarget") {
        // One SEPARATELY NAMED input per target, not one merged file input. This guard is the only
        // one whose verdict depends on WHICH tree a source file sits in, so pooling the trees would
        // be a dishonest input: a file moving from a module that has only that one source into
        // another module leaves the union fingerprint unchanged while flipping the first module's
        // targets to source-less — a stale cached success over a real violation, which is precisely
        // the failure the stamp output must not enable. Per-target properties also mean that adding
        // or removing a target changes the SET of input properties, so a newly declared target can
        // never inherit the previous run's verdict.
        srclessTargetProbes.forEach { (label, tree) ->
            inputs.files(tree)
                .withPropertyName("targetSources_" + label.replace(Regex("[^A-Za-z0-9]+"), "_"))
                .withPathSensitivity(PathSensitivity.RELATIVE)
        }
    }
}

val forbidSourcelessKmpTarget by tasks.registering {
    group = "verification"
    description = "Fails if any subproject declares a KMP target whose main compilation has no Kotlin source (see #1014)."
    val probes = srclessTargetProbes
    // See "Guard plumbing" above: stamp ⇒ UP-TO-DATE (#1827). The inputs are registered per target
    // in the `projectsEvaluated` block above, once the source-set closure is resolvable.
    val stamp = layout.buildDirectory.file("verification/forbid-sourceless-kmp-target.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    doLast {
        val offenders = probes.filter { (_, tree) -> tree.isEmpty }.map { (label, _) ->
            "$label has no Kotlin source — do not declare a target you have no source for (see #1014)."
        }
        if (offenders.isNotEmpty()) {
            error(
                "KMP target(s) declared with no Kotlin source — an empty native/wasm compilation passes " +
                    "`ci-required` but breaks the publish workflow's metadata generation. Add source, or " +
                    "opt the module out of those targets (e.g. kuilt.jvmAndroidOnly=true):\n  " +
                    offenders.joinToString("\n  "),
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${probes.size} declared KMP targets checked\n")
    }
}

// Guard: a module's public API names no type from a sibling it does not export to its consumers (#3895).
//
// `KtorRoomHost` and `NwRoomHost` are each a `RoomHost`, a `:kuilt-session` type (and so was the
// since-removed `MultipeerRoomHost`), yet their modules depended on `:kuilt-session` as `implementation`. Each module compiled. Its
// CONSUMER did not: an `implementation` edge stays off the consumer's compile classpath, so the first
// app to call `KtorRoomHost` got "cannot access class RoomHost". #3870 and #3894 fixed ten of these by
// hand, all found by one ad-hoc scan; this is that scan made permanent.
//
// THE PROPERTY, per published target of a module A: every class a sibling X declares that A's ABI dump
// names must come from an X that A's consumer-facing compile variant (`*ApiElements`) carries.
//
// HOW EACH HALF IS READ — neither is a source scan.
//   * Dependencies come from Gradle's own model, in `gradle.projectsEvaluated` (the same timing
//     `forbidSourcelessKmpTarget` needs, for the same reason). For each target's main compilation —
//     `release` for Android — "on A's compile classpath" is the project dependencies anywhere in the
//     compile configuration's `hierarchy`, and "exported" is those in the target's `*ApiElements`
//     hierarchy (AGP's `releaseApiElements` for Android). The verdict is what a consumer resolves,
//     not what a build script says, so it covers a convention plugin's `add(…)`, a top-level
//     `dependencies {}` block and every notation, with no configuration-name table to rot. One
//     consequence is deliberate: KGP's native `*ApiElements` carry `implementation` dependencies too
//     (a Kotlin/Native consumer needs every transitive klib), so an `implementation` edge that only
//     native targets see is exported and is not a leak. The wasmJs, JVM and Android variants carry
//     `api` only.
//   * The public surface comes from the committed ABI dumps (`api/jvm`, `api/android`, `*.klib.api`),
//     which `checkKotlinAbi` holds equal to the compiled code. All three are read: the JVM and Android
//     dumps erase value classes and generic arguments (`ReplicaId` and `Flow<Seam>` appear only in the
//     klib dump), while a JVM- and Android-only module has no klib dump at all. The only lexical step
//     is reading those machine-written files, through `ApiLeakScanner` below.
//
// WHY THIS TIER (AGENTS.md § Remedy shape).
//   * Not type-shaped. Kotlin's visibility has no notion of dependency scope: the compiler accepts a
//     public signature naming an `implementation` dependency's type, and the failure lands in another
//     build, the consumer's.
//   * A type-resolving tool exists and was rejected: the dependency-analysis plugin reports exactly
//     "should be api", but it does not configure on this KMP + AGP graph and reads JVM bytecode only,
//     which is blind to the klib-only cases above.
//   * The property itself — compile a synthetic consumer of every module against its published
//     variants — would cost a compilation per module per target on every build. Two compiler- and
//     Gradle-produced records compared offline cost milliseconds.
//
// A TRANSITIVE ROUTE DOES NOT EXCUSE A LEAK. If A exports B and B exports X, A's consumers can compile
// against X even though A declares X `implementation`. This guard still reds, and says so in the
// message. A's dump is A's promise; if B later stops exporting X, A's consumers break in a PR that
// never touched A. The fix is one word in the module whose dump names the type.
//
// THE POSITIVE CONTROL, run on every execution before the verdict, has two halves.
//   * `ApiLeakScanner.selfTestFailures()`: the dump reader must find a sibling type in each shape a
//     dump writes it (descriptor, array, supertype list, value class, generic argument, generic
//     declaration, nested reference) and must not find it in the near misses (a longer name, a
//     signature comment).
//   * A mirror on the real tree. Every EXPORTED edge is fed through the same matcher as if it were
//     `implementation`, and for each dump kind (jvm, android, klib) at least one must come back
//     naming types, so the guard would red. This proves on real data, every run, that the Gradle read
//     returned edges and the dump reader recognises each format. A planted flip of `:kuilt-quilter`'s
//     `api(project(":kuilt-crdt"))` to `implementation` reds in all three dumps: two classes in the
//     JVM and Android dumps, nine in the klib dump, among them the value class `ReplicaId` and the
//     generic classes `Rga` and `Fugue`, which only the klib dump shows (receipt in #3895's PR).
//
// THE FLOORS, each a red rather than a quiet skip: a module with committed dumps that is not a KMP
// module, a target of an unknown platform type, a target whose main compilation or `*ApiElements`
// configuration cannot be found, a dump file missing for a kind A or X publishes, and a dump line
// that starts like a class declaration but yields no name (`unreadDeclarations`). That last one is
// not hypothetical: this reader's first version, and the scan in #3895, missed all 124 generic klib
// classes, because a klib dump writes the type parameters before the name, and nothing said so.
//
// WHAT IT DOES NOT SEE, stated rather than found later:
//   * External libraries (coroutines, serialization, Ktor). Out of scope per #3895: they reach
//     consumers through `:kuilt-core`'s `api` today, and checking them needs a class index of the
//     external jars rather than of sibling dumps.
//   * A sibling type used only as a generic argument, or a sibling value class, in a JVM- and
//     Android-only module: those dumps erase generics and `@JvmInline` value classes (a `ReplicaId`
//     parameter is written as its underlying `String`), and the module has no klib dump to fall back on.
//   * Anything a dump does not render, such as most annotations.
//   * Modules with no committed dumps (`:kuilt-scale`, `:kuilt-otel-bench`, the demos): they publish
//     no API to break.
//   * The klib dump merges native and wasm declarations. A sibling named only in an Apple-only
//     declaration, through an edge that wasmJs does not export, is reported although no wasm consumer
//     could hit it. That errs red, and the fix (`api`) is harmless.
object ApiLeakScanner {
    private val jvmDeclarationKeyword = Regex("""^(?:[a-z]+ )*(?:class|interface) """)
    private val jvmDeclaration = Regex("""^(?:[a-z]+ )*(?:class|interface) ([\w/$]+/[\w$]+)(?: |$)""")
    // A descriptor packs primitive codes and array brackets straight onto the next class reference
    // (`(ILus/x/Seam;)V`, `([BLus/x/Seam;)`, `;JJJLus/…`), so the whole `[ZBCSIJFD]*L` prefix is
    // skipped, not just an `L`. Packages are lower case, which is what keeps a primitive code and the
    // first letter of a package apart.
    private val jvmReference = Regex("""(?<![\w$/])[\[ZBCSIJFD]*L?([a-z][\w$]*(?:/[\w$]+)+)""")
    private val klibDeclarationKeyword = Regex("""^(?:[a-z]+ )*(?:class|interface|object) """)
    private val klibName = Regex("""^[\w.]+/\w+""")
    private val klibReference = Regex("""[\w.]+/\w+""")

    /**
     * The top-level class a klib dump line declares, or null. A generic class writes its type
     * parameters BEFORE its name (`abstract interface <#A: us.x/Quilted<#A>> us.x/Quilted {`), so the
     * balanced `<…>` is skipped rather than matched by a pattern: the bounds nest and hold spaces.
     */
    private fun klibDeclared(line: String): String? {
        var i = klibDeclarationKeyword.find(line)?.range?.last?.plus(1) ?: return null
        if (line.startsWith("<", i)) {
            var depth = 0
            while (i < line.length) {
                when (line[i]) {
                    '<' -> depth++
                    '>' -> if (--depth == 0) break
                }
                i++
            }
            i += 2 // the closing `>` and the space after it
        }
        return if (i <= line.length) klibName.find(line.substring(i))?.value else null
    }

    /** A klib dump's lines with header comments dropped and each trailing `// signature` cut off. */
    private fun klibCode(dump: String): List<String> =
        dump.lines().filterNot { it.trimStart().startsWith("//") }.map { it.substringBefore(" // ") }

    /** The classes [dump] declares. In a klib dump, top-level classes only; a nested reference resolves to them. */
    fun declared(dump: String, klib: Boolean): Set<String> =
        if (klib) {
            klibCode(dump).mapNotNull(::klibDeclared).toSet()
        } else {
            dump.lines().mapNotNull { jvmDeclaration.find(it)?.groupValues?.get(1) }.toSet()
        }

    /**
     * The floor under [declared]: lines that START like a class declaration but yield no name. The
     * reader first shipped blind to every generic klib class (124 of them, `Quilted` among them),
     * and the only symptom was a shorter list. Any line returned here is a reader that no longer
     * understands the format.
     */
    fun unreadDeclarations(dump: String, klib: Boolean): List<String> =
        if (klib) {
            klibCode(dump).filter { klibDeclarationKeyword.containsMatchIn(it) && klibDeclared(it) == null }
        } else {
            dump.lines().filter { jvmDeclarationKeyword.containsMatchIn(it) && jvmDeclaration.find(it) == null }
        }

    /** Every class name [dump] mentions, with a JVM descriptor's primitive, array and `L` prefix removed. */
    fun referenced(dump: String, klib: Boolean): Set<String> =
        if (klib) {
            klibCode(dump).flatMap { line -> klibReference.findAll(line).map { it.value }.toList() }.toSet()
        } else {
            jvmReference.findAll(dump).map { it.groupValues[1] }.toSet()
        }

    /** One row of `apiLeakEdges`: [module]'s [target] has [dependency] on its main compile classpath. */
    data class Edge(
        val module: String, val kind: String, val target: String,
        val dependency: String, val exported: Boolean, val configs: List<String>,
    )

    fun edge(row: String): Edge {
        val f = row.split('\t')
        return Edge(f[0], f[1], f[2], f[3], f[4] == "exported", f[5].split(','))
    }

    /** The classes [dependency]'s dump declares that [dependent]'s dump names. */
    fun named(dependent: String, dependency: String, klib: Boolean): Set<String> =
        referenced(dependent, klib) intersect declared(dependency, klib)

    // Each arm: (name, dependent dump, dependency dump, klib?, expected names).
    private val cases: List<List<Any>> = listOf(
        listOf(
            "jvm: a parameter descriptor",
            "public final class us/a/Host {\n\tpublic final fun f (Lus/x/Seam;)V\n}\n",
            "public abstract interface class us/x/Seam {\n}\n", false, setOf("us/x/Seam"),
        ),
        listOf(
            "jvm: an array return type",
            "public final class us/a/Host {\n\tpublic final fun f ()[Lus/x/Seam;\n}\n",
            "public abstract interface class us/x/Seam {\n}\n", false, setOf("us/x/Seam"),
        ),
        listOf(
            "jvm: a class parameter after a primitive one",
            "public final class us/a/Host {\n\tpublic final fun f (ILus/x/Seam;)V\n}\n",
            "public abstract interface class us/x/Seam {\n}\n", false, setOf("us/x/Seam"),
        ),
        listOf(
            "jvm: a class parameter after a primitive array",
            "public final class us/a/Host {\n\tpublic final fun f ([BLus/x/Seam;)V\n}\n",
            "public abstract interface class us/x/Seam {\n}\n", false, setOf("us/x/Seam"),
        ),
        listOf(
            "jvm: a class parameter after several primitives",
            "public final class us/a/Host {\n\tpublic final fun f (JJJLus/x/Seam;)V\n}\n",
            "public abstract interface class us/x/Seam {\n}\n", false, setOf("us/x/Seam"),
        ),
        listOf(
            "jvm: both supertypes, the first one followed by a comma",
            "public final class us/a/Hub : us/x/Roster, us/x/Seam {\n}\n",
            "public abstract interface class us/x/Roster {\n}\n\npublic abstract interface class us/x/Seam {\n}\n",
            false, setOf("us/x/Roster", "us/x/Seam"),
        ),
        listOf(
            "jvm: a nested class is its own name",
            "public final class us/a/Host {\n\tpublic final fun f ()Lus/x/Seam\$State;\n}\n",
            "public abstract interface class us/x/Seam {\n}\n\npublic final class us/x/Seam\$State {\n}\n",
            false, setOf("us/x/Seam\$State"),
        ),
        listOf(
            "jvm: a longer name is not a mention",
            "public final class us/a/Host {\n\tpublic final fun f (Lus/x/SeamState;Lus/x/Seam\$Companion;)V\n}\n",
            "public abstract interface class us/x/Seam {\n}\n", false, emptySet<String>(),
        ),
        listOf(
            "klib: a value class the JVM dump would erase",
            "final fun us.a/f(us.x/ReplicaId): kotlin/Unit // us.a/f|f(us.x.ReplicaId){}[0]\n",
            "final value class us.x/ReplicaId { // us.x/ReplicaId|null[0]\n}\n", true, setOf("us.x/ReplicaId"),
        ),
        listOf(
            "klib: a generic argument",
            "final class us.a/Host { // us.a/Host|null[0]\n    final val incoming: kotlinx.coroutines.flow/Flow<us.x/Swatch> // us.a/Host.incoming|{}incoming[0]\n}\n",
            "final class us.x/Swatch { // us.x/Swatch|null[0]\n}\n", true, setOf("us.x/Swatch"),
        ),
        listOf(
            "klib: a generic class, whose type parameters come before its name",
            "final class <#A: us.x/Quilted<#A>> us.a/Replicator { // us.a/Replicator|null[0]\n}\n",
            "abstract interface <#A: us.x/Quilted<#A>> us.x/Quilted { // us.x/Quilted|null[0]\n}\n",
            true, setOf("us.x/Quilted"),
        ),
        listOf(
            "klib: a nested reference names its top-level class",
            "final fun us.a/f(): us.x/Clock.System // us.a/f|f(){}[0]\n",
            "abstract fun interface us.x/Clock { // us.x/Clock|null[0]\n    final object System : us.x/Clock { // us.x/Clock.System|null[0]\n    }\n}\n",
            true, setOf("us.x/Clock"),
        ),
        listOf(
            "klib: a longer name is not a mention",
            "final fun us.a/f(us.x/SeamState): kotlin/Unit // us.a/f|f(us.x.SeamState){}[0]\n",
            "abstract interface us.x/Seam { // us.x/Seam|null[0]\n}\n", true, emptySet<String>(),
        ),
        listOf(
            "klib: comments are not the API",
            "// Library unique name: <us.x/Seam>\nfinal fun us.a/g(): kotlin/Unit // us.a/g|g(us.x/Seam){}[0]\n",
            "abstract interface us.x/Seam { // us.x/Seam|null[0]\n}\n", true, emptySet<String>(),
        ),
    )

    // The floor's own arms: (name, dump, klib?, expected unread line count).
    private val floorCases: List<List<Any>> = listOf(
        listOf("floor: a generic klib class is read", "final class <#A: us.x/Q<#A>> us.x/Q { // s\n}\n", true, 0),
        listOf("floor: an unbalanced type-parameter list is reported", "final class <#A: us.x/Q<#A> us.x/Q {\n}\n", true, 1),
        listOf("floor: a klib class with no package is reported", "final class Q {\n}\n", true, 1),
        listOf("floor: a JVM class is read", "public final class us/x/Q\$R : us/x/P {\n}\n", false, 0),
        listOf("floor: a JVM class with no package is reported", "public final class Q {\n}\n", false, 1),
    )

    fun selfTestFailures(): List<String> = cases.mapNotNull { arm ->
        val actual = named(arm[1] as String, arm[2] as String, arm[3] as Boolean)
        if (actual == arm[4]) null else "${arm[0]} — expected ${arm[4]}, got $actual"
    } + floorCases.mapNotNull { arm ->
        val actual = unreadDeclarations(arm[1] as String, arm[2] as Boolean).size
        if (actual == arm[3]) null else "${arm[0]} — expected ${arm[3]} unread line(s), got $actual"
    }

    val arms: Int get() = cases.size + floorCases.size
}

// One tab-separated row per (module, target, sibling on that target's main compile classpath):
// `module kind target dependency exported|internal declaring-configurations`. Plain strings so the
// configuration cache can store them; the typed KGP objects cannot be.
val apiLeakEdges = mutableListOf<String>()
val apiLeakFloorFailures = mutableListOf<String>()
gradle.projectsEvaluated {
    rootProject.subprojects.sortedBy { it.path }.forEach { sub ->
        val hasDumps = sub.projectDir.resolve("api").isDirectory
        val kmp = sub.extensions.findByType(org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension::class.java)
        if (kmp == null) {
            if (hasDumps) {
                apiLeakFloorFailures += "${sub.path} commits ABI dumps under api/ but is not a Kotlin " +
                    "Multiplatform module, and this guard reads only KMP targets. Teach it this module's shape."
            }
            return@forEach
        }
        if (!hasDumps) return@forEach // publishes no API: :kuilt-scale-like harnesses, the demos
        kmp.targets.sortedBy { it.targetName }.forEach { target ->
            val platform = target.platformType
            if (platform == org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.common) return@forEach
            val kind = when (platform) {
                org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.jvm -> "jvm"
                org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.androidJvm -> "android"
                org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.native,
                org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.wasm,
                org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.js,
                -> "klib"
                else -> null
            }
            val where = "${sub.path} target '${target.targetName}' ($platform)"
            if (kind == null) {
                apiLeakFloorFailures += "$where has a platform type this guard does not map to an ABI dump."
                return@forEach
            }
            val android = kind == "android"
            val compilation = target.compilations.findByName(if (android) "release" else "main")
            if (compilation == null) {
                apiLeakFloorFailures += "$where has no ${if (android) "release" else "main"} compilation, " +
                    "so its compile classpath cannot be read. Its compilations are ${target.compilations.names}."
                return@forEach
            }
            val elementsName = if (android) "${compilation.name}ApiElements" else target.apiElementsConfigurationName
            val elements = sub.configurations.findByName(elementsName)
            if (elements == null) {
                apiLeakFloorFailures += "$where has no `$elementsName` configuration, so what its consumers " +
                    "compile against cannot be read."
                return@forEach
            }
            fun siblings(c: Configuration) = c.hierarchy.flatMap { cfg ->
                cfg.dependencies.withType(ProjectDependency::class.java).map { it.path to cfg.name }
            }
            val exported = siblings(elements).map { it.first }.toSet()
            siblings(sub.configurations.getByName(compilation.compileDependencyConfigurationName))
                .groupBy({ it.first }, { it.second })
                .toSortedMap()
                .forEach { (dependency, configs) ->
                    apiLeakEdges += listOf(
                        sub.path, kind, target.targetName, dependency,
                        if (dependency in exported) "exported" else "internal",
                        configs.distinct().sorted().joinToString(","),
                    ).joinToString("\t")
                }
        }
    }
    tasks.named("forbidImplementationTypeInPublicApi") {
        inputs.property("edges", apiLeakEdges.toList())
        inputs.property("floorFailures", apiLeakFloorFailures.toList())
    }
}

val forbidImplementationTypeInPublicApi by tasks.registering {
    group = "verification"
    description = "Fails if a module's ABI dump names a class from a sibling its published variant does not export (#3895)."
    val edges = apiLeakEdges
    val floorFailures = apiLeakFloorFailures
    // Every module's whole `api/` directory, present or not, so adding, removing or editing a dump
    // invalidates the stamp. The edges and floor failures are registered above, once resolvable.
    inputs.files(subprojects.map { it.projectDir.resolve("api") })
        .withPropertyName("abiDumps")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stamp = layout.buildDirectory.file("verification/forbid-implementation-type-in-public-api.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val selfTest = ApiLeakScanner.selfTestFailures()
        if (selfTest.isNotEmpty()) {
            error(
                "The ABI-dump reader does not agree with its own positive control, so this guard's " +
                    "verdict, in EITHER direction, means nothing:\n  " + selfTest.joinToString("\n  "),
            )
        }
        if (floorFailures.isNotEmpty()) {
            error(
                "forbidImplementationTypeInPublicApi cannot see part of the build, and a guard that " +
                    "skips what it cannot read is green over it (#3895):\n  " + floorFailures.joinToString("\n  "),
            )
        }
        val all = edges.map(ApiLeakScanner::edge)
        // The mirror below proves the matcher on EXPORTED edges, so it stays green if the split itself
        // breaks and marks every edge exported, which would silence every leak. The tree has always
        // had `implementation` siblings (48 target rows when this guard landed), so none is a broken read.
        if (all.none { !it.exported }) {
            error(
                "forbidImplementationTypeInPublicApi read ${all.size} sibling edge(s) and every one as exported. " +
                    "The tree has `implementation` siblings (`:kuilt-otel` → `:kuilt-core`, for one), so the " +
                    "`*ApiElements` read is broken, and a guard that sees no unexported edge can see no leak (#3895).",
            )
        }
        fun dumpFile(path: String, kind: String): File {
            val name = path.removePrefix(":")
            val dir = rootPath.resolve(name.replace(':', '/')).resolve("api")
            return when (kind) {
                "klib" -> dir.resolve("$name.klib.api")
                else -> dir.resolve(kind).resolve("$name.api")
            }
        }
        val texts = mutableMapOf<Pair<String, String>, String>()
        val missing = sortedSetOf<String>()
        val unread = mutableListOf<String>()
        fun dump(path: String, kind: String): String? = texts.getOrPut(path to kind) {
            val file = dumpFile(path, kind)
            if (!file.isFile) {
                missing += "${file.relativeTo(rootPath)} (${if (path in all.map { it.module }) "dependent" else "dependency"} $path, $kind)"
                return null
            }
            file.readText().also { text ->
                ApiLeakScanner.unreadDeclarations(text, kind == "klib").forEach {
                    unread += "${file.relativeTo(rootPath)}: ${it.trim()}"
                }
            }
        }
        // What each module exports per kind, for the transitive-route note in the message.
        val exports = all.filter { it.exported }.groupBy({ it.module to it.kind }, { it.dependency })
            .mapValues { it.value.toSet() }
        fun reachable(module: String, kind: String): Set<String> {
            val seen = mutableSetOf<String>()
            val queue = ArrayDeque(exports[module to kind].orEmpty())
            while (queue.isNotEmpty()) {
                val next = queue.removeFirst()
                if (seen.add(next)) queue += exports[next to kind].orEmpty()
            }
            return seen
        }

        val leaks = mutableListOf<String>()
        val loadBearing = sortedMapOf("jvm" to 0, "android" to 0, "klib" to 0)
        var judged = 0
        all.groupBy { Triple(it.module, it.kind, it.dependency) }.toSortedMap(compareBy({ it.first }, { it.second }, { it.third }))
            .forEach { (key, rows) ->
                val (module, kind, dependency) = key
                val dependentDump = dump(module, kind) ?: return@forEach
                val dependencyDump = dump(dependency, kind) ?: return@forEach
                judged++
                val names = ApiLeakScanner.named(dependentDump, dependencyDump, kind == "klib")
                val internal = rows.filterNot { it.exported }
                if (internal.isEmpty()) {
                    // The mirror: this exported edge, read as `implementation`, would it red?
                    if (names.isNotEmpty()) loadBearing[kind] = loadBearing.getValue(kind) + 1
                    return@forEach
                }
                if (names.isEmpty()) return@forEach
                val others = all.filter { it.module == module && it.kind == kind && it.exported && it.dependency != dependency }
                    .map { it.dependency }.distinct().filter { dependency in reachable(it, kind) }
                val route = if (others.isEmpty()) "" else
                    "\n      Consumers compile today only because ${others.sorted().joinToString(" and ")} " +
                        (if (others.size == 1) "exports" else "export") +
                        " it; that does not excuse the declaration, see the guard's header."
                leaks += "$module → $dependency [$kind dump; not exported on " +
                    internal.joinToString(", ") { it.target } + "; declared in " +
                    internal.flatMap { it.configs }.distinct().sorted().joinToString(", ") + "]\n      " +
                    names.sorted().take(8).joinToString(", ") + (if (names.size > 8) ", … (${names.size} in all)" else "") +
                    route
            }
        if (missing.isNotEmpty()) {
            error(
                "forbidImplementationTypeInPublicApi expected these ABI dumps and found none, so it " +
                    "cannot judge the edges that need them (#3895). Run `./gradlew updateKotlinAbi` for " +
                    "the module, or teach the guard where its dump lives:\n  " + missing.joinToString("\n  "),
            )
        }
        if (unread.isNotEmpty()) {
            error(
                "forbidImplementationTypeInPublicApi cannot read these class declarations, so the types " +
                    "they declare would never count as named, and a leak of one would pass (#3895). Teach " +
                    "`ApiLeakScanner` the shape and add a self-test arm for it:\n  " +
                    unread.take(20).joinToString("\n  ") + if (unread.size > 20) "\n  … (${unread.size} in all)" else "",
            )
        }
        val blind = loadBearing.filterValues { it == 0 }.keys
        if (blind.isNotEmpty()) {
            error(
                "forbidImplementationTypeInPublicApi's positive control failed: no exported sibling edge's " +
                    "types appear in any $blind dump. Every real `api` edge read as `implementation` would " +
                    "then pass, so a real leak would too. The Gradle read returned no exported edges, or " +
                    "the dump reader no longer recognises that format (#3895). Census: $loadBearing.",
            )
        }
        if (leaks.isNotEmpty()) {
            error(
                "A module's public API names a class from a sibling module its published variant does not " +
                    "export, so that module's consumers cannot compile against it (#3895):\n  " +
                    leaks.joinToString("\n  ") +
                    "\n  THE FIX is `api(project(\"<dependency>\"))` in place of `implementation` (or " +
                    "`compileOnly`) in the source set named, so the dependency travels with the API that " +
                    "names it. If the type should not be public, make the declaration that names it " +
                    "internal and run `./gradlew updateKotlinAbi`.",
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${all.size} sibling edge(s) across ${all.map { it.module }.distinct().size} module(s), " +
                "$judged (module, dump, sibling) pair(s) judged, ${all.count { !it.exported }} unexported; " +
                "load-bearing exported edges per dump $loadBearing; positive control agreed on all " +
                "${ApiLeakScanner.arms} arms\n",
        )
    }
}

// Guard: keep `<!-- verbatim from <path>#<symbol> -->` doc citations true (#1792).
//
// Every fenced code block in `docs/`, `Writerside/` and any `<module>/module.md` that claims to be
// copied out of a compiled source carries an HTML citation comment naming that source. Dokka `@sample`
// blocks cannot rot — `src/commonSamples/` is compiled as part of `commonTest` — but a
// block that *quotes* a sample can, and did: an audit of the first 23 found 3 drifted
// (#1791, #1792). The failure is quiet and asymmetric: a block that says "verbatim" and
// isn't is worse than no citation at all, because a reader stops checking. This closes the
// asymmetry — a drifted or dangling citation now fails `check` the way a broken sample does.
//
// Two markers, two strengths:
//   <!-- verbatim  from … -->  the block must appear in the cited source, character for
//                             character, modulo indentation (the four modes below).
//   <!-- condensed from … -->  the block is deliberately abridged or reworded; only the
//                             cited path and symbol have to resolve.
// Both are checked for a dangling reference, so a renamed or deleted symbol fails the build
// instead of quietly becoming a lie — the second, smaller win here.
//
// Match modes, tried in order, each after dropping blank edges and de-indenting:
//   full       the whole cited declaration, including its leading @annotations
//   body       the declaration's body, braces stripped
//   bodySlice  a contiguous run of body lines
//   fullSlice  a contiguous run of declaration lines — also the whole-file mode, used by
//              the citations that name no #symbol
//   elided     ONLY if every mode above failed AND the citation names a #symbol: the block is
//              split on bare `// …` lines and each part must be a contiguous run of the source,
//              in order, non-overlapping, with at least one real line elided at every marker
//              (#1825)
// Where a declaration ENDS is found lexically by `declEnd`: brackets of all three kinds balanced, and
// no operator or leading `.`/`?:` chain saying the expression goes on (#3891). Its comment lists the
// shapes it does not parse; each ends a region early, which reds loudly, never late, which would let
// a block splice two declarations. A positive control checks it on every run.
// The slice modes are what let one long E2E test back three separate walkthrough blocks;
// the de-indent is what lets a chunk lifted from inside a nested scope sit flush in a doc;
// the annotation mode is what lets a doc quote `@Test fun …` as written. Anything looser —
// dropping the source's own comments, trimming an assertion message, rewording a line — is
// a condensation, not a quote. Relabel such a block `condensed from` rather than widening
// this list: a check loose enough to pass a paraphrase is not checking anything.
//
// The elided mode exists for one shape the contiguous modes cannot express: a class shell
// with some members left out, which is two slices plus a synthesised `}`. Before #1825 those
// blocks had to be relabelled `condensed`, which stopped checking them entirely — the weakest
// outcome available, since the drift they are likeliest to suffer (a member renamed, the
// shell changed) is precisely what then went unenforced. The marker ADDS an assertion rather
// than removing one: it says "source was omitted HERE", and the ordering, non-overlap and
// minimum-one-line-elided rules are what stop it degrading into "match anything from here
// on". It cannot launder a reordered, reworded or invented line — see matchElided.
//
// It also REQUIRES a #symbol. A symbol-less citation is matched against the whole file, and
// ordered multi-slice over a whole file would let a block draw its parts from two unrelated
// declarations and present them as one flow — every line real, every line in order, and the
// block still misrepresenting the source. That is the single thing the `verbatim` label exists
// to rule out, so it is rejected. Naming the declaration bounds the haystack to it. Note the
// residual, deliberate limit: for a CLASS-level citation the haystack is the whole class, so an
// elision there can still cross member boundaries — bounded by, and attributed to, the
// declaration actually being cited, which is what the citation claims to be showing.
//
// `docs/superpowers/` is exempt (`citationExempt` below). Those are frozen, dated planning
// artifacts whose citations are deliberately unresolved templates
// (`<!-- verbatim from <cited path>#… -->`). It is the one exemption, and it is enforced rather
// than implied: every OTHER markdown file in the tree must either be scanned or carry no citation
// at all, which is what stops #2256 from recurring one filename over.
val verifyDocCitations by tasks.registering {
    group = "verification"
    description = "Fails if a <!-- verbatim from … --> doc citation has drifted from, or dangles off, its source (#1792)."
    val docRoots = listOf(rootDir.resolve("docs"), rootDir.resolve("Writerside"))
        .filter(java.io.File::isDirectory)
    val srcRoots = subprojects.mapNotNull { it.projectDir.resolve("src").takeIf(java.io.File::isDirectory) }
    // Every root a CITED SOURCE may live in. A citation pointing outside these is rejected at
    // execution time (see the check in doLast) rather than being silently exempt from re-running —
    // so this list and the enforcement can never drift apart.
    val inputRoots = docRoots + srcRoots
    inputRoots.forEach { inputs.dir(it).withPathSensitivity(PathSensitivity.RELATIVE) }
    // The third scanned surface, and the one that is a citING file only — nothing cites a `.md`, so
    // it is an input without being an `inputRoots` entry. Declared as the same lazily-resolved set
    // `doLast` walks, per "Guard plumbing" above: without this the stamp would hold a `module.md`
    // citation UP-TO-DATE green after it had drifted, which is the half of #2256 that scanning
    // alone does not fix.
    val moduleDocs = moduleDocFiles()
    inputs.files(moduleDocs).withPropertyName("moduleDocs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The fourth: the root README, a citing file only, like `module.md`. `forbidUncitedDocCodeBlock`
    // counts its blocks (#2355) and tells the author to cite a new one, so this task has to accept and
    // check that citation. It is an input already, through `allMarkdown` below.
    val readme = rootDir.resolve("README.md")
    // EVERY markdown file in the tree — not to check it, but to prove nothing was missed. See the
    // unscanned-citation check in doLast: the four surfaces above are a *choice*, and a citation
    // written outside them is read by nobody. `**/build/**` is excluded because other tasks emit
    // `.md` there (119 of them), which would both be meaningless to check and make this task's
    // input overlap another's output; `.claude/worktrees/**` because ephemeral agent worktrees are
    // whole copies of the repo, `docs/` and all.
    //
    // `.superpowers/**` is GITIGNORED scratch — the subagent-driven-development workflow's ledger,
    // task briefs and review packages (#2411). It is excluded rather than added to `citationExempt`
    // because exemption means "considered and excused", and these files were never in the tree to
    // consider: nothing commits them, so CI never sees them and the failure lands only on the
    // machine that ran the workflow. A local-only red on a REQUIRED gate is the most expensive
    // shape a false red takes — it reads as "the build is broken on my machine", which is
    // unfalsifiable from CI.
    val allMarkdown = fileTree(rootDir) {
        include("**/*.md")
        exclude(
            "**/build/**",
            "**/.git/**",
            "**/.gradle/**",
            "**/node_modules/**",
            "**/.claude/worktrees/**",
            "**/.superpowers/**",
        )
    }
    inputs.files(allMarkdown).withPropertyName("allMarkdown")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Prefixes whose markdown may carry citation-shaped lines while being scanned by nobody. This is
    // the ONLY legitimate way to be unscanned and hold a citation, and it is deliberately one entry:
    // `docs/superpowers/` holds frozen, dated planning artifacts whose citations are unresolved
    // templates (`<!-- verbatim from <cited path>#… -->`). Consumed by BOTH the scan filter and the
    // unscanned-citation check, so "not scanned" and "allowed to be unscanned" cannot drift apart.
    val citationExempt = listOf("docs/superpowers/")
    val rootPath = rootDir
    // A stamp file so the task can be UP-TO-DATE: with inputs but no outputs Gradle has to
    // re-run it on every build, which is how a verification task earns a reputation for
    // slowing the build down and then gets deleted.
    val stampFile = layout.buildDirectory.file("doc-citations/verified.txt").get().asFile
    outputs.file(stampFile)
    outputs.cacheIf { true }
    doLast {
        val cite = Regex("""^<!--\s*(verbatim|condensed) from\s+(.+?)\s*-->$""")
        val symRefs = Regex("""#(`[^`]+`|[^\s#]+)""")
        // The elision marker (#1825): a BARE `// …` (or `// ...`) line, nothing else on it. Bare on
        // purpose — trailing prose would make it ambiguous with a real source comment, and the
        // marker has to be unmistakable to a reader as well as to this regex.
        val elision = Regex("""^//\s*(?:…|\.\.\.)$""")

        // 0-based indices of every line that sits INSIDE a fenced block, the fence delimiters
        // included (#2411). A citation marker is an HTML comment on its own line immediately
        // ABOVE a fence; the same text INSIDE one is a document showing the reader what a citation
        // looks like. Without this the two are indistinguishable, so a post-mortem, design note or
        // issue write-up that quotes the marker becomes a build failure, and the natural way out —
        // paraphrase the marker instead of quoting it — degrades the document to appease the
        // checker. `verifyModuleTable` skips fences for the same reason (a fenced example row is
        // not a module row); this brings the two into line. Same toggle the bare-range scan below
        // uses, so one file cannot be read as fenced by one check and unfenced by the other.
        fun fencedLines(lines: List<String>): Set<Int> {
            val inside = mutableSetOf<Int>()
            var open = false
            lines.forEachIndexed { n, line ->
                if (line.trim().startsWith("```")) {
                    inside += n
                    open = !open
                } else if (open) {
                    inside += n
                }
            }
            return inside
        }

        fun trimBlankEdges(ls: List<String>): List<String> =
            ls.map(String::trimEnd).dropWhile(String::isEmpty).dropLastWhile(String::isEmpty)

        fun dedent(ls: List<String>): List<String> {
            val pad = ls.filter(String::isNotBlank)
                .minOfOrNull { it.takeWhile(Char::isWhitespace).length } ?: 0
            return ls.map { if (it.isBlank()) "" else it.drop(pad) }
        }

        // The canonical form both sides are compared in: no blank edges, no common indent.
        fun canon(ls: List<String>): List<String> = dedent(trimBlankEdges(ls))

        // A "code-only" projection of a whole file: one output line per input line, with the
        // contents of comments and literals blanked out but the line count preserved (so an
        // index into this list is the same index into the raw lines). Locating a declaration
        // and balancing its brackets run over THIS list; the content comparison always runs
        // over the raw lines.
        //
        // Blanking comments is not a nicety. KDoc prose in this repo routinely carries braces
        // in inline code spans — e.g. `while (true) { delay(); ping() }` in
        // kuilt-liveness/.../AgentCookbookSamples.kt — and those sit *inside* cited regions.
        // Counting them would let an ordinary comment edit truncate a region (reporting drift
        // in a block nobody touched) or unbalance it outright.
        //
        // Handled: line comments, block comments/KDoc (multi-line, and nested, which Kotlin
        // permits), "…" strings, """…""" raw strings, '…' char literals, and `…` quoted
        // identifiers (a test named `fun \`closes the } group\`()` would otherwise miscount;
        // `declEnd` also skips a quoted name's `(` and `[`, which this keeps for `declStart`).
        // Known limits, none of which occurs in any cited file today: a `$`-template whose
        // braces span lines, and a declaration whose brackets genuinely do not balance — the
        // latter is reported honestly, with relabelling as the way forward.
        fun codeOnly(rawLines: List<String>): List<String> {
            var blockDepth = 0
            var inRaw = false
            return rawLines.map { line ->
                val sb = StringBuilder()
                var i = 0
                var inString = false
                var inChar = false
                var inTick = false
                var escaped = false
                while (i < line.length) {
                    val c = line[i]
                    val two = if (i + 1 < line.length) line.substring(i, i + 2) else ""
                    when {
                        inRaw -> {
                            if (line.startsWith("\"\"\"", i)) {
                                inRaw = false
                                i += 3
                                continue
                            }
                        }
                        blockDepth > 0 -> when {
                            two == "/*" -> { blockDepth++; i += 2; continue }
                            two == "*/" -> { blockDepth--; i += 2; continue }
                            else -> {}
                        }
                        inString -> when {
                            escaped -> escaped = false
                            c == '\\' -> escaped = true
                            c == '"' -> inString = false
                        }
                        inChar -> when {
                            escaped -> escaped = false
                            c == '\\' -> escaped = true
                            c == '\'' -> inChar = false
                        }
                        // A quoted identifier's text is preserved so declStart can still match
                        // it; only braces within are neutralised, so they cannot skew the count.
                        inTick -> {
                            if (c == '`') inTick = false
                            sb.append(if (c == '{' || c == '}') '_' else c)
                        }
                        line.startsWith("\"\"\"", i) -> { inRaw = true; i += 3; continue }
                        two == "//" -> return@map sb.toString()
                        two == "/*" -> { blockDepth++; i += 2; continue }
                        c == '"' -> inString = true
                        c == '\'' -> inChar = true
                        c == '`' -> { inTick = true; sb.append(c) }
                        else -> sb.append(c)
                    }
                    i++
                }
                sb.toString()
            }
        }

        // `codeLines` is always the codeOnly() projection — never the raw lines.
        fun declStart(codeLines: List<String>, symbol: String): Int {
            // Tolerates a type-parameter list and an extension receiver, and the backticks
            // a test-function name carries (`fun \`leader wins\`()`).
            val pat = Regex(
                """(?:^|\s)(?:fun|class|object|interface|val|var)\s+""" +
                    """(?:<[^>]*>\s*)?(?:[\w.<>?, ]*\.)?`?""" +
                    Regex.escape(symbol.trim('`')) + """`?\s*[(<:={]""",
            )
            return codeLines.indexOfFirst { pat.containsMatchIn(it) }
        }

        // Last line of the declaration; -1 if a bracket opened and never closed (#3891).
        //
        // A declaration ends at the first line where every `{`, `(` and `[` it opened is closed AND
        // nothing says the expression goes on: the line does not end in `=` or a binary operator,
        // and the next code line does not start with a token Kotlin lets lead a continuation line
        // (`.`, `?.`, `?:`, `&&`, `||`, `as`, `else`, `catch`, `finally`, or the `{` of a body
        // put on its own line). Counting only braces, as this did until #3891, ended
        // `fun f() = g(\n  x = h { 1 },\n)` at the lambda's `}`, ended a brace-free expression
        // body at its first line, and — the silent half — when such a body had no brace of its
        // own, ran on to the first brace AFTER it, so a block spanning two declarations passed.
        //
        // Why this is safe as a lexical count: it runs over `codeOnly`'s projection, which has
        // already blanked comments, string and char literals (so `'{'` and `"("` are gone), and
        // brackets inside a quoted name are skipped below, since codeOnly keeps that text for
        // `declStart`. What it does NOT parse, and which therefore ends a declaration early:
        // a braceless `if`/`when` condition whose branch starts on the next line, a line ending
        // in `,` or `:` at depth zero (a supertype list split across lines — refused because the
        // same shape is a constructor property, `val a: Int,`, which must end there), and a
        // property's `get()`/`set` on the line after it. Ending early is the deliberate bias:
        // a region cut SHORT reds loudly at the citation, with relabelling as the way out, while
        // a region run LONG passes silently and lets a block splice two declarations. `<` and
        // `>` are not operators here, because a line can legitimately end on a generic's `>`.
        fun declEnd(codeLines: List<String>, start: Int): Int {
            // `x++`/`x--` end a line without continuing it; every other operator here is binary.
            val trailingOps = Regex("""(?:=|(?<!\+)\+|(?<!-)-|\*|/|%|&&|\|\||\?:|\.)$""")
            val leadingOps = Regex("""^(?:\?\.|\?:|\.|&&|\|\||as\b|else\b|catch\b|finally\b|\{)""")
            var depth = 0
            var i = start
            while (i < codeLines.size) {
                var inTick = false
                for (c in codeLines[i]) {
                    when {
                        c == '`' -> inTick = !inTick
                        inTick -> {}
                        c == '{' || c == '(' || c == '[' -> depth++
                        c == '}' || c == ')' || c == ']' -> depth--
                    }
                }
                // Below zero, this line closed a bracket the declaration did not open: it was the
                // last thing in an enclosing scope (`val b: Int)` in a constructor), so it ends here.
                if (depth < 0) return i
                if (depth == 0) {
                    val next = (i + 1 until codeLines.size).firstOrNull { codeLines[it].isNotBlank() }
                    val continues = trailingOps.containsMatchIn(codeLines[i].trimEnd()) ||
                        (next != null && leadingOps.containsMatchIn(codeLines[next].trimStart()))
                    if (!continues) return i
                }
                i++
            }
            return if (depth > 0) -1 else codeLines.lastIndex
        }

        fun annotationStart(codeLines: List<String>, start: Int): Int {
            var i = start
            while (i > 0 && codeLines[i - 1].trimStart().startsWith("@")) i--
            return i
        }

        // First line index of the body (exclusive of the opening-brace line), or -1 if the
        // declaration has no body.
        fun bodyStart(codeLines: List<String>, start: Int, end: Int): Int {
            val open = (start..end).firstOrNull { codeLines[it].contains('{') } ?: return -1
            return if (open < end) open + 1 else -1
        }

        // Is `block` a contiguous run of `haystack`? Each candidate window is canonicalised
        // in its own right, so a chunk lifted from a nested scope matches when de-indented.
        fun isSliceOf(block: List<String>, haystack: List<String>): Boolean {
            if (block.isEmpty() || block.size > haystack.size) return false
            return (0..haystack.size - block.size).any { s ->
                canon(haystack.subList(s, s + block.size)) == block
            }
        }

        // Per cited symbol: the declaration region and (if any) its body, each with the 0-based
        // absolute line where it starts, so the failure diff can name a real line. `unbalanced` is
        // the first symbol whose extent could not be found. No symbols means the whole file.
        // Factored out of the main loop so the positive control below drives the same path.
        data class Regions(
            val decl: List<Pair<List<String>, Int>>,
            val body: List<Pair<List<String>, Int>>,
            val unbalanced: String?,
        )

        fun regionsOf(srcLines: List<String>, srcCode: List<String>, symbols: List<String>): Regions {
            if (symbols.isEmpty()) return Regions(listOf(srcLines to 0), emptyList(), null)
            val declRegions = mutableListOf<Pair<List<String>, Int>>()
            val bodyRegions = mutableListOf<Pair<List<String>, Int>>()
            for (symbol in symbols) {
                val s = declStart(srcCode, symbol)
                val e = declEnd(srcCode, s)
                if (e < 0) return Regions(declRegions, bodyRegions, symbol)
                val a = annotationStart(srcCode, s)
                declRegions += srcLines.subList(a, e + 1) to a
                val b = bodyStart(srcCode, s, e)
                if (b >= 0) bodyRegions += srcLines.subList(b, e) to b
            }
            return Regions(declRegions, bodyRegions, null)
        }

        // The four contiguous modes (full, body, bodySlice, fullSlice) over every region. A body
        // region is a sub-list of its own declaration region, so testing every body against the
        // block is the same verdict as pairing each body with its declaration.
        fun matchesContiguously(block: List<String>, regions: Regions): Boolean =
            regions.decl.any { (decl, _) -> canon(decl) == block || isSliceOf(block, decl) } ||
                regions.body.any { (body, _) -> body.isNotEmpty() && (canon(body) == block || isSliceOf(block, body)) }

        // The earliest index at or after `from` where `part` sits as a contiguous, canonicalised
        // run of `haystack`; -1 if there is none. Earliest-first is optimal for the ordered walk
        // below: placing a part as early as possible leaves the most room for the parts after it.
        fun sliceIndexOf(part: List<String>, haystack: List<String>, from: Int): Int {
            if (part.isEmpty() || part.size > haystack.size) return -1
            for (s in from..haystack.size - part.size) {
                if (canon(haystack.subList(s, s + part.size)) == part) return s
            }
            return -1
        }

        // Does this part consist of nothing but closing brackets? Such a part is the doc closing a
        // brace that the elided region also closes, and gets anchored to the region's own end (see
        // matchElided) instead of being allowed to match any stray `}` in between.
        fun isCloserOnly(part: List<String>): Boolean =
            part.isNotEmpty() && part.all { line -> line.isBlank() || line.trim().all { it in "}])" } }

        // Ordered, non-overlapping multi-slice match — what an elision marker buys, and the ONLY
        // thing it buys. Returns -1 on success, else the index of the part that could not be placed.
        //
        // Every part must still appear in the source contiguously and character-for-character; the
        // parts must appear in the same ORDER as the doc gives them; and consecutive parts may not
        // overlap or even abut — the search for part k+1 starts one line past the end of part k, so
        // the marker has to elide at least one real line. That last rule is what stops `// …` being
        // free slack: a marker between two adjacent regions is a lie (the block would have matched
        // contiguously without it) and is rejected rather than waved through.
        //
        // What a careless or malicious citation still CANNOT do: reorder lines, invent a line,
        // silently drop a line from inside a quoted run, or paraphrase anything. What it CAN do:
        // hide an arbitrary amount of source at each marker, and — because each part is
        // canonicalised in its own right, as everywhere else here — re-indent one part relative to
        // another. Hiding source is the whole point; if what is hidden matters to the reader, that
        // is a docs-review question, not something the checker can decide.
        fun matchElided(parts: List<List<String>>, haystack: List<String>): Int {
            var cursor = 0
            parts.forEachIndexed { k, part ->
                if (k == parts.lastIndex && k > 0 && isCloserOnly(part)) {
                    // Anchor a trailing all-closers part to the last non-blank lines of the region,
                    // so `}` proves the region's own closer rather than some inner one.
                    val end = haystack.indexOfLast(String::isNotBlank)
                    val s = end - part.size + 1
                    if (s < cursor || s < 0 || canon(haystack.subList(s, end + 1)) != part) return k
                    return -1
                }
                val s = sliceIndexOf(part, haystack, cursor)
                if (s < 0) return k
                cursor = s + part.size + 1 // +1 more so the marker after this part elides a real line
            }
            return -1
        }

        // Length-preserving normalisation, used only for the failure diff: the same de-indent
        // as `canon` but WITHOUT dropping blank edges, so a window's index maps 1:1 onto a raw
        // source line and the two sides never slip out of step (which is what produced
        // spurious "(past end of source)" rows).
        fun align(ls: List<String>): List<String> = dedent(ls.map(String::trimEnd))

        // Name the lines that moved, with context. Someone fixing a citation should not have
        // to re-derive what changed.
        fun showDiff(source: List<String>, doc: List<String>, atLine: Int): String {
            val span = maxOf(source.size, doc.size)
            val differing = (0 until span).filter { source.getOrNull(it) != doc.getOrNull(it) }
            if (differing.isEmpty()) return ""
            val show = (differing.first() - 2)..(differing.last() + 2)
            val sb = StringBuilder(
                "      closest match starts at source line $atLine; " +
                    "${differing.size} of $span lines differ:\n",
            )
            var elided = 0
            for (i in show.first.coerceAtLeast(0) until minOf(span, show.last + 1)) {
                val s = source.getOrNull(i)
                val d = doc.getOrNull(i)
                if (s == d) {
                    // Keep the report to one screen; long runs of agreement carry no signal.
                    if (differing.none { kotlin.math.abs(it - i) <= 2 }) {
                        elided++
                        continue
                    }
                    sb.append("          |  $s\n")
                } else {
                    if (elided > 0) {
                        sb.append("          … $elided identical line(s) …\n")
                        elided = 0
                    }
                    sb.append("        - source: ${s ?: "(past end of source)"}\n")
                    sb.append("        + doc:    ${d ?: "(past end of block)"}\n")
                }
            }
            return sb.toString()
        }

        // Diff the block against whichever stretch of source it most nearly matches, searching
        // EVERY candidate — each region's whole declaration and its body. Searching only one
        // shape is what made this useless for `full`/`fullSlice` citations: a block that quotes
        // the declaration (`@Test fun … { … }`) diffed against the body is offset by the
        // signature, so every line reads as changed and the one line that actually moved never
        // appears. `candidates` are (raw lines, 0-based absolute start line) pairs.
        fun bestDiff(block: List<String>, candidates: List<Pair<List<String>, Int>>): String {
            var bestScore = Int.MAX_VALUE
            var bestWindow: List<String> = emptyList()
            var bestLine = 0
            candidates.forEach { (raw, base) ->
                val hay = align(raw)
                val starts = if (block.size >= hay.size) listOf(0) else (0..hay.size - block.size).toList()
                starts.forEach { s ->
                    val window = hay.subList(s, minOf(s + block.size, hay.size))
                    val score = (0 until maxOf(window.size, block.size))
                        .count { window.getOrNull(it) != block.getOrNull(it) }
                    if (score < bestScore) {
                        bestScore = score
                        bestWindow = window
                        bestLine = base + s + 1
                    }
                }
            }
            return showDiff(bestWindow, block, bestLine)
        }

        fun exempt(f: java.io.File): Boolean {
            val rel = f.relativeTo(rootPath).invariantSeparatorsPath
            return citationExempt.any(rel::startsWith)
        }

        // ── Positive control for a declaration's extent (#3891), run before the tree is read ───
        // Each arm is a source, a cited symbol, a block, and whether a `verbatim` citation of that
        // block must pass. It runs through `codeOnly` → `declStart` → `declEnd` → `regionsOf` →
        // `matchesContiguously`, the path every real citation takes. The arms are two-sided on
        // purpose: a `declEnd` that ran to the end of the file would pass every "must pass" arm,
        // and one that returned the first line would pass every "must red" arm. A "must red" arm is
        // a block that runs on into the NEXT declaration — the silent failure, since a region cut
        // too SHORT reds loudly at its citation while one that runs too LONG lets a block splice
        // two declarations together and pass.
        val nextDecl = "\n\nfun next() {\n    println(\"next\")\n}\n"
        val blockBodied = "fun blockBodied(x: Int): Int {\n    val y = x + 1\n    return y * 2\n}"
        val multiLineSignature = "fun multiLineSignature(\n    a: Int,\n    b: Int,\n): Int {\n    return a + b\n}"
        // #3891's two probes, verbatim: a lambda inside a multi-line call, and no braces at all.
        val lambdaInCall = "fun probeReplicator(): Quilter = Quilter(\n    clock = MonotonicMillis { 1L },\n" +
            "    random = Random(0),\n)"
        val braceFree = "fun probeReplicator(): Quilter = Quilter(\n    clock = clock,\n    random = Random(0),\n)"
        val chained = "fun chained(): List<Int> = listOf(1, 2, 3)\n    .map { it * 2 }\n    .filter { it > 2 }"
        val trailingEquals = "fun trailingEquals(): Int =\n    42"
        val elvis = "fun elvis(x: Int?): Int = x\n    ?: 0"
        // Brackets that are not code: codeOnly blanks literals, so none of these may count.
        val bracketLiterals = "fun bracketLiterals(): List<Any> = listOf(\n    \"(\",\n    '[',\n    \"}\",\n    '{',\n)"
        // A quoted identifier keeps its text (declStart matches on it), so its brackets must not count.
        val tickedName = "fun `closes ( early`() = 1"
        data class ExtentArm(val name: String, val source: String, val symbol: String, val block: String, val passes: Boolean)
        val extentArms = listOf(
            ExtentArm("block body", blockBodied + nextDecl, "blockBodied", blockBodied, true),
            ExtentArm("block body, into the next declaration", blockBodied + nextDecl, "blockBodied", blockBodied + nextDecl, false),
            ExtentArm("multi-line signature, block body", multiLineSignature + nextDecl, "multiLineSignature", multiLineSignature, true),
            ExtentArm("lambda inside a multi-line call", lambdaInCall + nextDecl, "probeReplicator", lambdaInCall, true),
            ExtentArm("lambda inside a multi-line call, into the next declaration", lambdaInCall + nextDecl, "probeReplicator", lambdaInCall + nextDecl, false),
            ExtentArm("brace-free expression body, last in the file", braceFree + "\n", "probeReplicator", braceFree, true),
            ExtentArm("brace-free expression body, into the next declaration", braceFree + nextDecl, "probeReplicator", braceFree + nextDecl, false),
            ExtentArm("a `.` chain on the following lines", chained + nextDecl, "chained", chained, true),
            ExtentArm("a `.` chain, into the next declaration", chained + nextDecl, "chained", chained + nextDecl, false),
            ExtentArm("a line ending in `=`", trailingEquals + "\n\nval after = 1\n", "trailingEquals", trailingEquals, true),
            ExtentArm("an `?:` leading the next line", elvis + nextDecl, "elvis", elvis, true),
            ExtentArm("brackets inside string and char literals", bracketLiterals + nextDecl, "bracketLiterals", bracketLiterals, true),
            ExtentArm("brackets inside literals, into the next declaration", bracketLiterals + nextDecl, "bracketLiterals", bracketLiterals + nextDecl, false),
            ExtentArm("a bracket inside a quoted name", tickedName + nextDecl, "`closes ( early`", tickedName, true),
            ExtentArm("a bracket inside a quoted name, into the next declaration", tickedName + nextDecl, "`closes ( early`", tickedName + nextDecl, false),
        )
        val extentDisagreements = extentArms.mapNotNull { arm ->
            val srcLines = arm.source.lines()
            val srcCode = codeOnly(srcLines)
            if (declStart(srcCode, arm.symbol) < 0) return@mapNotNull "${arm.name} — symbol not found"
            val regions = regionsOf(srcLines, srcCode, listOf(arm.symbol))
            val verdict = regions.unbalanced == null && matchesContiguously(canon(arm.block.lines()), regions)
            if (verdict == arm.passes) {
                null
            } else {
                val extent = regions.decl.firstOrNull()?.first?.size ?: -1
                "${arm.name} — expected ${if (arm.passes) "pass" else "red"}, got " +
                    "${if (verdict) "pass" else "red"} (declaration extent: $extent lines)"
            }
        }
        if (extentDisagreements.isNotEmpty()) {
            error(
                "verifyDocCitations' declaration-extent logic (`declEnd`) disagrees with its own " +
                    "positive control (#3891), so its verdict on every cited declaration means " +
                    "nothing:\n  " + extentDisagreements.joinToString("\n  "),
            )
        }

        val mdFiles = (
            docRoots.flatMap { root ->
                root.walkTopDown().filter { f -> f.isFile && f.extension == "md" && !exempt(f) }
            } + moduleDocs.files + readme
            ).sortedBy { it.invariantSeparatorsPath }

        // ── Fence parity, checked BEFORE anything walks a fence ─────────────────────────────────
        // Every fence walk in this file is a parity toggle, and a parity toggle with an odd number
        // of delimiters does not merely mis-read one block — it inverts the rest of the FILE. The
        // consequence is the worst kind a guard can have, because all three failures are SILENT and
        // all three are green:
        //   * this task reads everything after the stray delimiter as fenced, so every citation
        //     below it is skipped and never content-checked;
        //   * `forbidUncitedDocCodeBlock` reads subsequent OPENING fences as closing ones, so the
        //     file's uncited count DROPS below its baseline — which that guard deliberately
        //     tolerates, since failing on a decrease would red-light the branch doing a sweep;
        //   * `verifyModuleDocLinks` simply stops looking.
        // So the parity check is hoisted here, ahead of `stowaways`, `lineRangeCites` and the main
        // scan, and run over a SUPERSET of what all three walk — otherwise the first spurious
        // failure a reader sees would be a bogus citation error rather than the real defect.
        // An unbalanced fence is a documentation bug in its own right (the rest of the page renders
        // as one code block), so failing on it costs nothing and is worth having on its own terms.
        val unbalanced = allMarkdown.files
            .asSequence()
            .filterNot(::exempt)
            .sortedBy { it.invariantSeparatorsPath }
            .mapNotNull { md ->
                var open = false
                var lastDelimiter = 0
                md.readLines().forEachIndexed { n, line ->
                    if (line.trim().startsWith("```")) {
                        open = !open
                        lastDelimiter = n + 1
                    }
                }
                if (open) "${md.relativeTo(rootPath).invariantSeparatorsPath}:$lastDelimiter" else null
            }
            .toList()
        if (unbalanced.isNotEmpty()) {
            error(
                "Markdown file(s) with an odd number of ``` fence delimiters. Every fence walk in " +
                    "the root build is a parity toggle, so one stray delimiter inverts the rest of " +
                    "the file: this task skips every citation below it, " +
                    "`forbidUncitedDocCodeBlock` reads later OPENING fences as closing ones and the " +
                    "file's count falls below baseline, and `verifyModuleDocLinks` stops looking. " +
                    "All three then pass, which is why this is checked rather than assumed. The " +
                    "line below is the LAST delimiter seen, i.e. the one left open:\n  " +
                    unbalanced.joinToString("\n  ") + "\n\n" +
                    "  THE FIX is to close the block, or delete the stray delimiter. The page is " +
                    "mis-rendering either way — everything after that line is showing as one code " +
                    "block.\n",
            )
        }

        // ── The citING side of the `inputRoots` check below ─────────────────────────────────────
        // That check refuses a citation whose cited SOURCE no declared input reaches, on the grounds
        // that a gate nothing invalidates goes green over drift. This is its twin, and it guards the
        // strictly worse case: a citation in a markdown file that is not in `mdFiles` is never read
        // at all. That was #2256 — and fixing it for `module.md` alone would have left the identical
        // failure one filename over, since `kuilt-test/README.md`, `examples/README.md` and
        // `.claude/skills/kuilt-primitives/SKILL.md` are no more scanned than a `module.md` was.
        //
        // The check is deliberately cheap and structural: it does not verify these blocks, it
        // refuses to let one exist unverified. The remedy is to move the block onto a scanned
        // surface or widen the scan — exemption is the last resort, and named as such.
        val scannedPaths = mdFiles.mapTo(mutableSetOf()) { it.invariantSeparatorsPath }
        val stowaways = allMarkdown.files
            .asSequence()
            .filterNot { it.invariantSeparatorsPath in scannedPaths || exempt(it) }
            .sortedBy { it.invariantSeparatorsPath }
            .mapNotNull { md ->
                val lines = md.readLines()
                val fenced = fencedLines(lines)
                lines.asSequence().withIndex()
                    .firstOrNull { (n, line) -> n !in fenced && cite.matchEntire(line.trim()) != null }
                    ?.let { (n, line) ->
                        "${md.relativeTo(rootPath).invariantSeparatorsPath}:${n + 1}\n      ${line.trim()}"
                    }
            }
            .toList()
        if (stowaways.isNotEmpty()) {
            error(
                "Doc citation(s) in markdown this task does not scan (#2256). An unscanned citation " +
                    "is not a weaker check — it is no check at all, and it passes by never being " +
                    "looked at:\n\n" + stowaways.joinToString("\n\n") + "\n\n" +
                    "Scanned: README.md, docs/, Writerside/, and every <subproject>/module.md. Move the block " +
                    "onto one of those surfaces, or widen the scanned set in build.gradle.kts. Add " +
                    "the file to `citationExempt` there ONLY if the line is a deliberately " +
                    "unresolved template — that exempts it from checking for good.\n",
            )
        }

        // ── The OTHER way to cite nothing: a bare line range ───────────────────────────────────
        // `stowaways` above catches a real citation on a surface nobody reads. This catches a block
        // that never carried a citation in the first place, because its provenance was written as a
        // source comment instead: `// kuilt-tcp/src/.../TcpConformanceTest.kt:34-64`. That shape is
        // invisible to every check in this task, and it rots the moment any line ABOVE the cited
        // range moves — silently, since a line number carries no signal about what it pointed at.
        //
        // Not hypothetical: `docs/extending-fabrics.md` carried 15 of them and 13 were already wrong
        // when #2281 swept them, three quoting API that no longer existed at all (a
        // `PreambleStrippedConnection` deleted from the tree, and two signatures whose parameters had
        // changed). One had been broken by a PR that merely deleted a line inside the cited range.
        //
        // The remedy is always the same and is never a better line number: name the declaration, and
        // let the two markers above content-check it. So this refuses the shape rather than teaching
        // the task to resolve it — a resolvable line range would confirm the range is IN BOUNDS,
        // which is not the property anyone wants; the property is that the block still quotes the
        // thing it claims to quote, and only a `#symbol` can express that.
        //
        // Scoped to the first non-blank line of a fenced block — the citation slot. A line range in
        // running prose ("`ControlPlane.kt:417-450`", common in the design docs) is a pointer, not a
        // claim that a quoted block is faithful, so it is deliberately out of scope.
        //
        // The line range is OPTIONAL, because dropping it is the tempting half-fix: a reader who is
        // told the number rots deletes the number and leaves `// kuilt-core/src/.../Handshaking.kt`,
        // which no longer rots but still checks nothing — the block underneath may drift as freely
        // as it ever did. Both spellings are the same defect, so both are refused.
        //
        // A directory separator is what separates a provenance claim from an instructional label:
        // `// build.gradle.kts` and `// settings.gradle.kts` head the copy-this-into-your-project
        // blocks in README.md, PUBLISHING.md and the Writerside install topics, and name a file in
        // the READER's project, not one in this repo. Requiring a `/` excludes all 11 of them and
        // leaves the baseline at zero; matching a bare filename would have made this guard's first
        // act a false accusation against the install docs.
        val bareRange = Regex("""^//\s*\S+/\S+\.(?:kt|kts|java|swift)(?:\s*:\s*\d+(?:-\d+)?)?\s*$""")
        val lineRangeCites = allMarkdown.files
            .asSequence()
            .filterNot(::exempt)
            .sortedBy { it.invariantSeparatorsPath }
            .flatMap { md ->
                val lines = md.readLines()
                var inFence = false
                var atBlockStart = false
                lines.asSequence().withIndex().mapNotNull { (n, line) ->
                    val t = line.trim()
                    when {
                        t.startsWith("```") -> {
                            inFence = !inFence
                            atBlockStart = inFence
                            null
                        }
                        inFence && atBlockStart && t.isNotEmpty() -> {
                            atBlockStart = false
                            if (bareRange.matches(t)) {
                                "${md.relativeTo(rootPath).invariantSeparatorsPath}:${n + 1}\n      $t"
                            } else {
                                null
                            }
                        }
                        else -> null
                    }
                }
            }
            .toList()
        if (lineRangeCites.isNotEmpty()) {
            error(
                "Fenced block(s) whose provenance is a bare source-path comment (#2281). No check in " +
                    "this task can see one, so the block underneath may drift freely — and with a line " +
                    "number it is worse, since that is wrong after any edit above it and says nothing " +
                    "about WHAT it pointed at:\n\n" +
                    lineRangeCites.joinToString("\n\n") + "\n\n" +
                    "Replace the comment with a citation naming the declaration:\n" +
                    "      <!-- verbatim from <path>#<symbol> -->\n" +
                    "Leave the middle out with a bare `// …` line if the block is an abridged shell; " +
                    "use `<!-- condensed from <path>#<symbol> -->` ONLY if the block cannot be a " +
                    "literal quote — that exempts it from content checking for good.\n",
            )
        }

        // Cited source files, parsed once each — several citations share one file.
        val codeCache = mutableMapOf<java.io.File, Pair<List<String>, List<String>>>()
        fun loadSource(f: java.io.File): Pair<List<String>, List<String>> =
            codeCache.getOrPut(f) { f.readLines().let { raw -> raw to codeOnly(raw) } }

        val failures = mutableListOf<String>()
        var checked = 0

        mdFiles.forEach { md ->
            val lines = md.readLines()
            // Same reason as `stowaways` above (#2411): a marker quoted inside a fence is an
            // illustration, not a citation. On a SCANNED surface reading it as one is worse than a
            // false accusation — the loop would then hunt for "the next fenced block", find the
            // enclosing fence's own closing delimiter, and content-check whatever followed it.
            val fencedHere = fencedLines(lines)
            var i = 0
            while (i < lines.size) {
                val m = if (i in fencedHere) null else cite.matchEntire(lines[i].trim())
                if (m == null) {
                    i++
                    continue
                }
                val kind = m.groupValues[1]
                val payload = m.groupValues[2]
                val where = "${md.relativeTo(rootPath).invariantSeparatorsPath}:${i + 1}"
                val label = "<!-- $kind from $payload -->"
                val path = payload.substringBefore('#').trim()
                val symbols = symRefs.findAll(payload).map { it.groupValues[1] }.toList()

                // The block this citation is attached to: the next fenced region.
                var open = i + 1
                while (open < lines.size && lines[open].isBlank()) open++
                val fenced = open < lines.size && lines[open].trimStart().startsWith("```")
                var blockRaw = emptyList<String>()
                if (fenced) {
                    var close = open + 1
                    while (close < lines.size && lines[close].trim() != "```") close++
                    blockRaw = lines.subList(open + 1, minOf(close, lines.size))
                    i = close + 1
                } else {
                    i++
                }
                checked++

                if (!fenced) {
                    failures += "$where\n      $label\n      citation is not followed by a fenced code " +
                        "block, so it cites nothing. Attach it to the block it describes, or delete it."
                    continue
                }
                val srcFile = rootPath.resolve(path)
                if (!srcFile.isFile) {
                    failures += "$where\n      $label\n      cited file does not exist: $path"
                    continue
                }
                // A cited file outside every declared input root would resolve here at execution
                // time but never invalidate the task — leaving a REQUIRED gate green over a
                // drifted citation. That silent pass is the worst failure this task could have,
                // so it is a loud failure instead. `build-logic/` is the live example: an
                // included build, not a subproject, so its sources are not an input. The markdown
                // inputs count too, or this message would state something false about a cited
                // `module.md` — which IS an input, just not via a root.
                if (inputRoots.none { srcFile.startsWith(it) } && srcFile !in allMarkdown.files) {
                    failures += "$where\n      $label\n      cited file is outside every declared task " +
                        "input root, so editing it would NOT re-run this check — a drifted citation " +
                        "would stay green: $path\n      Add its root to verifyDocCitations' inputs " +
                        "(see build.gradle.kts) before citing it."
                    continue
                }
                val (srcLines, srcCode) = loadSource(srcFile)
                val dangling = symbols.filter { declStart(srcCode, it) < 0 }
                if (dangling.isNotEmpty()) {
                    failures += "$where\n      $label\n      cited symbol not found in $path: " +
                        dangling.joinToString(", ") +
                        "\n      Renamed or deleted? Point the citation at the new name, or restore the symbol."
                    continue
                }
                // A condensed block is checked for existence only — the whole point of the
                // weaker marker is that its content is deliberately not a quote. Placed BEFORE
                // bracket balancing so that relabelling is always an available way forward: if the
                // region cannot be delimited, `condensed from` still gets the author unstuck.
                if (kind == "condensed") continue

                val block = canon(blockRaw)
                if (block.isEmpty()) {
                    failures += "$where\n      $label\n      the fenced block is empty"
                    continue
                }

                val regions = regionsOf(srcLines, srcCode, symbols)
                val declRegions = regions.decl
                val bodyRegions = regions.body
                val unbalanced = regions.unbalanced
                if (unbalanced != null) {
                    failures += "$where\n      $label\n      could not delimit `$unbalanced` in $path: " +
                        "its brackets do not balance, so the citation cannot be verified. This is a limit " +
                        "of the checker, not necessarily a defect in the source.\n      Relabel the " +
                        "citation `<!-- condensed from $payload -->` to record it as unverified, and " +
                        "please report the declaration that broke it."
                    continue
                }

                val matched = matchesContiguously(block, regions)
                val candidates = declRegions + bodyRegions
                // Elision fallback (#1825). Reached ONLY after every contiguous mode above has
                // failed, which makes it strictly additive: no citation that passes today can start
                // failing because of it, and a source that genuinely contains a `// …` line is still
                // matched literally first.
                val parts = if (matched) emptyList() else block
                    .fold(mutableListOf(mutableListOf<String>())) { acc, line ->
                        if (elision.matches(line.trim())) acc.add(mutableListOf()) else acc.last().add(line)
                        acc
                    }.map { canon(it) }
                val elided = !matched && parts.size > 1
                val elidedResults = if (elided && symbols.isNotEmpty() && parts.none(List<String>::isEmpty)) {
                    candidates.map { matchElided(parts, it.first) }
                } else {
                    emptyList()
                }
                if (elided && parts.any(List<String>::isEmpty)) {
                    failures += "$where\n      $label\n      an elision marker (`// …`) must sit " +
                        "BETWEEN two quoted regions — one at the start or end of the block, or two " +
                        "in a row, elides everything on one side and asserts nothing.\n      Quote " +
                        "the lines around it, or drop the marker and let the block match as a " +
                        "contiguous slice."
                } else if (elided && symbols.isEmpty()) {
                    // Without a #symbol the haystack is the WHOLE FILE, and ordered multi-slice over a
                    // whole file lets a block present lines from two unrelated declarations as one
                    // flow — e.g. a `require(...)` from one function above a field assignment from
                    // another, reading as if the first guarded the second. Every line would be real
                    // and in order, and the block would still misrepresent the source, which is the
                    // one thing `verbatim` exists to rule out. Naming the declaration bounds the
                    // haystack to it, so a cross-declaration splice is unrepresentable.
                    failures += "$where\n      $label\n      this block uses an elision marker " +
                        "(`// …`) but the citation names no `#symbol`, so it would be matched against " +
                        "the whole file — which would let the block splice lines from two unrelated " +
                        "declarations into one apparent flow.\n      Name the declaration the block " +
                        "comes from (`<!-- verbatim from $path#<symbol> -->`), or drop the marker and " +
                        "quote a contiguous run."
                } else if (elidedResults.isNotEmpty() && elidedResults.none { it < 0 }) {
                    // Report against the candidate that got FURTHEST before failing — the one the
                    // author most likely meant.
                    val failedPart = elidedResults.max()
                    // The likeliest authoring mistake is not drift but ORDER — parts quoted out of
                    // source order, or a marker between two adjacent lines that elides nothing. In
                    // both the part is present and a line-by-line diff is noise, so say what is
                    // actually wrong instead.
                    val strayAt = candidates.firstNotNullOfOrNull { (raw, base) ->
                        sliceIndexOf(parts[failedPart], raw, 0).takeIf { it >= 0 }?.let { base + it + 1 }
                    }
                    failures += "$where\n      $label\n      the block does not appear in the cited " +
                        "source: part ${failedPart + 1} of ${parts.size} (the lines " +
                        (if (failedPart == 0) "before the first `// …`" else "after `// …` #$failedPart") +
                        ") is not there, in order, after the part before it.\n" +
                        if (strayAt != null) {
                            "      That part IS in $path, at line $strayAt — just not after the part " +
                                "it is quoted below. Parts must appear in source order, and each " +
                                "`// …` must elide at least one real line (a marker between two " +
                                "adjacent lines asserts an omission that did not happen). Reorder " +
                                "the block to match the source, or drop the marker."
                        } else {
                            bestDiff(parts[failedPart], candidates) +
                                "      Each part must still be a contiguous, character-for-character " +
                                "run of $path, and `// …` must elide at least one real line. Re-copy " +
                                "the part that moved."
                        }
                } else if (!matched && elidedResults.isEmpty()) {
                    val widest = candidates.maxOf { canon(it.first).size }
                    failures += "$where\n      $label\n      the block (${block.size} lines) does not " +
                        "appear in the cited source (up to $widest lines) in any accepted form.\n" +
                        bestDiff(block, candidates) +
                        "      Re-copy the block from $path, or mark an omitted region with a bare " +
                        "`// …` line. Relabel the citation " +
                        "`<!-- condensed from $payload -->` only if the block cannot be a literal " +
                        "quote — that exempts it from content checking for good."
                }
            }
        }

        if (failures.isNotEmpty()) {
            error(
                "Doc citation(s) out of sync with the source they name (#1792). A block labelled " +
                    "`verbatim from` must still appear in that source:\n\n" +
                    failures.joinToString("\n\n") + "\n",
            )
        }
        stampFile.parentFile.mkdirs()
        stampFile.writeText(
            "verified $checked citations across ${mdFiles.size} markdown files; " +
                "declaration-extent positive control agreed on all ${extentArms.size} arms\n",
        )
        logger.info("verifyDocCitations: $checked citations across ${mdFiles.size} markdown files")
    }
}

// Guard: a code block in a LIVE REFERENCE doc must carry a provenance marker, on a per-file count
// ratchet that only ever moves down (#2583).
//
// WHAT THIS IS FOR. `verifyDocCitations` above is strong but opt-in: it checks a block only once
// somebody has written a citation over it. A block with NO marker at all is invisible to it — and
// that is the larger set. The live instance: #2573 edited the `handshaking()` block in
// `docs/extending-fabrics.md` to add the new `policy` argument, and silently dropped the four-line
// self-connection guard (`require(remoteId != selfId)`, #1488) while doing it. The published doc
// showed a `handshaking()` that cannot refuse a self-connection, on the page a fabric author reads
// to write a fabric. Nothing could have caught it: the block's provenance was a bare source-path
// comment, so no check in this file was looking at it. #2578 forbade that particular shape; this
// closes the wider one — a block with no provenance at all.
//
// WHY A RATCHET AND NOT A SWEEP. 173 blocks were uncited when this landed and MANY of them are
// legitimately illustrative: a consumer's `build.gradle.kts`, a sketch of a type the reader will
// write, pseudo-code for a design that does not exist yet. Forcing a citation onto those would push
// people to `condensed from`, which is a ONE-WAY DOOR — that block is never content-checked again.
// That trades a visible gap for an invisible one, which is strictly worse. So the baseline records
// today's count per file, a NEW uncited block fails, and the 173 get swept opportunistically by
// whoever is already editing a file. A file swept to zero loses its entry and is locked at zero.
//
// WHAT COUNTS. A fenced block whose language is `kotlin`, `java` or `swift` — the languages whose
// content can drift against a compiled source in this repo. `bash`, `text`, `toml`, `yaml` and the
// rest are deliberately out: a shell incantation has no declaration to cite. A block is CITED when
// the nearest preceding non-blank line is a `verbatim from` / `condensed from` marker, which is
// exactly the attachment rule `verifyDocCitations` enforces, so the two cannot disagree about which
// block a marker covers.
//
// WHAT IS EXEMPT, and why it is by PATH and commented rather than incidental: `docs/plans/`,
// `docs/superpowers/plans/` and `docs/superpowers/specs/` are frozen, dated snapshots of a moment.
// Their blocks are supposed to quote an API as it stood, or as it was proposed and never built;
// content-checking them against today's source would be checking the wrong claim. The stale
// direction is checked below — a prefix that no longer matches any file fails, so an exemption
// cannot outlive the directory it was written for.
val uncitedDocBlockExempt = listOf("docs/plans/", "docs/superpowers/plans/", "docs/superpowers/specs/")

val forbidUncitedDocCodeBlock by tasks.registering {
    group = "verification"
    description = "Fails when a live reference doc gains a Kotlin/Java/Swift code block with no `verbatim from`/`condensed from` provenance, on a per-file count ratchet (#2583)."
    val docRoots = listOf(rootDir.resolve("docs"), rootDir.resolve("Writerside"))
        .filter(java.io.File::isDirectory)
    // See "Guard plumbing" above. The verdict is a function of file PATHS (the baseline keys and
    // the exemption's staleness check) and file CONTENTS, both captured by a RELATIVE fingerprint.
    // The declared set is the UNFILTERED one, so a file entering or leaving the exemption
    // invalidates a cached success too.
    val scannedDocs = objects.fileCollection()
    // `module.md` too, through the SAME provider `verifyDocCitations` uses. #2256 extended that
    // guard to these files and `moduleDocFiles()`' KDoc records the property it bought — "one
    // provider, two guards: the set of files they cover is now the same object". Scanning
    // `docs/` + `Writerside/` alone would re-open that divergence, and re-open it on the surface
    // where it costs most: `module.md` is Dokka `includes`, so it is the first page a reader meets
    // a module through, it is published under `/api/`, and it is the one doc surface a consumer
    // cannot route around.
    scannedDocs.from(moduleDocFiles())
    scannedDocs.from(
        fileTree(rootDir) {
            // The root README (#2355), the first page of all. `verifyDocCitations` scans it too, so a
            // citation added there to satisfy this guard is content-checked.
            include("README.md")
            docRoots.forEach { include("${it.relativeTo(rootDir).invariantSeparatorsPath}/**/*.md") }
            // `**/build/**` for `verifyDocCitations`' reason and for #2411's: a generated `.md`
            // under a GITIGNORED build directory would be meaningless to check, would make this
            // task's input overlap another's output, and — the expensive half — would red only on
            // the machine that generated it, never in CI. Nothing writes there today; the exclusion
            // is what keeps that from having to stay true.
            exclude("**/build/**")
        },
    )
    inputs.files(scannedDocs).withPropertyName("referenceDocs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stamp = layout.buildDirectory.file("verification/forbid-uncited-doc-code-block.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    val exempt = uncitedDocBlockExempt
    // The baseline MUST stay a literal here, for `forbidNotNullAssertionInUnresolvedSource`'s
    // reason: it is covered by the cache key only because it is folded into the task-action
    // implementation hash, so moving it to `gradle.properties` or a resource would silently drop it
    // out and reintroduce the stale-green class the stamps exist to prevent.
    //
    // Counts as of #2583 — 202 uncited blocks across 57 files in the live reference set: 173 in
    // `docs/` + `Writerside/`, plus the 29 across 11 `module.md` files that the first cut of this
    // guard did not scan at all. DERIVED BY RUNNING THIS GUARD WITH THE MAP EMPTIED, not by
    // trusting a clean run: a guard with a bug that makes it match nothing produces an empty
    // violation list that is indistinguishable from a clean repo. Regenerate the same way after a
    // sweep.
    val baseline = mapOf(
        // The quick start, and three build-file snippets that belong to the reader's project (#2355).
        "README.md" to 4,
        "docs/adr-001-conformance-suite-two-loom.md" to 3,
        "docs/adr-002-weave-rendezvous.md" to 3,
        "docs/adr-003-addendum-causal-stability-barrier.md" to 2,
        "docs/adr-003-rga-tombstone-gc-history-windowing.md" to 5,
        "docs/adr-005-per-peer-bonjour-instance-name.md" to 4,
        // Two deliberately-WRONG anti-pattern blocks — the `sendTo(selfId)` loop and the
        // check-then-set state write. Neither can cite a compiled sample: they exist to show the
        // bug, and a sample that contained them would be a sample of broken code. See #2630.
        "docs/architecture.md" to 1,
        "docs/extending-fabrics.md" to 2,
        "docs/fabric-delivery-backpressure-design.md" to 2,
        "docs/fabric-delivery-backpressure-plan.md" to 10,
        "docs/gamehosted-bootstrap-design.md" to 4,
        "docs/gossip-mesh-design.md" to 1,
        "docs/heddle-design.md" to 9,
        "docs/heddle-ledger-design.md" to 1,
        "docs/host-election-design.md" to 1,
        "docs/hosted-game-hub-replication-plan.md" to 12,
        "docs/log-capture-and-extraction.md" to 3,
        "docs/nw-transport-design.md" to 1,
        "docs/offline-otel.md" to 1,
        "docs/op-log-crdt-compaction.md" to 2,
        "docs/testing-coroutine-determinism.md" to 1,
        "docs/testing.md" to 2,
        "docs/usage.md" to 23,
        "docs/warp-op-autoregistration.md" to 4,
        "docs/warp-vision.md" to 4,
        "Writerside/topics/cluster-server-client.md" to 2,
        "Writerside/topics/contract.md" to 10,
        "Writerside/topics/crdt-custom.md" to 5,
        "Writerside/topics/crdt-orset.md" to 1,
        "Writerside/topics/crdt-overview.md" to 3,
        "Writerside/topics/crdt-quilter.md" to 1,
        "Writerside/topics/crdt-rga.md" to 1,
        "Writerside/topics/fabric-kit.md" to 6,
        "Writerside/topics/fabrics.md" to 5,
        "Writerside/topics/game-bootstrap.md" to 6,
        "Writerside/topics/getting-started.md" to 10,
        "Writerside/topics/install.md" to 4,
        "Writerside/topics/log-capture.md" to 1,
        "Writerside/topics/multipath.md" to 4,
        "Writerside/topics/nw.md" to 2,
        "Writerside/topics/partial-mesh.md" to 1,
        "Writerside/topics/picking-a-host.md" to 1,
        "Writerside/topics/quick-start.md" to 3,
        "Writerside/topics/raft.md" to 3,
        "Writerside/topics/warp-compiler.md" to 1,
        // `module.md` — Dokka `includes`, the most-published doc surface in the repo (#2615 review).
        "kuilt-cluster/module.md" to 2,
        "kuilt-core/module.md" to 2,
        "kuilt-game/module.md" to 7,
        "kuilt-nw/module.md" to 1,
        "kuilt-otel-logging/module.md" to 2,
        "kuilt-otel-tap/module.md" to 3,
        "kuilt-otel/module.md" to 1,
        "kuilt-quilter/module.md" to 1,
        "kuilt-store/module.md" to 1,
        "kuilt-warp-compiler/module.md" to 1,
        "kuilt-warp/module.md" to 8,
    )
    doLast {
        val cite = Regex("""^<!--\s*(?:verbatim|condensed) from\s+.+?\s*-->$""")
        val checkedLanguages = setOf("kotlin", "java", "swift")
        val all = scannedDocs.files.sortedBy { it.invariantSeparatorsPath }
        val scanned = all.filterNot { f ->
            val rel = f.relativeTo(rootPath).invariantSeparatorsPath
            exempt.any(rel::startsWith)
        }
        // The exemption's stale direction, mirroring `commonTierSourceSets`' check on the sibling
        // guard: a prefix matching nothing left in the tree has stopped excusing anything and has
        // become a claim about a directory that is not there — which would then silently exempt
        // whatever next lands on that path.
        val staleExempt = exempt.filter { prefix ->
            all.none { it.relativeTo(rootPath).invariantSeparatorsPath.startsWith(prefix) }
        }
        if (staleExempt.isNotEmpty()) {
            error(
                "`uncitedDocBlockExempt` excuses ${staleExempt.joinToString(", ")} from this guard " +
                    "because those are frozen, dated planning snapshots, and no markdown lives " +
                    "there any more — the entry has become a claim about a directory that is not " +
                    "in the tree, and would exempt whatever next lands on that path.\n" +
                    "  THE FIX is to delete the entry, then re-run and cite whatever it was hiding.",
            )
        }

        // Checked blocks, the 1-based lines of the uncited ones, and whether a fence was left open.
        fun walk(lines: List<String>): Triple<Int, List<Int>, Boolean> {
            var checked = 0
            val uncited = mutableListOf<Int>()
            var open = false
            lines.forEachIndexed { n, line ->
                val t = line.trim()
                if (!t.startsWith("```")) return@forEachIndexed
                if (open) {
                    open = false
                    return@forEachIndexed
                }
                open = true
                val language = t.removePrefix("```").trim().substringBefore(' ').lowercase()
                if (language !in checkedLanguages) return@forEachIndexed
                checked++
                // The attachment rule, identical to `verifyDocCitations`': the marker is the
                // nearest preceding NON-BLANK line. Anything else — a marker three paragraphs up,
                // a marker under the fence — is not a citation of this block, and reading it as
                // one is how a guard goes quietly vacuous.
                var m = n - 1
                while (m >= 0 && lines[m].isBlank()) m--
                if (m >= 0 && cite.matches(lines[m].trim())) return@forEachIndexed
                uncited += n + 1
            }
            return Triple(checked, uncited, open)
        }

        // Positive control. A walk that matches nothing finds 0 blocks in every file, and this ratchet
        // tolerates a decrease, so it would pass. The four blocks are uncited, cited, cited too far
        // away and not code, and only the first and third may count.
        val control = walk(
            listOf(
                "```kotlin", "val a = 1", "```",
                "<!-- verbatim from a/B.kt#c -->", "", "```kotlin", "val b = 1", "```",
                "<!-- verbatim from a/B.kt#c -->", "prose", "```swift", "let c = 1", "```",
                "```bash", "ls", "```",
            ),
        )
        if (control != Triple(3, listOf(1, 11), false)) {
            error(
                "forbidUncitedDocCodeBlock's own positive control read $control, not 3 checked blocks with " +
                    "lines 1 and 11 uncited, so its verdict on every doc means nothing. Fix `walk`.",
            )
        }

        var total = 0
        val found = sortedMapOf<String, Int>()
        val firstSite = mutableMapOf<String, String>()
        scanned.forEach { md ->
            val rel = md.relativeTo(rootPath).invariantSeparatorsPath
            val (checked, uncited, open) = walk(md.readText().lines())
            total += checked
            if (uncited.isNotEmpty()) {
                found[rel] = uncited.size
                firstSite[rel] = "$rel:${uncited.first()}"
            }
            // Parity, asserted rather than assumed. An odd number of delimiters makes this walk
            // read subsequent OPENING fences as closing ones, so the file's count falls — and a
            // DECREASE is exactly what the ratchet below tolerates, so the guard would go quiet
            // and stay green. That is the failure this whole file is written to prevent.
            if (open) {
                error(
                    "$rel has an odd number of ``` fence delimiters, so this walk reads later " +
                        "opening fences as closing ones and undercounts the file. The count would " +
                        "then fall BELOW its baseline, which this ratchet tolerates by design — so " +
                        "the guard goes quiet and passes.\n" +
                        "  THE FIX is to close the block or delete the stray delimiter; the page is " +
                        "mis-rendering as one code block either way.",
                )
            }
        }

        // The baseline's own stale direction — a key naming a file that is no longer scanned
        // (deleted, renamed, or moved under an exemption). That entry has stopped grandfathering
        // anything, and left in place it would silently absorb a future file of the same name.
        // A mere DECREASE is tolerated, for `forbidTightRunTestTimeout`'s reason: failing on one
        // would red-light the branch doing the sweeping.
        val scannedPaths = scanned.mapTo(mutableSetOf()) { it.relativeTo(rootPath).invariantSeparatorsPath }
        val dangling = baseline.keys.filterNot { it in scannedPaths }.sorted()
        if (dangling.isNotEmpty()) {
            error(
                "Uncited-doc-block baseline entr(ies) naming a file this guard no longer scans " +
                    "(#2583). The entry grandfathers nothing and would absorb whatever next takes " +
                    "that path:\n  " + dangling.joinToString("\n  ") + "\n\n" +
                    "  THE FIX is to delete the entry from `baseline` in build.gradle.kts.",
            )
        }

        val over = found.filter { (path, count) -> count > (baseline[path] ?: 0) }
        if (over.isNotEmpty()) {
            error(
                "Uncited code block(s) in live reference docs (#2583). A Kotlin/Java/Swift block " +
                    "with no provenance marker is content-checked by nobody, so it drifts silently " +
                    "against the API it shows — which is exactly how the published " +
                    "`handshaking()` lost its self-connection guard:\n\n" +
                    over.entries.joinToString("\n") { (path, count) ->
                        val was = baseline[path]
                        val where = firstSite[path] ?: path
                        "  $path — ${was?.let { "baseline $it" } ?: "no baseline (new to the ratchet)"}, " +
                            "now $count (first uncited block at $where)"
                    } + "\n\n" +
                    "Attach a citation to the new block:\n" +
                    "      <!-- verbatim from <path>#<symbol> -->\n" +
                    "Use `<!-- condensed from <path>#<symbol> -->` ONLY if the block cannot be a " +
                    "literal quote — that exempts it from content checking for good, which is why " +
                    "it is not the default way past this.\n" +
                    "Do NOT raise the baseline in `build.gradle.kts`. It only moves down: sweep the " +
                    "file and lower or delete its entry. An illustrative block that cites nothing " +
                    "real — a consumer's build file, a type the reader will write — belongs in a " +
                    "non-code fence, or the file belongs in `uncitedDocBlockExempt` with a reason.\n",
            )
        }

        val uncited = found.values.sum()
        stamp.get().asFile.apply {
            parentFile.mkdirs()
            writeText("$uncited uncited of $total checked block(s) across ${scanned.size} docs\n")
        }
        logger.info(
            "forbidUncitedDocCodeBlock: $uncited uncited of $total Kotlin/Java/Swift block(s) " +
                "across ${scanned.size} live reference docs",
        )
    }
}

// Guard: a `module.md` must not carry a bare `[Identifier]` KDoc link (#2527, part of #2507).
//
// WHAT GOES WRONG. `module.md` is wired as Dokka `includes`, so Dokka resolves KDoc links in it and
// warns on failure — `Couldn't resolve link: [X] in module documentation`. `docs.yml` runs
// `dokkaGenerate` on every push to `main`, so those warnings are printed today and discarded, and
// the unresolved link renders on the published API site as literal brackets where a type name
// should be. #2507 found 19 of them in `kuilt-otel` and 2 in `kuilt-game` (cleared by #2525).
//
// WHY THE BARE FORM IS BANNED OUTRIGHT, even though some of them do resolve. Whether `[Seam]`
// resolves depends on which module's `module.md` it sits in: the convention plugin attaches the
// file only to source sets it does not suppress (`suppress.set(!kmpSs.name.startsWith("common"))`),
// so a link can only ever reach the citing module's own `commonMain`. The same three words are
// therefore correct in one file and silently broken in the next, and nothing tells the author
// which — the failure mode is a warning nobody reads and brackets on a page nobody rebuilds. Both
// conventions still under discussion in #2527 — backticks, or the qualified `[Label][fqn]` form
// `kuilt-otel-tap` already uses — exclude the bare spelling, so banning it settles nothing that is
// still open and is the reason this tier needs no decision first.
//
// WHY LEXICAL AND WHY HERE. The strong check is Dokka's own warning, but it needs full KMP metadata
// compilation (~1m44s warm) so it belongs in `docs.yml` or the heavy `build` job. This one is
// milliseconds, compiles nothing, and — the point — runs in `doc-citations`, which fires on
// DOCS-ONLY PRs. That is exactly where this defect is introduced and exactly where the heavy build
// is skipped, so the cheap tier catches it in the one lane the strong tier cannot reach.
//
// ZERO TOLERANCE, NO ALLOWLIST, deliberately: the population is empty as of #2525, so this locks a
// swept state rather than grandfathering a backlog. An allowlist over an empty population is
// indistinguishable from no guard.
//
// WHAT IS EXCLUDED, and each exclusion is where a lexical guard loses a true positive, so they are
// narrow: a markdown link `[text](url)`, a reference link `[Label][target]` (the qualified form,
// which IS one of the candidate conventions), a link-reference definition `[label]: url`, anything
// inside a fenced block (`kuilt-nw/module.md` has `peers=[alice]` in a sample log) or an inline code
// span (a backticked `[Foo]` is prose about a link, not a link), and any bracket text that is not a
// Kotlin identifier chain — `[the wedge design doc]` is prose, and is a markdown link anyway.
//
// TWO PASSES, because the code-span exclusion above swallowed a real defect on its first draft.
// `[`DuplicateHostException`]` — backticks INSIDE the brackets — is one of the two `kuilt-game`
// sites #2525 actually fixed, and blanking code spans first turns it into `[…]` with nothing left
// to match. Verified by re-running this guard against the pre-#2525 files: one pass found 18 of the
// 19, and the missing one was exactly that spelling. So the backticked-label form is matched on the
// RAW line first, and only then are code spans blanked for the plain form. The two cannot
// double-count: after blanking, the backticked one no longer matches.
//
// DELIBERATELY OUT OF SCOPE, both tracked on #2527 and both needing a decision this guard must not
// pre-empt: a QUALIFIED link to a platform-specific declaration, which a `commonMain`-only include
// structurally cannot reach (a hole in "just qualify it" rather than an argument against it; the 3
// counted here went with the Multipeer tap in #4249), and the 7 RELATIVE markdown links to
// `../docs/*.md`, which Dokka also tries to resolve as KDoc references and which render dead under
// `/api/` either way.
val verifyModuleDocLinks by tasks.registering {
    group = "verification"
    description = "Fails if a module.md carries a bare `[Identifier]` KDoc link — it resolves only against the citing module's own commonMain, and renders as literal brackets when it does not (#2527)."
    val moduleDocs = moduleDocFiles()
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a pure function of these files' contents — no allowlist, no in-source marker — so a
    // RELATIVE fingerprint hit genuinely means "these exact files were verified".
    inputs.files(moduleDocs).withPropertyName("moduleDocs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stamp = layout.buildDirectory.file("verification/verify-module-doc-links.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        // A bare KDoc link: `[` + a Kotlin identifier chain + `]`, not part of a reference link
        // (`][`), not a markdown link (`](`), not a link-reference definition (`]:`), and not the
        // second half of one (`](`… handled, `][`… handled by the lookbehind on the closing side).
        val ident = """[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*"""
        val bareLink = Regex("""(?<!\])\[($ident)\](?![(\[:])""")
        // The same link with a BACKTICKED label — matched on the raw line, before code spans are
        // blanked, because blanking would leave nothing inside the brackets. See the header.
        val backtickedLink = Regex("""(?<!\])\[`($ident)`\](?![(\[:])""")
        val codeSpan = Regex("""`[^`]*`""")
        val taskListMarker = Regex("""^(\s*(?:[-*+]|\d+\.)\s+)\[[xX]\]""")
        val offenders = mutableListOf<String>()
        var scanned = 0
        moduleDocs.files.sortedBy { it.invariantSeparatorsPath }.forEach { md ->
            scanned++
            var inFence = false
            md.readLines().forEachIndexed { n, line ->
                if (line.trim().startsWith("```")) {
                    inFence = !inFence
                    return@forEachIndexed
                }
                if (inFence) return@forEachIndexed
                val where = "${md.relativeTo(rootPath).invariantSeparatorsPath}:${n + 1}"
                // A markdown task-list checkbox — `- [x] …` — is not a link, and `x` happens to be
                // a valid identifier. Scoped to the ONLY shape it can take (a bullet, then the
                // marker, at the start of the line) rather than excluding `[x]` anywhere: a
                // single-letter bracket in running prose is exactly the `[S]` type parameter that
                // was one of the two real `kuilt-game` defects. `[ ]` needs no exclusion — a space
                // is not an identifier.
                val body = taskListMarker.replace(line) { m -> m.groupValues[1] + "   " }
                backtickedLink.findAll(body).forEach { hit ->
                    offenders += "$where  [`${hit.groupValues[1]}`]   in: ${line.trim()}"
                }
                // Blank out inline code spans rather than dropping them, so column positions and
                // the rest of the line survive: a backticked `[Foo]` is prose ABOUT a link. This
                // also erases the backticked-label form already collected above, so the two passes
                // cannot report the same site twice.
                val prose = codeSpan.replace(body) { m -> " ".repeat(m.value.length) }
                bareLink.findAll(prose).forEach { hit ->
                    offenders += "$where  [${hit.groupValues[1]}]   in: ${line.trim()}"
                }
            }
            // Parity, asserted rather than assumed: an odd number of delimiters leaves this walk
            // reading the rest of the file as fenced, so it simply stops looking — and reports a
            // clean file, which is indistinguishable from a file with no bare links in it.
            if (inFence) {
                error(
                    "${md.relativeTo(rootPath).invariantSeparatorsPath} has an odd number of ``` " +
                        "fence delimiters, so this walk treats the rest of the file as fenced and " +
                        "stops looking — reporting a clean file it never read.\n" +
                        "  THE FIX is to close the block or delete the stray delimiter; the page is " +
                        "mis-rendering as one code block either way.",
                )
            }
        }
        if (offenders.isNotEmpty()) {
            error(
                "Bare `[Identifier]` KDoc link(s) in a `module.md` (#2527). Dokka resolves a " +
                    "module.md link only against the CITING module's own `commonMain`, so the same " +
                    "spelling is correct in one file and silently broken in the next — and when it " +
                    "breaks, the published API page shows literal brackets while the only signal is " +
                    "a `Couldn't resolve link: … in module documentation` warning nothing reads:\n  " +
                    offenders.joinToString("\n  ") + "\n\n" +
                    "  THE FIX is either spelling, both of which are unambiguous:\n" +
                    "      `Foo`                          backticks — prose, no resolution attempted\n" +
                    "      [Foo][pkg.to.Foo]              a qualified link, which renders as a link\n" +
                    "  A platform-specific declaration (Apple-only, JVM-only) cannot be linked at " +
                    "all from a module.md — the include reaches `commonMain` only — so backtick " +
                    "those.\n" +
                    "  There is no allowlist, deliberately: the population was swept to zero in " +
                    "#2525 and this locks it there.",
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — $scanned module.md file(s) scanned, no bare `[Identifier]` links\n")
    }
}

// Guard: every `@sample` KDoc tag must name a sample Dokka can actually resolve (#2259).
//
// A sample's BODY cannot rot — `src/commonSamples/kotlin` is compiled into `commonTest`, so a broken
// sample breaks the build. The one part that could rot silently was the LINK: nothing read the tag.
// Rename the sample, move it to another module, or typo the package, and Dokka emits a warning that
// `failOnWarning` (unset repo-wide) drops on the floor, while the API page renders the raw FQN text
// where the example should be. Green build, broken docs, and the only way to notice was to open
// `build/dokka/html/` by hand.
//
// ── The resolution rule, established by PROBING Dokka rather than assuming ──────────────────────
// Each claim below was tested by planting the spelling in `:kuilt-heddle` and reading both the
// generator's warnings and the emitted HTML. Absence of a warning proves nothing on its own — an
// unparsed tag is silent too — so every probe was confirmed against whether the page rendered code.
// `@sample X` resolves if and only if:
//
//   1. the tag STARTS a KDoc line (after the optional leading `*`). Mid-line — `/** Blah. @sample
//      pkg.f */` — Dokka does not parse it as a tag AT ALL: no warning, no sample, nothing;
//   2. `X` is FULLY QUALIFIED. A bare `sampleFoo`, or a tail like `heddle.sampleFoo`, does NOT
//      resolve even when the sample sits in the citing file's own package. Surrounding KDoc-link
//      brackets (`@sample [pkg.f]`) are accepted and stripped;
//   3. `X` names a FUNCTION. A class or object is refused outright ("Only function links allowed");
//   4. that function is declared at top level OR as a member of a type (`pkg.Holder.sampleFoo`
//      resolves — `:kuilt-cluster` relies on it). A LOCAL function nested in another function's body
//      does not;
//   5. of ANY visibility — `private` resolves. Dokka's own message says "top-level" for both this
//      and (4); the message is wrong, and matching the message rather than the behaviour would have
//      false-red two shipped modules;
//   6. it lives under the CITING MODULE's `src/commonSamples/kotlin`. That is the second, quieter
//      edge of this bug: `samples.from(samplesDir)` in `kuilt.kmp-library` registers one samples root
//      per module, so a tag naming a real function in a SIBLING module's samples compiles, reads
//      correctly to a human, and still renders nothing. A plain `commonTest` function does not
//      resolve either — being on the compile path is not the same as being in the samples root.
//
// An extension receiver is absent from the FQN (`fun CoroutineScope.sampleX` ⇒ `pkg.sampleX`), which
// is why the name this guard indexes is the trailing identifier before the parameter list rather
// than anything parsed out of a receiver.
//
// ── And a rule 0: the tag must be in KDoc on a DECLARATION, never in a `module.md` (#2206) ───────
// This guard used to resolve module-doc tags by rules 1–6 and pass the resolvable ones — blessing
// eight tags that every one rendered as literal text, because Dokka expands `@sample` only in KDoc.
// Measured on `:kuilt-otel`: `dokkaGenerateModuleHtml` emitted `<code …>@sample
// us.tractat.kuilt.otel.sampleWarpTelemetry</code>` and none of the sample's body. Resolvability
// is the wrong question there, so a module-doc tag is now rejected outright, mid-line form
// included, and the message points at the replacement: the body inlined under a `<!-- verbatim
// from … -->` citation, which `verifyDocCitations` scans in `module.md` and keeps true. The
// detector carries its own positive control (`moduleDocControls`), checked on every execution.
// Tier: a text scan, because a `module.md` is prose no compiler or Dokka setting ever rejects
// (Dokka's `failOnWarning` would not help — it does not warn here either). What would retire it:
// Dokka expanding `@sample` in module docs, at which point this rule becomes a false red and the
// inlined blocks could go back to tags.
//
// ── Why it cannot be quietly bypassed ───────────────────────────────────────────────────────────
// Rule 6 is a MODEL of a wiring that lives somewhere else, and `verifyDocCitations` already learned
// what happens when a guard's model can drift from the thing it models: it goes green over exactly
// the case it exists to catch. So the model is asserted, not assumed. This task fails loudly if the
// `samples.from(samplesDir)` wiring is no longer in `kuilt.kmp-library`, and if any module's own
// build script registers a samples root of its own — either would mean a resolvable link this guard
// calls dangling (loud but wrong) or, far worse, a dangling one it calls fine.
//
// ── Known limits, all of which fail LOUD ────────────────────────────────────────────────────────
// The declaration scan is lexical, over `KotlinCodeScanner.stripNonCode` so prose and literals are
// invisible. It reads a function's name as the trailing identifier between `fun` and the first `(`
// after it, which a receiver that is itself a function type (`fun ((Int) -> Unit).f()`) would defeat;
// none exists in tree. A missed declaration makes a good link read as dangling — a false RED, which
// someone sees, rather than a false green, which nobody does. That asymmetry is the design.
val verifySampleLinks by tasks.registering {
    group = "verification"
    description = "Fails if an @sample KDoc tag names a sample Dokka cannot resolve (#2259), or sits in a module.md (#2206)."
    // A module is keyed by its directory RELATIVE TO THE ROOT, not by its Gradle name, so every path
    // this task prints is one a reader can paste (`:demo-web` lives at `demo/web`). Longest-path
    // first, so mapping a file to its module is a first-match on a prefix even when one module's
    // directory sits inside another's.
    val moduleDirs = subprojects
        .map { it.projectDir.relativeTo(rootDir).invariantSeparatorsPath to it.projectDir }
        .filter { it.second.resolve("src").isDirectory }
        .sortedByDescending { it.second.invariantSeparatorsPath.length }
    // One tree covers both halves of the question: the tags (KDoc anywhere under `src/`) and the
    // samples they name (`src/commonSamples/kotlin`). Declared as the same lazily-resolved set that
    // `doLast` walks, per "Guard plumbing" above, so the two cannot drift.
    val sources = kotlinSourcesIn(moduleDirs.map { it.second.resolve("src") })
    inputs.files(sources).withPropertyName("kotlinSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // `module.md` is read to REJECT `@sample` tags there (#2206 — Dokka never expands one in a
    // module doc), and a module.md-only PR is docs-only — which is why this task is also run by
    // CI's `doc-citations` job, exactly as its sibling is. Shared with `verifyDocCitations`, which
    // reads the same files for the citations that replace those tags (#2256).
    val moduleDocs = moduleDocFiles()
    inputs.files(moduleDocs).withPropertyName("moduleDocs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The two files that define the wiring this guard models; see the bypass note above.
    val samplesWiring = rootDir.resolve("build-logic/src/main/kotlin/kuilt.kmp-library.gradle.kts")
    inputs.file(samplesWiring).withPropertyName("samplesWiring")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val buildScripts = fileTree(rootDir) { include("*/build.gradle.kts") }
    inputs.files(buildScripts).withPropertyName("moduleBuildScripts")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a pure function of the scanned files' contents, which a RELATIVE fingerprint captures.
    val stamp = layout.buildDirectory.file("verification/verify-sample-links.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val funToken = Regex("""(?<![A-Za-z0-9_])fun(?![A-Za-z0-9_])""")
        val typeDecl = Regex("""(?<![A-Za-z0-9_])(?:class|interface|object)\s+([A-Za-z_]\w*)""")
        val companionDecl = Regex("""(?<![A-Za-z0-9_])companion\s+object(?:\s+([A-Za-z_]\w*))?""")
        val packageDecl = Regex("""(?m)^\s*package\s+([\w.]+)""")
        val namedDecl = Regex(
            """(?<![A-Za-z0-9_])(?:class|interface|object|fun|val|var)\s+""" +
                """(?:<[^>]*>\s*)?(?:[\w.<>?, ]*\.)?(`[^`]+`|[A-Za-z_]\w*)""",
        )
        // A `@sample` written somewhere it will never be read. Two narrowings keep it off prose,
        // because this is the one check whose subject is text a doc author may legitimately write:
        // the argument must be DOTTED (so "the @sample tag is…" is not a candidate), and a leading
        // backtick disqualifies it (so KDoc *about* a tag — `@sample pkg.f` — is quoting, not
        // tagging). Both forms occur in tree; neither is a defect.
        val strayTag = Regex("""(?<!`)@sample\s+\[?[A-Za-z_]\w*(?:\.\w+)+""")

        // ── The model check. A guard whose model of the world can silently go stale has stopped
        // being a guard; `verifyDocCitations` carries the same check for the same reason. ──
        // The call is read from CODE, so wiring that has been commented out registers as gone. The
        // PATH is a string literal, which `stripNonCode` necessarily blanks, so it is read from the
        // raw text — the one place here where prose and code cannot be told apart, and the reason
        // both halves are required rather than either alone.
        val wiringRaw = samplesWiring.readText()
        val wiringCode = KotlinCodeScanner.stripNonCode(wiringRaw)
        if (!wiringCode.contains("samples.from(samplesDir)") || !wiringRaw.contains("src/commonSamples/kotlin")) {
            error(
                "verifySampleLinks resolves every @sample against `<module>/src/commonSamples/kotlin`, " +
                    "because that is the ONLY samples root `kuilt.kmp-library` hands Dokka. That wiring " +
                    "is no longer there, so this guard's model of what Dokka can see is stale and its " +
                    "verdicts cannot be trusted in either direction.\n  " +
                    samplesWiring.relativeTo(rootPath).invariantSeparatorsPath + "\n" +
                    "Update this task alongside the wiring (build.gradle.kts, #2259).",
            )
        }
        val strayRoots = buildScripts.files.sortedBy { it.invariantSeparatorsPath }
            .filter { KotlinCodeScanner.stripNonCode(it.readText()).contains("samples.from(") }
            .map { it.relativeTo(rootPath).invariantSeparatorsPath }
        if (strayRoots.isNotEmpty()) {
            error(
                "A module registers a Dokka samples root of its own, so `<module>/src/commonSamples/" +
                    "kotlin` is no longer the whole story and this guard would call a RESOLVABLE " +
                    "@sample dangling — or miss a dangling one:\n  " + strayRoots.joinToString("\n  ") +
                    "\nTeach verifySampleLinks about the extra root before adding it (#2259).",
            )
        }

        fun moduleOf(f: java.io.File): String? =
            moduleDirs.firstOrNull { (_, dir) -> f.startsWith(dir) }?.first

        // A function's own name: the trailing identifier of the text between `fun` and its parameter
        // list. Reading it from the END is what makes a type-parameter list and an extension receiver
        // both irrelevant — `fun <T> CoroutineScope.sampleX(` is just `sampleX`, which is exactly the
        // name Dokka resolves.
        fun trailingName(between: String): String? {
            var e = between.length
            while (e > 0 && between[e - 1].isWhitespace()) e--
            if (e == 0) return null
            if (between[e - 1] == '`') {
                val s = between.lastIndexOf('`', e - 2)
                return if (s < 0) null else between.substring(s + 1, e - 1)
            }
            var s = e
            while (s > 0 && (between[s - 1].isLetterOrDigit() || between[s - 1] == '_')) s--
            return if (s == e) null else between.substring(s, e)
        }

        // ── Index every function (and type, for the diagnosis) each module's samples root declares.
        val sampleFuns = mutableMapOf<String, MutableSet<String>>()
        val sampleTypes = mutableMapOf<String, MutableSet<String>>()

        fun indexSamples(module: String, code: String) {
            val pkg = packageDecl.find(code)?.groupValues?.get(1).orEmpty()
            val funs = sampleFuns.getOrPut(module) { mutableSetOf() }
            val types = sampleTypes.getOrPut(module) { mutableSetOf() }
            fun qualify(chain: List<String>, name: String): String =
                (listOfNotNull(pkg.takeIf(String::isNotEmpty)) + chain + name).joinToString(".")
            // One frame per `{`. A type body contributes its name to the qualification chain;
            // anything else — a function body, an `init`, a lambda, a `when` — contributes null, and
            // a null anywhere on the stack means nothing declared below it is addressable by FQN.
            val stack = mutableListOf<String?>()
            val funEnds = funToken.findAll(code).map { it.range.last + 1 }.toList()
            var nextFun = 0
            var headerStart = 0
            var i = 0
            while (i < code.length) {
                if (nextFun < funEnds.size && funEnds[nextFun] == i) {
                    if (stack.all { it != null }) {
                        val paren = code.indexOf('(', i)
                        if (paren > i) {
                            trailingName(code.substring(i, paren))
                                ?.let { funs += qualify(stack.filterNotNull(), it) }
                        }
                    }
                    nextFun++
                }
                when (code[i]) {
                    '{' -> {
                        val header = code.substring(headerStart, i)
                        val decl = listOfNotNull(
                            companionDecl.findAll(header).lastOrNull(),
                            typeDecl.findAll(header).lastOrNull(),
                        ).maxByOrNull { it.range.first }
                        // A `fun` after the type keyword means the brace belongs to the function, not
                        // to a body-less `class A` further up the unreset header.
                        val name = decl
                            ?.takeIf { funToken.find(header, it.range.last) == null }
                            ?.let { it.groupValues[1].ifEmpty { "Companion" } }
                        val chain = stack.filterNotNull()
                        val addressable = name != null && chain.size == stack.size
                        if (name != null && addressable) types += qualify(chain, name)
                        stack.add(if (addressable) name else null)
                        headerStart = i + 1
                    }
                    '}' -> {
                        if (stack.isNotEmpty()) stack.removeAt(stack.size - 1)
                        headerStart = i + 1
                    }
                    ';' -> headerStart = i + 1
                }
                i++
            }
        }

        val kotlinFiles = sources.files.sortedBy { it.invariantSeparatorsPath }
        val samplesMarker = "/src/commonSamples/kotlin/"
        kotlinFiles.filter { it.invariantSeparatorsPath.contains(samplesMarker) }.forEach { f ->
            moduleOf(f)?.let { indexSamples(it, KotlinCodeScanner.stripNonCode(f.readText())) }
        }
        val bySimpleName = sampleFuns.asSequence()
            .flatMap { (module, fqns) -> fqns.asSequence().map { it.substringAfterLast('.') to (module to it) } }
            .groupBy({ it.first }, { it.second })

        // ── Collect and check every tag. ────────────────────────────────────────────────────────
        // The KDoc line stripped of its frame: leading `/**`, the per-line `*`, and a trailing `*/`.
        fun kdocContent(line: String): String {
            var s = line.trim()
            if (s.startsWith("/**")) s = s.removePrefix("/**").trimStart()
            if (s.startsWith("*") && !s.startsWith("*/")) s = s.removePrefix("*").trimStart()
            if (s.endsWith("*/")) s = s.dropLast(2).trimEnd()
            return s
        }

        // A block tag, not merely a line that starts with those seven characters: `@sampleFoo` is a
        // different tag (or a typo), never this one.
        fun isSampleTag(content: String): Boolean =
            content == "@sample" || content.startsWith("@sample ") || content.startsWith("@sample\t")

        // A `@sample` in a `module.md` (#2206). Dokka expands the tag only in KDoc on a
        // declaration; in a module doc it renders the raw `@sample <fqn>` line as text — measured
        // on `:kuilt-otel`, whose quick start showed exactly that. So in a module doc the tag is
        // wrong wherever it stands and whatever it names: a line-starting tag, and the dotted
        // mid-line form `strayTag` matches (a backticked mention is prose ABOUT the tag, not one).
        fun moduleDocSampleLines(lines: List<String>): List<Int> = lines.indices.filter { i ->
            isSampleTag(kdocContent(lines[i])) || strayTag.containsMatchIn(lines[i])
        }

        // This guard's own positive control, run on every execution: the detector must red on each
        // shape that shipped (fenced, bare, bracketed, mid-line) and stay clear of the replacement
        // form and of prose naming the tag. A detector that matched nothing would otherwise read
        // as a tree with no module-doc samples.
        val moduleDocControls = listOf(
            "fenced, as kuilt-otel shipped it" to (listOf("```kotlin", "@sample a.b.sampleX", "```") to listOf(1)),
            "bare, as kuilt-cluster shipped it" to (listOf("Text.", "", "@sample a.b.C.f") to listOf(2)),
            "bracketed" to (listOf("@sample [a.b.sampleX]") to listOf(0)),
            "mid-line" to (listOf("See @sample a.b.sampleX for more.") to listOf(0)),
            "the verbatim citation that replaces it" to (
                listOf("<!-- verbatim from m/src/commonSamples/kotlin/S.kt#sampleX -->", "```kotlin", "f()", "```")
                    to emptyList()
                ),
            "prose naming the tag in backticks" to (listOf("Never write `@sample a.b.f` here.") to emptyList()),
            "a different tag" to (listOf("@sampleFoo a.b.f") to emptyList()),
        )
        val controlMisses = moduleDocControls.mapNotNull { (name, case) ->
            val (lines, expected) = case
            val actual = moduleDocSampleLines(lines)
            if (actual == expected) null else "$name — expected lines $expected, got $actual"
        }
        if (controlMisses.isNotEmpty()) {
            error(
                "verifySampleLinks' module-doc detector does not agree with its own positive control " +
                    "(#2206), so its verdict on module.md means nothing in either direction:\n  " +
                    controlMisses.joinToString("\n  "),
            )
        }

        val failures = mutableListOf<String>()
        var checked = 0

        // Name the samples that DO exist under a near-miss name. A dangling link is nearly always a
        // rename, so the fix is usually sitting in this list.
        fun List<Pair<String, String>>.hint(prefix: String): String =
            if (isEmpty()) "" else joinToString(", ", prefix, ".") { (m, fqn) -> "`$fqn` (in $m)" }

        fun verify(where: String, module: String, declaredIn: String, raw: String) {
            checked++
            val target = raw.trim().removeSurrounding("[", "]").trim()
            val head = "$where\n      $declaredIn\n      @sample $raw\n      "
            val funs = sampleFuns[module].orEmpty()
            if (target in funs) return
            val samplesRoot = "$module/src/commonSamples/kotlin"
            val elsewhere = sampleFuns.filterKeys { it != module }.filterValues { target in it }.keys
            val alike = bySimpleName[target.substringAfterLast('.')].orEmpty()
                .filterNot { it.second == target }
            failures += head + when {
                target.isEmpty() ->
                    "the tag names nothing. Give it the fully-qualified name of a sample function, " +
                        "or delete the tag."
                // Deliberately strict: the whole remainder of the line is the name. Guessing that
                // Dokka takes only the first token would make this guard pass a tag it might well
                // reject, and a guard is worth having only in the direction that fails LOUD.
                target.any(Char::isWhitespace) ->
                    "a @sample takes one fully-qualified name and nothing else — the rest of the " +
                        "line is read as part of the name. Move any commentary to its own line."
                target in sampleTypes[module].orEmpty() ->
                    "that names a class or object. Dokka accepts only a FUNCTION here (\"Only " +
                        "function links allowed\") — name the function inside it, " +
                        "`$target.<function>`."
                elsewhere.isNotEmpty() ->
                    "that function exists, but in ${elsewhere.joinToString(", ")} — not in " +
                        "$samplesRoot.\n      `kuilt.kmp-library` gives each module ONLY its own " +
                        "samples root, so a sibling module's sample renders nothing here. Copy the " +
                        "sample into $samplesRoot, or point the tag at one that already lives there."
                !target.contains('.') ->
                    "@sample resolves by FULLY-QUALIFIED name only — a bare name never resolves, " +
                        "even when the sample is in this file's own package." +
                        alike.hint("      Did you mean ")
                else ->
                    "no function with that fully-qualified name is declared in $samplesRoot.\n" +
                        "      Renamed, deleted, or never written? Point the tag at the sample's " +
                        "current name, or add the sample." + alike.hint("\n      Nearest match: ")
            }
        }

        kotlinFiles.forEach { file ->
            val module = moduleOf(file) ?: return@forEach
            val text = file.readText()
            val doc = KdocScanner.kdocOnly(text).lines()
            if (doc.none { it.contains("@sample") }) return@forEach
            val code = KotlinCodeScanner.stripNonCode(text).lines()
            val rel = file.relativeTo(rootPath).invariantSeparatorsPath
            // The declaration a tag documents: the first named one at or below the KDoc's close.
            fun declaredAt(line: Int): String {
                var i = line
                while (i < doc.size && !doc[i].contains("*/")) i++
                while (++i < code.size) {
                    namedDecl.find(code[i])?.let { return "in `${it.groupValues[1].trim('`')}`" }
                }
                return "at top of file"
            }
            doc.forEachIndexed { i, line ->
                val content = kdocContent(line)
                if (isSampleTag(content)) {
                    verify("$rel:${i + 1}", module, declaredAt(i), content.removePrefix("@sample").trim())
                } else if (strayTag.containsMatchIn(line)) {
                    checked++
                    failures += "$rel:${i + 1}\n      ${declaredAt(i)}\n      ${line.trim()}\n      " +
                        "a `@sample` is a KDoc BLOCK TAG and must START its line. Written mid-line it " +
                        "is not parsed as a tag at all — Dokka renders no sample and warns about " +
                        "nothing.\n      Move it onto its own line."
                }
            }
        }

        moduleDocs.files.sortedBy { it.invariantSeparatorsPath }.forEach { md ->
            moduleOf(md) ?: return@forEach
            val rel = md.relativeTo(rootPath).invariantSeparatorsPath
            val lines = md.readLines()
            moduleDocSampleLines(lines).forEach { i ->
                checked++
                failures += "$rel:${i + 1}\n      ${lines[i].trim()}\n      " +
                    "Dokka does not expand @sample in a module doc — it renders this line as literal " +
                    "text where the example should be (#2206). Inline the sample's body instead, " +
                    "under a citation verifyDocCitations keeps true:\n" +
                    "        <!-- verbatim from <module>/src/commonSamples/kotlin/<File>.kt#<sampleFunction> -->\n" +
                    "        ```kotlin\n        <the sample's body>\n        ```\n      " +
                    "kuilt-bolt/module.md shows the shape. A @sample on a declaration's KDoc DOES " +
                    "render, so if the example belongs there, put the tag there."
            }
        }

        if (failures.isNotEmpty()) {
            error(
                "@sample tag(s) that will not render (#2259, #2206). A sample's body is compiled, but " +
                    "its LINK is not — a tag Dokka cannot resolve, or one written in a module doc " +
                    "where Dokka never expands it, renders the raw name where the example should be, " +
                    "and warns into a build nobody fails:\n\n" + failures.joinToString("\n\n") + "\n",
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — $checked @sample links across ${sampleFuns.size} modules\n")
        logger.info("verifySampleLinks: $checked @sample links across ${sampleFuns.size} modules")
    }
}

// Guard: every callable `@sample` must actually be CALLED by a test (#2116).
//
// Its sibling `verifySampleLinks` asks whether a `@sample` tag resolves. `verifyDocCitations` asks
// whether a quoted block still matches its source. Neither asks the only question that catches a
// sample which is simply WRONG, and this one does: **is anything running it?**
//
// `src/commonSamples/kotlin` is compiled into `commonTest`, so a stale API breaks the build — which
// is why this repo calls samples load-bearing. But compiling is not running. Nothing ever CALLED
// one, so every `check(…)` and `assertEquals(…)` inside a sample was dead code, and a sample whose
// claim had quietly become false stayed green forever. That is not hypothetical: #2110 found two
// `:kuilt-crdt` samples asserting things that were false — one built an `ORSet` re-add reusing a dot
// the remover had already witnessed, so the element it claimed survived was in fact dropped. Both
// compiled. Both were quoted VERBATIM into `docs/agent-cookbook/replication.md` and a Writerside
// topic. And `verifyDocCitations` faithfully proved the quotes matched their source: the gate did
// its job perfectly and certified a lie, because its job is quote fidelity, not truth.
//
// #2110 fixed those two and added `CrdtSamplesRunTest`. That fix decayed within weeks — by the time
// this guard was written, `sampleRgaHeadWindow` and `sampleOpLogCrdt` had been added to
// `CrdtSamples.kt` and nobody had added them to the hand-maintained list, so they were back to being
// unexecuted. A hand-maintained inventory beside a machine-readable one always loses. Hence a guard
// rather than a convention: this is the repo's "survey the category, then make it impossible".
//
// ── THE SUBJECT, and why it is arity and not assertions ─────────────────────────────────────────
// A top-level, non-`private`, ZERO-PARAMETER function declared under a module's
// `src/commonSamples/kotlin`. It must be named by that module's own test sources (`src/*Test/`).
//
// The tempting alternative — "a sample that CONTAINS an assertion must be run", which names the
// actual defect rather than a proxy — was tried first and rejected. It needs a lexical
// assertion-detector, and a fuzzy predicate inside a `check`-wired guard fails in the SILENT
// direction: a sample the detector does not recognise is exempted with no output. Worse, it hands
// out an evasion that looks like a cleanup — delete the `check(…)` and the sample leaves the
// subject set entirely. Arity is crisp, has no false negatives, and its only dodge (add a
// parameter) changes the documentation the sample exists to be, in a diff a reviewer reads.
//
// TWO EXCLUSIONS, both load-bearing:
//   * `private` — every `private` function in a samples file is a stand-in helper for a
//     parameterised sample (`ship`, `retryFrom`, `trimTheLiveReplicaWindow` in `:kuilt-bolt`). It is
//     invisible outside its file, so no test COULD call it; requiring one would be a false red.
//   * PARAMETERISED — `sampleBoltReplayVerdict(bolt)`, `:kuilt-session`'s whole cookbook file,
//     `:kuilt-otel-tap`'s seven. Calling one needs a fixture, and a fixture invented to satisfy a
//     guard is precisely how a runner ends up executing a sample while proving nothing. Note the
//     shape of what this exempts: `:kuilt-session`'s samples take a live `Room`, assert nothing (every
//     branch is `Unit`), and several `collect` forever. Forcing those into a runner would manufacture
//     a green that means "it did not throw before we cancelled it" and nothing else.
//
// ── WHAT A GREEN HERE DOES NOT MEAN ─────────────────────────────────────────────────────────────
// That a sample RAN, only. A sample with no assertions — `:kuilt-otel`'s `sampleOtlpEdge` has a body
// of pure comments — satisfies this guard and proves nothing. The runners say so at their call
// sites rather than leaving a reader to assume coverage. Adding assertions to such a sample to make
// it meaningful would mean inventing claims about documentation, which is the defect #2116 exists to
// catch, so the honest move is to name them and stop.
//
// ── THE BASELINE, and its one honest limit ──────────────────────────────────────────────────────
// Three samples FAIL when executed (#2289 owns them), so they are recorded here rather than
// red-lighting the build. Each entry must carry a reason naming an issue — the
// `forbidProductionDispatcherInTests` rule that a reasonless marker is itself a violation, one turn
// tighter. And the baseline is checked in BOTH directions: an entry for a sample that no longer
// exists, or that a test now DOES call, fails the build, so it cannot rot into a silent exemption.
//
// The limit, stated rather than implied: this baseline **cannot mechanically refuse to grow.** It is
// a literal in the same build script as the guard, so anyone adding an entry is already editing the
// file that would have to forbid it — no scan can tell "burning down" from "giving up". A baseline
// anyone can append to is decoration unless a reviewer reads it, and that is the honest description
// of this one. What it buys is that appending is a deliberate, self-documenting act with an issue
// number attached, and that a stale entry is loud. What actually keeps a NEW sample from reverting
// to unexecuted is the guard itself, which has no allowlist of its own: a fresh sample is in the
// subject set the moment it is written, and the correct count of new baseline entries is zero.
//
// ── KNOWN LIMITS, all of which fail LOUD ────────────────────────────────────────────────────────
// The scan is lexical, over `KotlinCodeScanner.stripNonCode`, so prose and literals are invisible.
// A reference is a whole-word occurrence of the name in a test source — `::sampleFoo`, `sampleFoo()`
// and a mention in a KDoc-stripped identifier position all count, so a test naming a sample and NOT
// calling it would satisfy this guard. That is deliberate: distinguishing them needs call-graph
// resolution, which is not something a lexical scanner should be asked to do, and the failure mode
// is a reviewer seeing a name with no call — visible in the diff — rather than a silent green.
val unrunSampleBaseline: Map<String, String> = mapOf()

val verifySamplesAreRun by tasks.registering {
    group = "verification"
    description = "Fails if a callable @sample is never called by a test — compiling is not running (#2116)."
    // Longest-path first, so mapping a file to its module is a first-match on a prefix even when one
    // module's directory sits inside another's. Same derivation as `verifySampleLinks`.
    val moduleDirs = subprojects
        .map { it.projectDir.relativeTo(rootDir).invariantSeparatorsPath to it.projectDir }
        .filter { it.second.resolve("src").isDirectory }
        .sortedByDescending { it.second.invariantSeparatorsPath.length }
    // Both halves of the question in one lazily-resolved set that `doLast` walks, per "Guard
    // plumbing" above: the declarations (`src/commonSamples/`) and the references to them
    // (`src/*Test/`). `commonSamples` does not end in `Test`, so the two patterns cannot overlap —
    // which is what keeps a sample from vouching for itself by being referenced by a sibling sample.
    val sources = kotlinSourcesIn(
        moduleDirs.map { it.second.resolve("src") },
        listOf("commonSamples/**/*.kt", "*Test/**/*.kt"),
    )
    inputs.files(sources).withPropertyName("kotlinSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The wiring this guard models; see the model check below.
    val samplesWiring = rootDir.resolve("build-logic/src/main/kotlin/kuilt.kmp-library.gradle.kts")
    inputs.file(samplesWiring).withPropertyName("samplesWiring")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a pure function of the scanned files' contents plus the baseline, and the baseline is a
    // literal in this script, so it is folded into the task-action implementation hash.
    val stamp = layout.buildDirectory.file("verification/verify-samples-are-run.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val baseline = unrunSampleBaseline
    // Captured out here, not read inside `doLast`: a script-level reference in the task action
    // captures the `Build_gradle` instance, which the configuration cache cannot serialize. The
    // same reason `KotlinCodeScanner` is an `object` — see its note above.
    val rootPath = rootDir
    doLast {
        // ── The model check. A guard whose model of the world can silently go stale has stopped
        // being a guard; `verifySampleLinks` and `verifyDocCitations` carry the same check. ──
        // This guard's whole premise is that a sample is ON THE TEST COMPILE PATH, so a test can
        // call it by name. That is one `srcDir` line in the convention plugin. Without it a sample
        // is not compiled at all, every reference stops resolving, and requiring one would be
        // nonsense. Read from CODE, so wiring that has been commented out registers as gone; the
        // PATH is a string literal, which `stripNonCode` necessarily blanks, so it is read raw.
        val wiringRaw = samplesWiring.readText()
        val wiringCode = KotlinCodeScanner.stripNonCode(wiringRaw)
        if (!wiringCode.contains("kotlin.srcDir(samplesDir)") ||
            !wiringRaw.contains("src/commonSamples/kotlin")
        ) {
            error(
                "verifySamplesAreRun requires every sample to be reachable from its module's tests, " +
                    "which is true only because `kuilt.kmp-library` adds `src/commonSamples/kotlin` " +
                    "to `commonTest`'s source roots. That wiring is no longer there, so a sample is " +
                    "not on the test compile path and this guard's demand is unmeetable:\n  " +
                    samplesWiring.relativeTo(rootPath).invariantSeparatorsPath + "\n" +
                    "Update this task alongside the wiring (build.gradle.kts, #2116).",
            )
        }

        fun moduleOf(f: java.io.File): String? =
            moduleDirs.firstOrNull { (_, dir) -> f.startsWith(dir) }?.first

        // Every modifier Kotlin allows in front of `fun`. Reading BACKWARDS over these is what makes
        // the visibility test independent of how the modifiers are ordered or line-wrapped, and it
        // stops cleanly at an annotation: `@Suppress("unused")` strips to `@Suppress(        )`, and
        // a `)` is not an identifier character, so the walk ends there rather than reading into it.
        val funModifiers = setOf(
            "public", "internal", "private", "protected", "suspend", "inline", "noinline",
            "crossinline", "expect", "actual", "external", "infix", "operator", "tailrec",
            "open", "override", "final", "abstract", "annotation",
        )
        fun modifiersBefore(code: String, funStart: Int): Set<String> {
            val mods = mutableSetOf<String>()
            var i = funStart
            while (true) {
                while (i > 0 && code[i - 1].isWhitespace()) i--
                var s = i
                while (s > 0 && (code[s - 1].isLetterOrDigit() || code[s - 1] == '_')) s--
                if (s == i) break
                val word = code.substring(s, i)
                if (word !in funModifiers) break
                mods += word
                i = s
            }
            return mods
        }

        // A function's own name: the trailing identifier of the text between `fun` and its parameter
        // list. Reading from the END makes a type-parameter list and an extension receiver both
        // irrelevant — `fun <T> CoroutineScope.sampleX(` is just `sampleX`. Same rule as
        // `verifySampleLinks`, for the same reason.
        fun trailingName(between: String): String? {
            var e = between.length
            while (e > 0 && between[e - 1].isWhitespace()) e--
            if (e == 0) return null
            if (between[e - 1] == '`') {
                val s = between.lastIndexOf('`', e - 2)
                return if (s < 0) null else between.substring(s + 1, e - 1)
            }
            var s = e
            while (s > 0 && (between[s - 1].isLetterOrDigit() || between[s - 1] == '_')) s--
            return if (s == e) null else between.substring(s, e)
        }

        val funToken = Regex("""(?<![A-Za-z0-9_])fun(?![A-Za-z0-9_])""")
        // A declaration is in the subject set iff it is at brace depth 0 (top level — a member or a
        // local function is not addressable the same way and is never a sample), not `private`, and
        // takes no parameters. Held as a `Triple(module, name, "file:line")` rather than a local
        // data class: a class declared in the task action captures the enclosing script object,
        // which the configuration cache refuses to serialize.
        val declared = mutableListOf<Triple<String, String, String>>()
        val samplesMarker = "/src/commonSamples/"
        val allFiles = sources.files.sortedBy { it.invariantSeparatorsPath }
        allFiles.filter { it.invariantSeparatorsPath.contains(samplesMarker) }.forEach { f ->
            val module = moduleOf(f) ?: return@forEach
            val code = KotlinCodeScanner.stripNonCode(f.readText())
            val rel = f.relativeTo(rootPath).invariantSeparatorsPath
            var depth = 0
            var i = 0
            val funStarts = funToken.findAll(code).associateBy({ it.range.first }, { it.range.last + 1 })
            while (i < code.length) {
                when (code[i]) {
                    '{' -> depth++
                    '}' -> if (depth > 0) depth--
                }
                val end = funStarts[i]
                if (end != null && depth == 0) {
                    val open = code.indexOf('(', end)
                    if (open > end) {
                        var d = 0
                        var j = open
                        while (j < code.length) {
                            if (code[j] == '(') d++
                            if (code[j] == ')') { d--; if (d == 0) break }
                            j++
                        }
                        val name = trailingName(code.substring(end, open))
                        val zeroArg = j < code.length && code.substring(open + 1, j).isBlank()
                        val mods = modifiersBefore(code, i)
                        if (name != null && zeroArg && "private" !in mods) {
                            val line = code.take(i).count { c -> c == '\n' } + 1
                            declared += Triple(module, name, "$rel:$line")
                        }
                    }
                }
                i++
            }
        }

        // Every identifier a module's own tests mention, in CODE — a name in a comment is not a call.
        val referenced = mutableMapOf<String, MutableSet<String>>()
        val identifier = Regex("""[A-Za-z_]\w*""")
        allFiles.filterNot { it.invariantSeparatorsPath.contains(samplesMarker) }.forEach { f ->
            val module = moduleOf(f) ?: return@forEach
            val code = KotlinCodeScanner.stripNonCode(f.readText())
            referenced.getOrPut(module) { mutableSetOf() } += identifier.findAll(code).map { it.value }
        }

        fun key(s: Triple<String, String, String>) = "${s.first}/${s.second}"
        fun isRun(s: Triple<String, String, String>) = s.second in referenced[s.first].orEmpty()

        // ── Direction 1: a sample nothing calls. ────────────────────────────────────────────────
        val unrun = declared.filterNot { isRun(it) }.filterNot { key(it) in baseline }
        if (unrun.isNotEmpty()) {
            error(
                "Sample(s) are compiled but never executed (#2116). A sample's body is compiled into " +
                    "`commonTest`, so a stale API breaks the build — but its `check(…)` and " +
                    "`assertEquals(…)` calls only run if something CALLS the function, and nothing " +
                    "does. #2110 is the receipt: two `:kuilt-crdt` samples asserted things that were " +
                    "false, compiled, and were quoted verbatim into the cookbook and the guide, while " +
                    "`verifyDocCitations` faithfully proved the quotes matched. That gate answers " +
                    "\"does the quote match the source?\"; only running the sample answers \"is the " +
                    "source true?\":\n\n  " +
                    unrun.sortedBy { key(it) }.joinToString("\n  ") { "${key(it)}\n      ${it.third}" } +
                    "\n\nTHE FIX is one line in the module's `<Module>SamplesRunTest` — see " +
                    "`CrdtSamplesRunTest` (a list of `::references`) or `QuilterSamplesRunTest` (one " +
                    "`@Test` per sample, returning the `TestResult`, which a `runTest`-based sample " +
                    "needs so JS and wasm await the promise rather than passing without running).\n" +
                    "If the sample CANNOT be called un-parameterised, give it the parameter it really " +
                    "needs and this guard exempts it — but a fixture invented only to satisfy this " +
                    "guard executes the sample while proving nothing, which is worse than no runner.",
            )
        }

        // ── Direction 2: the baseline must not rot. ─────────────────────────────────────────────
        // Both stale shapes are failures, for the reason every allowlist here is checked from both
        // sides: an exemption nobody can see expiring is an exemption that never expires.
        val declaredKeys = declared.map { key(it) }.toSet()
        val runNow = declared.filter { isRun(it) }.map { key(it) }.toSet()
        val vanished = baseline.keys.filterNot { it in declaredKeys }.sorted()
        val fixed = baseline.keys.filter { it in runNow }.sorted()
        val reasonless = baseline.filterValues { !it.contains('#') }.keys.sorted()
        if (vanished.isNotEmpty() || fixed.isNotEmpty() || reasonless.isNotEmpty()) {
            val detail = buildString {
                if (fixed.isNotEmpty()) {
                    append("\n\n  A test now CALLS these, so their baseline entries are spent — delete ")
                    append("them, or the next sample to break here is silently exempt:\n  ")
                    append(fixed.joinToString("\n  "))
                }
                if (vanished.isNotEmpty()) {
                    append("\n\n  These name no sample any more (renamed, deleted, or given a ")
                    append("parameter). Delete the entry:\n  ")
                    append(vanished.joinToString("\n  "))
                }
                if (reasonless.isNotEmpty()) {
                    append("\n\n  A baseline entry must say WHY and name the issue that owns the fix. ")
                    append("Without one it is indistinguishable from giving up, and nothing ever ")
                    append("expires it:\n  ")
                    append(reasonless.joinToString("\n  "))
                }
            }
            error("`unrunSampleBaseline` is stale (#2116)." + detail)
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${declared.size} callable sample(s), ${baseline.size} baselined\n")
        logger.info(
            "verifySamplesAreRun: ${declared.size - baseline.size} of ${declared.size} " +
                "callable samples are executed",
        )
    }
}

// Guard: forbid `runCatchingCancellable` lexically inside a `withContext(NonCancellable)` block (#1803).
//
// `runCatchingCancellable` rethrows every `CancellationException`, which is right almost everywhere — it
// stops a structured-concurrency cancel being swallowed into a `Result`. But it discriminates on TYPE, and
// type cannot separate "my job was cancelled" from "a callee minted one" — most often `withTimeout`, which
// throws `TimeoutCancellationException` *to its caller* without cancelling that caller's job.
//
// Inside a `NonCancellable` shield that distinction collapses. The shield exists precisely so best-effort
// cleanup completes despite outer cancellation, so our own job is never cancelled there — which makes EVERY
// `CancellationException` reachable inside it necessarily callee-minted, and rethrowing it aborts the very
// cleanup the shield was written to guarantee. One `withTimeout` inside a consumer's `Seam.close` and every
// remaining close is skipped. `Seam.close` now carries the same "must not report failure as cancellation"
// obligation `sendTo`/`broadcast`/`Loom.weave` do (#1826), so a consumer minting one there IS a contract
// violation — but a library cannot trust a consumer, and this guard is what keeps the cleanup correct
// against one that violates it anyway.
//
// The correct form inside the shield is a plain `try` / `catch (Throwable)` with a debug log, PER cleanup
// item so one failure cannot skip the rest. `NwLoom.discardUnreturnedSeam` is the in-tree pattern.
// `NonCancellable.isActive` is always true, so an `ensureActive()` inside the shield is dead code — note
// `CompositeSeam.discardOrphanedPly`/`detachPly` do carry one, deliberately, "for symmetry" and
// self-documented as unable to fire; this guard neither requires nor forbids it.
//
// Detection is LEXICAL: `KotlinCodeScanner.stripNonCode` (hoisted to the "Guard plumbing" section, shared
// with `forbidBareRunCatching`) blanks `//`, `/* */` (nesting), `"…"`, `"""…"""` and `'…'` — re-entering
// code mode inside a `$`-template hole so a literal nested in one cannot leak a brace — and this guard then
// brace-depth-walks each `withContext(NonCancellable) {` block in the blanked text and flags any
// `runCatchingCancellable` inside it. Three known limits:
//   - the shield's ARGUMENT LIST must be on one line (`[^;{}\n]*`); the `{` itself may wrap to the next
//     line, since `\)\s*\{` crosses newlines. A multi-line argument list is not scanned — a miss, not a
//     false alarm;
//   - a `runCatchingCancellable` reached through a HELPER called from inside the shield is invisible
//     (e.g. `CompositeSeam.raisePlyFailure`), because the call site, not the callee, is what is scanned;
//   - the scanner's template-hole handling is what keeps the walk sound, and it has bitten in BOTH
//     directions — see its own doc comment. Re-verify both if you touch it.
// It also flags a `runCatchingCancellable` nested under an intervening `withTimeoutOrNull` inside the
// shield. That is not a false positive: the shape only survives its OWN timeout — a callee-minted
// cancellation escapes the `withTimeoutOrNull` (`e.coroutine !== coroutine` ⇒ rethrow) and leaves the
// shield entirely, skipping the rest of the cleanup. Hoist the `try`/`catch` OUTSIDE the inner bound.
//
// Production sources only (`*Main` source sets). Test-support modules' `commonMain` (`:kuilt-conformance`,
// `:kuilt-*-test`) IS in scope: it ships as a published artifact consumers subclass, so an aborted teardown
// there is a shipped defect, not a local test failure. Every `*Test`/`*Samples` set is out.
val forbidRunCatchingCancellableUnderNonCancellable by tasks.registering {
    group = "verification"
    description = "Fails if runCatchingCancellable appears inside a withContext(NonCancellable) block (#1803)."
    // `*Main/**/*.kt` under each module's `src` — the production source sets, spelled as a pattern
    // rather than a configuration-time directory listing, so a source set added later (an `appleMain`
    // intermediate, say) is scanned without depending on the configuration cache noticing the new
    // directory. The source-set name is part of the RELATIVE fingerprint, so moving a file out of a
    // `*Main` set invalidates too.
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") }, "*Main/**/*.kt")
    inputs.files(sources).withPropertyName("productionSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val rootPath = rootDir
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827).
    val stamp = layout.buildDirectory.file("verification/forbid-runcatching-under-noncancellable.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    doLast {
        // `[^;{}\n]*` bounds the argument list to one line and cannot swallow the block's own brace.
        val anchor = Regex("""withContext\s*\(\s*[^;{}\n]*\bNonCancellable\b[^;{}\n]*\)\s*\{""")
        val call = Regex("""\brunCatchingCancellable\b""")
        val offenders = sources.files.sortedBy { it.invariantSeparatorsPath }.asSequence().flatMap { file ->
            val raw = file.readText()
            val code = KotlinCodeScanner.stripNonCode(raw)
            // Character interval of every shielded block: from its `{` to the matching `}`.
            val shielded = anchor.findAll(code).mapNotNull { match ->
                var depth = 0
                var j = match.range.last // the `{` itself
                while (j < code.length) {
                    if (code[j] == '{') depth++ else if (code[j] == '}') depth--
                    if (depth == 0) break
                    j++
                }
                (match.range.last..minOf(j, code.length - 1)).takeIf { depth == 0 }
            }.toList()
            if (shielded.isEmpty()) {
                emptySequence()
            } else {
                val rawLines = raw.lines()
                call.findAll(code)
                    .filter { hit -> shielded.any { hit.range.first in it } }
                    .map { hit ->
                        val line = code.take(hit.range.first).count { it == '\n' } + 1
                        "${file.relativeTo(rootPath)}:$line  ${rawLines.getOrElse(line - 1) { "" }.trim()}"
                    }
            }
        }.toList()
        if (offenders.isNotEmpty()) {
            error(
                "`runCatchingCancellable` inside a `withContext(NonCancellable)` block (#1803). Inside the " +
                    "shield your own job is never cancelled, so every `CancellationException` reachable there " +
                    "is callee-minted (a `withTimeout` in the callee) — rethrowing it ABORTS the cleanup the " +
                    "shield exists to guarantee, skipping every remaining close. Replace it with a plain " +
                    "`try` / `catch (failure: Throwable)` + debug log, one guard PER cleanup item. An " +
                    "`ensureActive()` there is dead (`NonCancellable.isActive` is always true) but harmless " +
                    "— `CompositeSeam.discardOrphanedPly`/`detachPly` keep one for symmetry. Settled " +
                    "patterns: `NwLoom.discardUnreturnedSeam`, `CompositeSeam.discardOrphanedPly`. If an " +
                    "inner `withTimeoutOrNull` is in the way, hoist the `try`/`catch` outside it:\n  " +
                    offenders.joinToString("\n  "),
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok\n")
    }
}

// Guard: forbid a cancellation RETHROW placed directly around a `withTimeout` bound (#2292), and the
// opposite mistake, a timeout caught by TYPE and so claimed whoever's it was (#4393, rule C).
//
// WHY A SCAN. Rule C's stronger option would be a type, and the type is kotlinx.coroutines' own: its
// `TimeoutCancellationException` does not publicly say which bound expired. Nor is there a
// type-resolving linter here (#2540). What is left is the name in a `catch` header, which is lexical.
//
// The sibling above bans `runCatchingCancellable` inside a `NonCancellable` shield. This one bans
// the unshielded dual, and it is the more common shape: a bound is written *because* the caller has
// something to do when it expires, and then a rethrow above the handler makes that handler dead for
// exactly the expiry it was written for. Three sites shipped this way — `ServerCluster.admitLearner`
// (the room was never left, so the accepted connection leaked), `MultipeerCrossProcessProbe`'s two
// probe bounds (removed with `:kuilt-multipeer` in #4187; the probe died on an escaping cancellation instead of reporting `passed = false`),
// and `:spike`'s scenario harness (a timing-out scenario stopped the whole suite with no report).
// All three were silent, because the escaping throwable IS a cancellation: the coroutine is
// **cancelled rather than failed**, so no handler runs and no stack trace is printed.
//
// The predicate, and what clears each rule, is documented on `CancellationRethrowAroundBoundScanner`
// above. `withTimeoutOrNull` is not matched and needs no exemption.
//
// SCOPE is production `*Main` source sets, matching the sibling. Every real instance of rules A and B
// was in a `*Main` set, and confining it there is what lets the guard have NO allowlist: the one
// remaining in-tree occurrence of those is `RunCatchingCancellableTest`, which exhibits
// it deliberately to pin the trap on the primitive. An exemption for that would be an exemption
// nobody could see expiring — the failure mode this build script names elsewhere. Rule C's shape is
// also in some `*Test` sources, where the bound and its only caller are in the one file.
//
// KNOWN BLIND SPOTS, stated rather than implied. **A lexical scan is a backstop, not a proof.**
//   * A rethrow reached through a HELPER is invisible in both directions — a `withTimeout` inside a
//     function called from the `try`, or a `try` in a caller of a function that bounds itself. That
//     is not hypothetical: `:spike`'s `runSuite` guard sits two hops above the `withTimeout` that
//     defeated it, and nothing here would have flagged it. The scanner sees ONE lexical block.
//   * A `withTimeout` inside a nested `launch {}`/`async {}` within the `try` does not propagate to
//     that `try` at all, so flagging it would be a false positive. Zero in-tree sites have the shape;
//     if one appears, narrow the rule rather than exempting the file.
//   * `catch (e: Exception)` / `catch (e: Throwable)` with a hand-written
//     `if (e is CancellationException) throw e` is the same defect and is NOT matched — rule A keys
//     on the catch HEADER. The token is greppable; this paragraph is the guard on it.
//   * Likewise rule C and a hand-written `if (e is TimeoutCancellationException)`, or an import alias.
//   * Rule C refuses the by-type clause and nothing else. A broad `catch (e: Throwable)` with
//     `ensureActive()` around a `withTimeout` still takes a timeout from inside the block as the
//     bound's; it is unflagged because such a handler usually treats every failure alike. One whose
//     message claims the bound's expiry ("timed out after …") is the #4406 defect again.
//   * `:spike` is a subproject only under `-PincludeSpike`, so its sources are not in `subprojects`
//     on the required gate — same limit the sibling guards carry. The `:spike` fix in #2292 is
//     therefore held by review, not by this task.
val forbidCancellationRethrowAroundBound by tasks.registering {
    group = "verification"
    description = "Fails if a CancellationException rethrow wraps a withTimeout (#2292), or a timeout is caught by type without asking whose it was (#4393)."
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") }, "*Main/**/*.kt")
    inputs.files(sources).withPropertyName("productionSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val rootPath = rootDir
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827).
    val stamp = layout.buildDirectory.file("verification/forbid-cancellation-rethrow-around-bound.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    doLast {
        val selfTest = CancellationRethrowAroundBoundScanner.selfTestFailures()
        if (selfTest.isNotEmpty()) {
            error(
                "The timeout-bound scanner does not agree with its own positive control, so this " +
                    "guard's verdict, in EITHER direction, means nothing:\n  " + selfTest.joinToString("\n  "),
            )
        }
        val offenders = sources.files.sortedBy { it.invariantSeparatorsPath }.flatMap { file ->
            val raw = file.readText()
            if ("withTimeout" !in raw && "TimeoutCancellationException" !in raw) return@flatMap emptyList<String>()
            val rawLines = raw.lines()
            CancellationRethrowAroundBoundScanner.violations(KotlinCodeScanner.stripNonCode(raw)).map {
                "${file.relativeTo(rootPath).invariantSeparatorsPath}:${it.line}  [${it.rule}] ${it.detail}\n" +
                    "      ${rawLines.getOrElse(it.line - 1) { "" }.trim()}"
            }
        }
        if (offenders.isNotEmpty()) {
            error(
                "A timeout is mistaken for the caller's cancellation, or the caller's for ours. " +
                    "`TimeoutCancellationException` IS a `CancellationException`, and its type does not say " +
                    "whose bound expired. `withTimeoutOrNull` plus an explicit throw avoids all three rules.\n" +
                    "  Rules A and B (#2292): the bound's OWN expiry is rethrown past the handler written " +
                    "for it. The escaping throwable is a cancellation, so the coroutine reads as CANCELLED " +
                    "rather than FAILED: no handler, no stack trace.\n" +
                    "  Rule A (try/catch): open a single `catch (e: Throwable)` with " +
                    "`currentCoroutineContext().ensureActive()` as its first statement — it rethrows only " +
                    "when THIS job is genuinely cancelled and lets a callee-minted timeout fall through " +
                    "(`ServerCluster.admitLearner` is the pattern).\n" +
                    "  Rule B (runCatchingCancellable): the helper rethrows unconditionally, so nothing " +
                    "clears it — use `withTimeoutOrNull` plus an explicit non-cancellation throw " +
                    "(`RunCatchingCancellableTest.withTimeoutOrNullPlusAnExplicitThrowIsCapturedAsAFailure` shows the shape).\n" +
                    "  Rule C (catch by type, #4393, #4406): a caller's own shorter `withTimeout`, and a " +
                    "`withTimeout` inside the block, are caught too and reported as this one. Use " +
                    "`withTimeoutOrNull(…) ?: throw …`, which answers null only for its own expiry " +
                    "(`MultiNodeRaftSim.awaitOrDump` is the pattern; bound `T : Any` if the block could " +
                    "return null). `ensureActive()` in the clause does not clear it: it lets only the " +
                    "caller's go by.\n" +
                    "  A lexical scan cannot see these constructs through a HELPER, so this is a backstop, " +
                    "not a proof:\n  " +
                    offenders.joinToString("\n  "),
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — positive control agreed on all ${CancellationRethrowAroundBoundScanner.arms} arms\n")
    }
}

// Guard: forbid bare `kotlin.runCatching` anywhere in the tree (#1329).
//
// WHAT IS BANNED. `runCatching` catches `Throwable`, and `CancellationException` is a `Throwable`.
// In any suspend or coroutine context that turns a structured-concurrency cancel into an ordinary
// `Result.failure` — the coroutine keeps running inside a scope that has been told to stop, the
// cancel is never observed, and nothing anywhere reports an error. It is the quietest bug shape in
// the codebase. The fix is `runCatchingCancellable` (`:kuilt-core`), which rethrows every
// `CancellationException` and captures the rest.
//
// WHY A GRADLE GUARD AND NOT A LINTER RULE. detekt was dropped in #2540, so today there is no
// linter to reach for at all — but this guard predates that, and the reason it was written as a
// source scan is the reason not to re-propose one. The ban was supposed to be
// `ForbiddenMethodCall: kotlin.runCatching` in `detekt.yml`; #1086 specified it, the PR that closed
// #1086 (#1133) shipped the conversions and dropped the gate, and when the gate was finally tried it
// turned out not to work at all: `ForbiddenMethodCall` resolved NO kotlin-stdlib callee in that KMP
// setup — reproduced with caches off on real `jvmMain`/`jvmTest` sources, where
// `UnsafeCallOnNullableType` fired (so type resolution WAS active) and `ForbiddenComment` fired (so
// the style ruleset WAS applied), yet `ForbiddenMethodCall` matched neither `kotlin.runCatching` nor
// `kotlin.io.println`. It silently no-opped on stdlib callees. The rule would also have missed
// `:spike`, which never had a detekt task at all (#1796). So: a source scan, which covers the tree
// by construction, and which a linter's per-source-set task graph never did. Corollary — an
// `@Suppress("ForbiddenMethodCall")` names nothing now and named nothing then. Do not write one.
//
// SCOPE IS BLANKET — production AND test, unlike the `*Main`-only NonCancellable guard above. The
// real rule is narrower ("in any suspend or coroutine context"), but deciding lexically whether a
// given line sits in one is exactly the problem the sibling guard's scanner shows to be hard, and
// its failure mode is a SILENT false negative. A blanket ban fails the other way — loud, and cleared
// in one line. It also makes the marker sweep worth having: before it, a reader could not tell a
// deliberate bare `runCatching` from an oversight, and that indistinguishability is how the class
// regenerates.
//
// THE ESCAPE HATCH is a line-scoped marker with a MANDATORY reason:
//
//     // ALLOW-runCatching: raw daemon Thread, not a coroutine — no cancellation to swallow.
//     thread(isDaemon = true) { runCatching { pump() } }
//
// It must sit trailing on the offending line or on the line immediately above — line-tight, so it
// cannot silently cover a `runCatching` added to the same function later, which is precisely what
// `@Suppress` (declaration-scoped) would do. A marker with an EMPTY reason is itself a violation:
// the reason is the entire value of the sweep. Markers are comments, so the marker is matched
// against the RAW text while the call is found in the STRIPPED text; `stripNonCode` preserves
// newlines, so the two line-index spaces coincide.
//
// DETECTION. `(?<![A-Za-z0-9_])runCatching\s*[({]` over `KotlinCodeScanner.stripNonCode` output.
// Stripping is not optional here: `runCatching` appears in PROSE in several scanned files,
// including a `[runCatching]` KDoc link inside `RunCatchingCancellable.kt` itself. The right-hand
// `\s*[({]` is what keeps the ban off the longer names that merely share the prefix —
// `runCatchingCancellable` and the in-tree helpers `runCatchingBroadcast` / `runCatchingClosed` /
// `runCatchingAddLink` / `runCatchingAdmit` all continue with a letter, not `(` or `{`.
//
// KNOWN COVERAGE EDGES, stated rather than fixed: `:spike` is only a subproject under
// `-PincludeSpike`, so it is absent from `subprojects` on a normal build; and `build-logic/` is a
// separate included build with its own `subprojects`. Neither is scanned. Both are out of the
// runtime library, which is where a swallowed cancel actually costs something.
val forbidBareRunCatching by tasks.registering {
    group = "verification"
    description = "Fails if any source calls bare runCatching without an ALLOW-runCatching marker — use runCatchingCancellable (#1329)."
    // ALL source sets, production and test: `**/*.kt` under each module's `src`, which also picks up
    // the plain-JVM layout (`:kuilt-scale`'s `src/test`) that a `*Main`/`*Test` pattern would miss.
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") })
    inputs.files(sources).withPropertyName("kotlinSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict is
    // a pure function of file contents — there is no allowlist, the markers live in the sources
    // themselves — so a RELATIVE fingerprint hit genuinely means "this exact source was verified".
    val stamp = layout.buildDirectory.file("verification/forbid-bare-runcatching.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val call = Regex("""(?<![A-Za-z0-9_])runCatching\s*[({]""")
        // Group 1 is everything after the colon; blank ⇒ a reasonless marker, itself a violation.
        val marker = Regex("""//\s*ALLOW-runCatching:(.*)""")
        val unmarked = mutableListOf<String>()
        val reasonless = mutableListOf<String>()
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            val code = KotlinCodeScanner.stripNonCode(raw)
            if (!call.containsMatchIn(code)) return@forEach
            val rawLines = raw.lines()
            call.findAll(code).forEach { hit ->
                val line = code.take(hit.range.first).count { it == '\n' } + 1
                // Trailing on the same line, or the line immediately above. Deliberately NOT a
                // multi-line lookback window — line-tight is the point.
                val candidates = listOfNotNull(rawLines.getOrNull(line - 1), rawLines.getOrNull(line - 2))
                val reasons = candidates.mapNotNull { marker.find(it)?.groupValues?.get(1)?.trim() }
                val where = "${file.relativeTo(rootPath)}:$line  ${rawLines.getOrElse(line - 1) { "" }.trim()}"
                when {
                    reasons.any { it.isNotEmpty() } -> Unit // exempt
                    reasons.isNotEmpty() -> reasonless += where
                    else -> unmarked += where
                }
            }
        }
        if (unmarked.isNotEmpty() || reasonless.isNotEmpty()) {
            val detail = buildString {
                if (unmarked.isNotEmpty()) {
                    append("\n  ").append(unmarked.joinToString("\n  "))
                }
                if (reasonless.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-runCatching:` marker with an EMPTY reason is itself a violation — ")
                    append("the reason is the whole point. Say why this site is not a coroutine context, or why ")
                    append("catching the cancellation is deliberate:\n  ")
                    append(reasonless.joinToString("\n  "))
                }
            }
            error(
                "Bare `runCatching` found (#1329). It catches `Throwable`, and `CancellationException` " +
                    "is one — in a suspend or coroutine context it converts a structured-concurrency " +
                    "cancel into an ordinary `Result.failure`, so the cancel is never observed and " +
                    "nothing reports an error. Use `runCatchingCancellable` (`us.tractat.kuilt.core`), " +
                    "which rethrows cancellation and captures the rest. If this site genuinely is not a " +
                    "coroutine context (a raw `Thread`/`thread {}` body, a non-suspend `close()`), or the " +
                    "cancellation really must be caught (a test asserting on it), keep it and say so in a " +
                    "marker on this line or the line above:\n" +
                    "      // ALLOW-runCatching: <why this is safe>\n" +
                    "  `@Suppress(\"ForbiddenMethodCall\")` is NOT the escape hatch — it names a detekt " +
                    "rule, and this repo has no detekt (#2540); even when it did, that rule never " +
                    "fired, which is what #1329 exists to fix." +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${sources.files.size} Kotlin sources scanned\n")
    }
}

// Guard: forbid `kotlin.assert` anywhere in the tree (#2119).
//
// WHAT IS BANNED. `kotlin.assert` is not an assertion primitive — whether it checks anything is a
// property of the LAUNCHER, not of the code. On the JVM it is `-ea`-gated and works here only
// because Gradle's `Test` task happens to default `enableAssertions = true`; outside Gradle, or
// under a runner that does not, every one of these lines silently evaluates to nothing. Off the JVM
// the gating is per-platform and different again. The fix is any UNCONDITIONAL throw: `check(…)` /
// `require(…)` for a precondition, `assertTrue(…)` / `assertEquals(…)` from `kotlin.test` for a
// test assertion.
//
// WHY A GUARD AND NOT A REVIEW HABIT. #2112 migrated `:kuilt-raft`'s pure Raft model check to
// `commonTest` and found ALL FIVE Raft safety invariants — Election Safety, Log Matching, State
// Machine Safety, Leader Completeness, Compaction Completeness — written with `kotlin.assert`.
// They had passed for their whole life by launcher grace, and the move to `commonTest` would have
// made that live on precisely the platforms it added. Nothing had stopped it, so it accumulated.
// Fixing the last three call sites was ten minutes; this task is the actual deliverable. Same
// reason `forbidBareRunCatching` is a source scan and was never a detekt rule: `ForbiddenMethodCall`
// resolved no kotlin-stdlib callee in this KMP setup (see #1329's note above), so a detekt ban on
// `kotlin.assert` would have silently no-opped — the exact failure shape this guard exists to end.
// detekt is gone entirely as of #2540; the argument survives it, because it is about what a
// call-site rule can see, not about which tool ships it.
//
// SCOPE IS BLANKET — production AND test, which is the point rather than an over-reach: this
// idiom's home is test sources, so a `*Main`-only scoping (the one
// `forbidRunCatchingCancellableUnderNonCancellable` uses, for its own reasons) would cover none of
// the population. `**/*.kt` under each module's `src` also picks up `commonSamples` (compiled into
// `commonTest`) and the plain-JVM `src/test` layout that a `*Main`/`*Test` pattern would miss.
//
// A hit under `src/common*` is the worst case and is TAGGED `[commonSource]` in the report: it
// compiles for every target the module declares, so it is green on JVM and inert on Native/wasm at
// the same time. That is why the tag exists — the whole list is banned either way.
//
// THERE IS NO ESCAPE HATCH, deliberately, and the contrast with `forbidBareRunCatching` above is
// the reason. That guard's real rule is NARROWER than what it can see lexically ("bare
// `runCatching` in a coroutine context"), so a blanket lexical ban necessarily over-fires and needs
// an `// ALLOW-runCatching:` marker to clear the legitimate remainder. Here the real rule and the
// lexical rule COINCIDE: there is no context in this codebase in which a launcher-gated check is
// the right primitive, so there is nothing for a marker to except. Surveyed before choosing —
// the tree contains zero user-defined `fun assert(` and zero receiver-qualified `.assert(`, so the
// false-positive population a hatch would serve is empty. And a hatch on a SILENCE bug is how the
// idiom survives: `// ALLOW-assert: debug-only sanity check` is exactly what all five Raft
// invariants would have carried. If an unforeseen legitimate site ever appears, the cheap clear is
// to rename the function (shadowing `kotlin.assert` is confusing on its own terms); adding a hatch
// later is a small PR, removing one after it has become idiom is not.
//
// DETECTION. `(?<![A-Za-z0-9_.])(kotlin\.)?assert\s*\(` over `KotlinCodeScanner.stripNonCode`
// output. The lookbehind is the whole guard: without it the pattern eats `assertEquals(`,
// `assertTrue(`, `assertAll(`, `assertContentEquals(`, `assertFailsWith(` — ~9,000 call sites
// across ~1,400 files, i.e. it would fail on everything. Excluding `.` keeps a hypothetical
// `receiver.assert(…)` out; the explicit `(kotlin\.)?` alternative puts the fully-qualified form of
// the banned function itself back IN, which the bare `[^A-Za-z0-9_.]` boundary would have missed.
// Stripping is defensive rather than load-bearing today (no prose hit exists), but this issue's own
// text is quotable into a KDoc, and the sibling guards all strip.
//
// KNOWN COVERAGE EDGES, stated rather than fixed, and the same set `forbidBareRunCatching` carries:
// `:spike` is a subproject only under `-PincludeSpike` so it is absent from `subprojects` on a
// normal build; `build-logic/` is a separate included build; `*.kts` is not scanned. Also
// undetected: an import alias (`import kotlin.assert as sanityCheck`). All are currently empty of
// the idiom, and none is the runtime library, which is where a check that evaporates costs
// something.
val forbidKotlinAssert by tasks.registering {
    group = "verification"
    description = "Fails if any source calls kotlin.assert — it is launcher-gated, so it may check nothing (#2119)."
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") })
    inputs.files(sources).withPropertyName("kotlinSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a pure function of file contents — there is no allowlist and no in-source marker — so a
    // RELATIVE fingerprint hit genuinely means "this exact source was verified".
    val stamp = layout.buildDirectory.file("verification/forbid-kotlin-assert.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val call = Regex("""(?<![A-Za-z0-9_.])(kotlin\.)?assert\s*\(""")
        val offenders = mutableListOf<String>()
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            val code = KotlinCodeScanner.stripNonCode(raw)
            if (!call.containsMatchIn(code)) return@forEach
            val rawLines = raw.lines()
            // Compiles for every target the module declares — green on JVM, inert on Native/wasm.
            val shared = "/src/common" in file.invariantSeparatorsPath
            call.findAll(code).forEach { hit ->
                val line = code.take(hit.range.first).count { it == '\n' } + 1
                offenders += (if (shared) "[commonSource] " else "") +
                    "${file.relativeTo(rootPath)}:$line  ${rawLines.getOrElse(line - 1) { "" }.trim()}"
            }
        }
        if (offenders.isNotEmpty()) {
            error(
                "`kotlin.assert` found (#2119). It is `-ea`-gated on the JVM and gated differently " +
                    "per platform elsewhere, so whether it checks anything is a property of the " +
                    "LAUNCHER, not of this code — it passes today only because Gradle's `Test` task " +
                    "defaults `enableAssertions = true`. Use an UNCONDITIONAL throw instead: " +
                    "`check(cond) { \"…\" }` or `require(cond) { \"…\" }` for a precondition, " +
                    "`assertTrue(cond, \"…\")` / `assertEquals(…)` from `kotlin.test` for a test " +
                    "assertion. There is no marker to opt out with, deliberately — see this guard's " +
                    "note in the root `build.gradle.kts`; a site tagged `[commonSource]` is the worst " +
                    "case, green on JVM and inert on Native/wasm at once:\n  " +
                    offenders.joinToString("\n  "),
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${sources.files.size} Kotlin sources scanned\n")
    }
}

// Guard: forbid a production dispatcher or `GlobalScope` in TEST sources (#1934; the bug class is #340).
//
// WHAT IS BANNED. `Dispatchers.Default` / `.IO` / `.Main` / `.Unconfined` and `GlobalScope`, in any
// test source set. A real dispatcher under `runTest` decouples the work from the virtual clock: the
// test's assertions run on the test scheduler while the subject runs on real threads, so what the
// test observes depends on how fast the box is. The fix is `StandardTestDispatcher(testScheduler)`
// (FIFO at each virtual instant) — or `UnconfinedTestDispatcher(testScheduler)` where eager-inline
// ordering cannot affect the outcome. See `docs/testing-coroutine-determinism.md`.
//
// WHY A GUARD AND NOT A LINTER RULE — and this rule DID have a detekt half until #2540, so the
// answer is specific and was measured rather than argued. `config/detekt/detekt-test.yml`
// configured `ForbiddenImport` on `kotlinx.coroutines.Dispatchers` and `…GlobalScope`. That rule
// was real and did fire, but it was blind in two directions at once:
//
//   * it saw only the `import` FORM, so a fully-qualified `kotlinx.coroutines.Dispatchers.Default`
//     — which needs no import — was invisible to it by construction; and
//   * it ran only where `kuilt.detekt-kmp` wired the test config, i.e. `detektJvmTest` +
//     the two `androidUnitTest` tasks. detekt generated NO task for `commonTest` at all, and none
//     for `appleTest`/`iosTest`/`macosArm64Test`/`wasmJsTest` or the plain-JVM `src/test` layout —
//     so most of kuilt's tests were never scanned by it (#1960).
//
// Both directions were re-proved by experiment before the rule was removed, on four planted probes
// (#2540): an `import …Dispatchers` and an `import …GlobalScope` in `jvmTest` — detekt RED, this
// guard RED; the same import in `commonTest` — detekt BLIND, this guard RED; and a member import
// `import kotlinx.coroutines.Dispatchers.Default` in `jvmTest`, which `ForbiddenImport`'s exact
// path match does not cover — detekt BLIND, this guard RED. Strict superset, no gap, which is why
// deleting the detekt half cost nothing.
//
// The config header used to name `@Suppress("ForbiddenMethodCall")` as the sanctioned escape hatch
// for the deliberate harnesses, immediately above that live `ForbiddenImport` stanza, so the two
// read as equivalent while only one did anything: `ForbiddenMethodCall` was configured in NEITHER
// detekt config, and #1329 established it could not work here anyway (it resolves no kotlin-stdlib
// callee in this KMP setup and silently no-ops). Twenty-one of those annotations had accumulated.
// A source scan has neither blind spot — it reads files, so every test source set is covered by
// construction, and it can enforce what an `@Suppress` structurally cannot: that a REASON exists.
//
// WHY THE IMPORT IS A VIOLATION AND NOT JUST THE USE. This is the load-bearing design decision, and
// it is what makes a lexical scan complete rather than approximate. There are exactly two ways to
// reach `Dispatchers` in Kotlin — import it, or fully qualify it — so those two spellings are the
// whole language surface, and the import is a per-file choke point that every bare `Dispatchers.IO`
// in that file passes through. Scanning USES instead would need a marker on each of ~76 call sites
// (ten in one file) to buy the same property; scanning the import buys it once per file, on the line
// a reader already looks at, and is the granularity the `@file:Suppress("ForbiddenImport")`
// convention it replaces already used.
//
// The residual, stated rather than hidden: a file already marked as a real-threading harness can
// gain a new careless `Dispatchers.Default` without the guard noticing. That is accepted — by then
// the file is a harness whose every test runs on real threads, which is a far smaller blast radius
// than a virtual-time test file quietly acquiring its first real dispatcher, which IS caught.
//
// THE ESCAPE HATCH is a line-scoped marker with a MANDATORY reason:
//
//     import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real-socket example — blocking reads need a real IO dispatcher
//
// Trailing on the offending line or on the line immediately above — line-tight, like #1329's
// `// ALLOW-runCatching:`. A marker with an EMPTY reason is itself a violation: the reason is the
// entire value of the sweep, and it is the one thing the `@Suppress` this replaces could not require.
// Markers are comments, so they are matched against the RAW text while the offence is found in the
// STRIPPED text; `stripNonCode` preserves newlines, so the two line-index spaces coincide.
//
// DETECTION — two regexes over `KotlinCodeScanner.stripNonCode` output.
//
// The import form enumerates every spelling that brings the object into scope, because an exclusion
// is where a lexical guard loses a true positive: plain (`import kotlinx.coroutines.Dispatchers`),
// MEMBER (`…Dispatchers.IO`, then bare `IO`), STAR (`…Dispatchers.*`), ALIASED (`… as D`, then
// `D.IO`), and the PACKAGE WILDCARD (`import kotlinx.coroutines.*`, then bare `Dispatchers.IO`).
// The wildcard over-fires slightly — a file importing the package only for `launch` is asked for a
// marker — and is in anyway: it is the one spelling that would otherwise be a silent hole, and the
// tree contains zero of them. Whitespace is legal around every dot in an import, hence the `\s*`.
//
// The fully-qualified form is the same identifier chain outside an import. Stripping is load-bearing
// for BOTH, not decorative: `WebSocketPingHalfOpenTest.kt`'s KDoc says the looms do "not import
// `kotlinx.coroutines.Dispatchers`", which is prose that names the banned chain exactly.
//
// KNOWN COVERAGE EDGES, stated rather than fixed:
//   * `src/commonSamples/` is NOT scanned. Samples compile into `commonTest` but demonstrate the
//     PRODUCTION API, where a real dispatcher is often the correct thing to show.
//   * A test-support module's `commonMain` (`:kuilt-test`, `:kuilt-raft-test`, `:kuilt-deal-test`)
//     is not a test source set and is not scanned, so a helper published from one could hand a real
//     dispatcher to a test that itself looks clean. Same edge `detekt-test.yml` always had.
//   * An EXPLICITLY CONSTRUCTED real dispatcher evades this entirely — `newFixedThreadPoolContext`,
//     `newSingleThreadContext`, `Executors.…asCoroutineDispatcher()`. That is not an oversight but
//     it is not nothing either: five `:kuilt-otel*` / `:kuilt-otel-logging` harnesses get their real
//     threads that way. The line drawn here is that those spellings are explicit, local and named
//     at the site, where `Dispatchers.Default` is ambient — and the rule this guard enforces, in
//     `.claude/rules/conventions/kotlin.md` and previously in `detekt-test.yml`, names the four
//     `Dispatchers` members and `GlobalScope`. Widening it is a separate decision, not a bug fix.
//   * `:spike` (a subproject only under `-PincludeSpike`), `build-logic/` (a separate included
//     build) and `*.kts` are unscanned, as with every sibling guard.
val forbidProductionDispatcherInTests by tasks.registering {
    group = "verification"
    description = "Fails if a test source reaches a production dispatcher or GlobalScope without an ALLOW-realDispatcher marker (#1934)."
    // Both test-source layouts: the KMP `src/<target>Test/` and the plain-JVM `src/test/`. And `src/roomPeer*`, the
    // programs that `:examples` runs its tests on (#4572).
    val sources = kotlinSourcesIn(
        subprojects.map { it.projectDir.resolve("src") },
        listOf("*Test/**/*.kt", "test/**/*.kt", "roomPeer*/**/*.kt"),
    )
    inputs.files(sources).withPropertyName("kotlinTestSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict is
    // a pure function of file contents — there is no allowlist, the markers live in the sources
    // themselves — so a RELATIVE fingerprint hit genuinely means "this exact source was verified".
    val stamp = layout.buildDirectory.file("verification/forbid-production-dispatcher-in-tests.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val importForm = Regex(
            """^[ \t]*import\s+kotlinx\s*\.\s*coroutines\s*\.\s*(?:(?:Dispatchers|GlobalScope)(?![A-Za-z0-9_])|\*)""",
            RegexOption.MULTILINE,
        )
        val qualifiedForm = Regex(
            """kotlinx\s*\.\s*coroutines\s*\.\s*(?:Dispatchers|GlobalScope)(?![A-Za-z0-9_])""",
        )
        // Group 1 is everything after the colon; blank ⇒ a reasonless marker, itself a violation.
        val marker = Regex("""//\s*ALLOW-realDispatcher:(.*)""")
        val unmarked = mutableListOf<String>()
        val reasonless = mutableListOf<String>()
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            val code = KotlinCodeScanner.stripNonCode(raw)
            if (!qualifiedForm.containsMatchIn(code) && !importForm.containsMatchIn(code)) return@forEach
            val rawLines = raw.lines()
            fun linesOf(hits: Sequence<MatchResult>): Set<Int> =
                hits.map { code.take(it.range.first).count { c -> c == '\n' } + 1 }.toSet()
            val imports = linesOf(importForm.findAll(code))
            // An import line matches the qualified form too — report it once, as the import it is.
            val qualified = linesOf(qualifiedForm.findAll(code)) - imports
            (imports + qualified).sorted().forEach { line ->
                // Trailing on the same line, or the line immediately above. Deliberately NOT a
                // multi-line lookback window — line-tight is the point.
                val candidates = listOfNotNull(rawLines.getOrNull(line - 1), rawLines.getOrNull(line - 2))
                val reasons = candidates.mapNotNull { marker.find(it)?.groupValues?.get(1)?.trim() }
                val kind = if (line in imports) "import" else "fully-qualified"
                val where = "${file.relativeTo(rootPath)}:$line  [$kind]  " +
                    rawLines.getOrElse(line - 1) { "" }.trim()
                when {
                    reasons.any { it.isNotEmpty() } -> Unit // exempt
                    reasons.isNotEmpty() -> reasonless += where
                    else -> unmarked += where
                }
            }
        }
        if (unmarked.isNotEmpty() || reasonless.isNotEmpty()) {
            val detail = buildString {
                if (unmarked.isNotEmpty()) {
                    append("\n  ").append(unmarked.joinToString("\n  "))
                }
                if (reasonless.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-realDispatcher:` marker with an EMPTY reason is itself a ")
                    append("violation — the reason is the whole point, and is the one thing the ")
                    append("`@Suppress` this replaces could not require. Say why this harness needs ")
                    append("real threads:\n  ")
                    append(reasonless.joinToString("\n  "))
                }
            }
            error(
                "A production dispatcher or `GlobalScope` is reachable from a test source (#1934). " +
                    "Under `runTest` a real dispatcher decouples the subject from the virtual clock, " +
                    "so what the test observes depends on how fast the box is — the #340 bug class. " +
                    "Use `StandardTestDispatcher(testScheduler)`, or " +
                    "`UnconfinedTestDispatcher(testScheduler)` where eager-inline ordering cannot " +
                    "matter; prefer the published harnesses (`raftSimTest` / `warpSimTest`), which " +
                    "wire one in. A `[fully-qualified]` hit needs no import, which is exactly why an " +
                    "import-matching linter rule could never see it. If this really is a deliberate " +
                    "real-threading harness — a true-parallelism stress probe, a callback-thread " +
                    "regression test, a `runBlocking` benchmark, a real socket — keep it and say so " +
                    "in a marker on this line or the line above:\n" +
                    "      // ALLOW-realDispatcher: <why this harness needs real threads>\n" +
                    "  An `@Suppress(\"…\")` is NOT the escape hatch — those name detekt rules, and " +
                    "this repo has no detekt (#2540); the marker above is the only mechanism." +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${sources.files.size} Kotlin test sources scanned\n")
    }
}

// The seeded-draw scanner behind `forbidHashOrderedSeededDraw` (#2592). Same `object` rationale as
// its siblings: a script-level object keeps the walk out of the task action's closure, so the
// configuration cache never has to serialize the `Build_gradle` script instance.
//
// It answers one question per `.random(`/`.shuffled(` in a test source: **did the collection this
// draw indexes into get its order from a hash table?** `Collection<T>.random(Random)` is
// `elementAt(nextInt(size))`, so on a `Set` or a `Map`'s views the *seed* picks a position and the
// *bucket layout* picks which element sits there — and JVM and Kotlin/Native disagree about bucket
// layout. The seed is portable; the trajectory is not.
//
// Two spellings, because the real one was not on a single line:
//   * INLINE — `honest.entries.filter { … }.random(rnd)`, the hazard and the draw in one expression.
//   * ASSIGNED — `val chargers = honest.entries.filter { … }` on one line and `chargers.random(rnd)`
//     two lines later, which is the shape #2592 actually shipped as. A name is tainted by a
//     hash-ordered right-hand side and un-tainted by a later assignment that is not, so a reused
//     name cannot carry a stale verdict forward.
//
// A right-hand side that ALREADY imposes an order (`sorted`/`sortedBy`/`sortedWith`/
// `sortedDescending`) is cleared — that is the fix, so recognising it is what makes the guard
// something you can act on rather than route around.
//
// ── KNOWN LIMITS, stated because the issue is explicit that they exist ──────────────────────────
// This catches the *greppable* half of a hazard whose greppable half is the smaller one.
//   * **`groupBy` is invisible.** It returns a `LinkedHashMap`, so it is deterministic *given a
//     deterministic input order* — the hazard lives in its input, one hop away, and there is no
//     container name to key on. The issue names it for exactly this reason.
//   * **Taint does not propagate through a helper, a field or a function return.** `val ks =
//     orderedKeys()` is invisible; only the syntactic right-hand side is read.
//   * **Only `.random(`/`.shuffled(` count as draws.** `.first()`/`.last()`/`[i]` on a hash-ordered
//     collection have the same property, but in this tree they are overwhelmingly benign assertions
//     over interchangeable elements (`sim.nodes.values.first()`), and a guard that reds on 14 of
//     those to catch one real site is a guard people learn to route around. Measured, not assumed:
//     including them took the population from 1 to 15.
// So a green here is evidence about explicit `Set`/`Map`-view draws, and nothing else. The rule the
// guard backs is the prose one in `.claude/rules/conventions/kotlin.md` — *a seeded generator must
// impose its own total order on any collection it walks* — which is broader than what any lexical scan can see.
//
// ── NO BASELINE, and that is a measurement, not an omission ────────────────────────────────────
// Run against `origin/main` at the time it was written, this reports exactly the two `chargers`
// draws in `EntitlementLedgerConservationTest` (the #2592 site) plus one genuine second instance in
// `ORMapDualTrackTest`, whose `ORMap.keys` is a `HashMap`'s key set. All three are fixed in the same
// PR, so the correct number of grandfathered entries is zero and the escape hatch is a marker with a
// mandatory reason, as in `forbidProductionDispatcherInTests`.
object HashOrderedDrawScanner {
    // `.entries` NOT followed by `(` — `storage.entries(fromIndex = 1L)` is an ordered `List`-
    // returning function on a Raft log, and matching it was 10 of the 15 false positives above.
    private val HASH_ORDERED = Regex("""\.(entries|keys|values)\b(?!\s*\()|\btoHashSet\s*\(|\bHashSet\s*\(""")
    private val ORDERED = Regex("""\.sorted(By|With|Descending)?\s*\(?""")
    private val ASSIGN = Regex("""^\s*(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::[^=]*)?=\s*(.*)$""")
    private val NAMED_DRAW = Regex("""\b([A-Za-z_][A-Za-z0-9_]*)\s*\.\s*(random|shuffled)\s*\(""")
    private val INLINE_DRAW =
        Regex("""\.(entries|keys|values)\b(?!\s*\()[^\n]*?\.\s*(random|shuffled)\s*\(""")

    /** 1-based line numbers in [code] carrying an unordered hash-backed seeded draw. */
    fun violations(code: String): List<Int> {
        val hits = sortedSetOf<Int>()
        val tainted = HashMap<String, Int>()
        code.lines().forEachIndexed { index, line ->
            val lineNo = index + 1
            if (INLINE_DRAW.containsMatchIn(line) && !ORDERED.containsMatchIn(line)) hits += lineNo
            NAMED_DRAW.findAll(line).forEach { if (it.groupValues[1] in tainted) hits += lineNo }
            val assign = ASSIGN.find(line) ?: return@forEachIndexed
            val (name, rhs) = assign.groupValues[1] to assign.groupValues[2]
            if (HASH_ORDERED.containsMatchIn(rhs) && !ORDERED.containsMatchIn(rhs)) {
                tainted[name] = lineNo
            } else {
                tainted.remove(name)
            }
        }
        return hits.toList()
    }
}

val forbidHashOrderedSeededDraw by tasks.registering {
    group = "verification"
    description = "Fails if a seeded test draw indexes into a hash-ordered collection (#2592)."
    // Both test-source layouts, exactly as `forbidProductionDispatcherInTests` scopes itself.
    val sources = kotlinSourcesIn(
        subprojects.map { it.projectDir.resolve("src") },
        listOf("*Test/**/*.kt", "test/**/*.kt"),
    )
    inputs.files(sources).withPropertyName("kotlinTestSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stamp = layout.buildDirectory.file("verification/forbid-hash-ordered-seeded-draw.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        // Group 1 is everything after the colon; blank ⇒ a reasonless marker, itself a violation.
        val marker = Regex("""//\s*ALLOW-hashOrderedDraw:(.*)""")
        val unmarked = mutableListOf<String>()
        val reasonless = mutableListOf<String>()
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            val rawLines = raw.lines()
            HashOrderedDrawScanner.violations(KotlinCodeScanner.stripNonCode(raw)).forEach { line ->
                // Trailing on the same line, or the line immediately above — line-tight, as in
                // `forbidProductionDispatcherInTests`.
                val candidates = listOfNotNull(rawLines.getOrNull(line - 1), rawLines.getOrNull(line - 2))
                val reasons = candidates.mapNotNull { marker.find(it)?.groupValues?.get(1)?.trim() }
                val where = "${file.relativeTo(rootPath)}:$line  " + rawLines.getOrElse(line - 1) { "" }.trim()
                when {
                    reasons.any { it.isNotEmpty() } -> Unit // exempt
                    reasons.isNotEmpty() -> reasonless += where
                    else -> unmarked += where
                }
            }
        }
        if (unmarked.isNotEmpty() || reasonless.isNotEmpty()) {
            val detail = buildString {
                if (unmarked.isNotEmpty()) append("\n  ").append(unmarked.joinToString("\n  "))
                if (reasonless.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-hashOrderedDraw:` marker with an EMPTY reason is ")
                    append("itself a violation — say why this draw's order cannot matter:\n  ")
                    append(reasonless.joinToString("\n  "))
                }
            }
            error(
                "A seeded draw indexes into a hash-ordered collection (#2592). `Random(seed)` is " +
                    "portable across targets; `HashSet`/`HashMap` iteration order is not, so the " +
                    "same seed walks a DIFFERENT trajectory on the JVM and on Kotlin/Native — and " +
                    "nothing about the resulting number says so. That is what makes a clean, " +
                    "well-run JVM measurement (\"this arm never fires across 80 runs\") silently " +
                    "false on the other targets, and it defeats the usual vacuity drill: a control " +
                    "derived from the JVM observation can sit INSIDE the case the other target " +
                    "reaches. Impose the fixture's own total order at the point of the draw — " +
                    "`.sorted()` / `.sortedBy { … }` — in the TEST, not in the production accessor, " +
                    "which has no reason to pay for it. If the order genuinely cannot matter here, " +
                    "keep it and say so in a marker on this line or the line above:\n" +
                    "      // ALLOW-hashOrderedDraw: <why this draw's order cannot matter>" +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${sources.files.size} Kotlin test sources scanned\n")
    }
}

// Guard: a `-P`-gated probe must not decide its own fate at runtime (#2621).
//
// A `@Test` that reads a gate and returns early reports **passed**, not `skipped`. So a green
// results XML row says the same thing whether the probe did its work or did none of it, which
// defeats the one check that catches an un-run rig — count the test in `build/test-results/`. It is
// the "an unreached rig is green by absence" failure with a green tick on it.
//
// Three sites had it when this landed, and all three were live on `ci-required`: `:kuilt-nw`'s
// `NwConnectionDrainStressTest` and `:kuilt-mdns`'s `MDNSServiceDiscovererIosTest` (both
// `platform.posix.getenv`, both run by `build-native`'s `macosArm64Test iosSimulatorArm64Test`
// WITHOUT their flag) and `:kuilt-conformance`'s `VacuityBreakdownProbe`
// (`System.getProperty(GATE)`, run by `build-jvm`). All three now gate at the **task** level, so an
// un-run probe is absent from the XML instead.
//
// ## Why this is a guard and not a note
//
// **On Kotlin/Native there is no second signal.** `kotlin.test` has no assumption API on native, so
// the JVM remedy (`Assume.assumeTrue`, which reports `skipped`) does not exist there — and duration
// cannot stand in either: `macosArm64Test` reports `time="0.0"` for a run that provably completed
// 3 000 iterations. On the exact target where the gate has to be an env var, nothing distinguishes
// "ran" from "never ran" except the test's own absence. So the rule is not a style preference; it is
// the only mechanism available.
//
// ## What it checks
//
//   * a **`getenv(`** call in a test source — always a gate read, since a K/N test binary has no
//     other channel from Gradle;
//   * a **`System.getProperty(`** whose argument is not one of a short list of JDK/OS properties
//     (`os.name`, `user.dir`, `java.version`, …). A NON-LITERAL argument counts as a gate, which is
//     deliberate and is what would have caught `VacuityBreakdownProbe`'s `getProperty(GATE)`.
//
// A file holding either must also route its verdict through an **assumption** (`assumeTrue` /
// `assumeFalse` / `assumeEnabled`), which throws and is recorded as `skipped`. Otherwise it fails.
//
// ## What it does NOT check, stated rather than discovered later
//
// The assumption test is **file-level**, not per-function: a file with one honest `assumeTrue` and
// one `if (…) return` elsewhere passes. Tightening it would mean walking each function's body, and
// the population does not justify that — eleven files read a gate today and every one of them
// assumes on it. It also cannot see a gate read behind a helper in another file
// (`:kuilt-scale`'s `ScaleTcpTests.enabled` is that shape) — but the *read itself* is what this
// scans, and that read is in `ScaleTcpTests.kt`, which assumes. And it says nothing about a probe
// gated some third way — a file constant, a resource, a hostname probe.
//
// Baseline: none. There is nothing to grandfather — the three offenders are fixed in the same PR —
// and a guard that starts empty is the only kind whose green is worth anything on day one. The
// escape hatch is a line-tight `// ALLOW-selfSkipGate: <reason>`, reason mandatory, for the genuine
// case of a test that reads an environment variable for something other than deciding whether to run.
object RuntimeSelfSkipGateScanner {
    /** One gate read. [kind] is what was found, for the failure message. */
    data class Site(val line: Int, val kind: String)

    /** `System.getProperty(` in either spelling — one line, or `System` then `.getProperty(`. */
    private val SYSTEM_PROPERTY = Regex("""System\s*\.\s*getProperty\s*\(""")

    /** `getenv(`, bare or qualified. The lookbehind excludes `myGetenv(`, not `System.getenv(`. */
    private val GETENV = Regex("""(?<![A-Za-z0-9_])getenv\s*\(""")

    /**
     * JDK/OS properties a test may read without gating anything — matched against the RAW line, since
     * [KotlinCodeScanner.stripNonCode] blanks literal contents. A property NOT on this list, or an
     * argument that is not a string literal at all, counts as a gate.
     */
    private val JDK_PROPERTY = Regex(
        """getProperty\s*\(\s*"(os\.name|os\.arch|os\.version|user\.dir|user\.home|user\.name|""" +
            """java\.version|java\.home|java\.vendor|java\.vm\.name|java\.io\.tmpdir|""" +
            """line\.separator|file\.separator|path\.separator)"""",
    )

    /** An assumption throws and is recorded as `skipped` — the honest JVM spelling of a self-skip. */
    private val ASSUMPTION = Regex("""(?<![A-Za-z0-9_])(assumeTrue|assumeFalse|assumeNotNull|assumeEnabled)\s*\(""")

    fun assumes(code: String): Boolean = ASSUMPTION.containsMatchIn(code)

    /** Gate reads in [code] (already stripped of comments and literals), with 1-based line numbers. */
    fun sites(code: String, rawLines: List<String>): List<Site> {
        fun lineOf(offset: Int) = code.take(offset).count { it == '\n' } + 1
        val hits = mutableListOf<Site>()
        SYSTEM_PROPERTY.findAll(code).forEach { m ->
            // The line of the `(`, not of `System`: the two-line spelling puts the argument there.
            val line = lineOf(m.range.last)
            if (!JDK_PROPERTY.containsMatchIn(rawLines.getOrElse(line - 1) { "" })) {
                hits += Site(line, "System.getProperty")
            }
        }
        GETENV.findAll(code).forEach { hits += Site(lineOf(it.range.first), "getenv") }
        return hits.sortedBy { it.line }
    }
}

val forbidRuntimeSelfSkippingProbe by tasks.registering {
    group = "verification"
    description = "Fails if a -P-gated test decides at runtime whether to run, reporting PASS when it skips (#2621)."
    // Both test-source layouts, exactly as `forbidProductionDispatcherInTests` scopes itself.
    val sources = kotlinSourcesIn(
        subprojects.map { it.projectDir.resolve("src") },
        listOf("*Test/**/*.kt", "test/**/*.kt"),
    )
    inputs.files(sources).withPropertyName("kotlinTestSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stamp = layout.buildDirectory.file("verification/forbid-runtime-self-skipping-probe.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        // Group 1 is everything after the colon; blank ⇒ a reasonless marker, itself a violation.
        val marker = Regex("""//\s*ALLOW-selfSkipGate:(.*)""")
        val unmarked = mutableListOf<String>()
        val reasonless = mutableListOf<String>()
        var scannedGates = 0
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            val rawLines = raw.lines()
            val code = KotlinCodeScanner.stripNonCode(raw)
            val sites = RuntimeSelfSkipGateScanner.sites(code, rawLines)
            if (sites.isEmpty()) return@forEach
            scannedGates += sites.size
            val assumes = RuntimeSelfSkipGateScanner.assumes(code)
            sites.forEach { site ->
                // Trailing on the same line, or the line immediately above — line-tight, as in
                // `forbidProductionDispatcherInTests`.
                val candidates = listOfNotNull(rawLines.getOrNull(site.line - 1), rawLines.getOrNull(site.line - 2))
                val reasons = candidates.mapNotNull { marker.find(it)?.groupValues?.get(1)?.trim() }
                val where = "${file.relativeTo(rootPath)}:${site.line}  (${site.kind})  " +
                    rawLines.getOrElse(site.line - 1) { "" }.trim()
                when {
                    reasons.any { it.isNotEmpty() } -> Unit // exempt
                    reasons.isNotEmpty() -> reasonless += where
                    assumes -> Unit // the file routes its verdict through an assumption ⇒ reports `skipped`
                    else -> unmarked += where
                }
            }
        }
        if (unmarked.isNotEmpty() || reasonless.isNotEmpty()) {
            val detail = buildString {
                if (unmarked.isNotEmpty()) append("\n  ").append(unmarked.joinToString("\n  "))
                if (reasonless.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-selfSkipGate:` marker with an EMPTY reason is itself a ")
                    append("violation — say what this read is for, if not deciding whether to run:\n  ")
                    append(reasonless.joinToString("\n  "))
                }
            }
            error(
                "A test reads a runtime gate without routing its verdict through an assumption " +
                    "(#2621). A `@Test` that reads a flag and returns early reports **passed**, not " +
                    "`skipped`, so a green results XML row cannot distinguish \"ran and passed\" from " +
                    "\"never ran\" — and counting the test in `build/test-results/`, which is this " +
                    "repo's standard check against an un-run rig, sees the same row either way. " +
                    "Duration is not a substitute: Kotlin/Native reports `time=\"0.0\"` for a run that " +
                    "provably completed 3 000 iterations, so on the one target where a gate MUST be an " +
                    "env var the clock is not a witness at all.\n" +
                    "  Fix it one of two ways:\n" +
                    "    * PREFERRED — gate at the TASK level in the module's `build.gradle.kts`, over " +
                    "`AbstractTestTask` (NOT `Test`: `KotlinNativeHostTest`/`KotlinNativeSimulatorTest` " +
                    "are not `Test` tasks, so a `withType<Test>` rule silently misses every native " +
                    "target). An excluded test is ABSENT from the XML. See " +
                    "`:kuilt-nw` and `:kuilt-mdns` for the pattern.\n" +
                    "    * JVM-only alternative — `Assume.assumeTrue(...)`, which throws and is " +
                    "recorded as `skipped`. Unavailable on Kotlin/Native.\n" +
                    "  If this read is not a gate at all, keep it and say so on this line or the one " +
                    "above:\n" +
                    "      // ALLOW-selfSkipGate: <what this read is for>" +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${sources.files.size} Kotlin test sources scanned, $scannedGates gate read(s) " +
                "found, all routed through an assumption or exempt\n",
        )
    }
}

// The `catch (…: IllegalStateException)` scanner behind `forbidCancellationSwallowingCatch` (#2598).
// Same `object` rationale as the sibling scanners: a script-level object keeps the walk out of the
// task action's closure, and gives the walk somewhere to carry its own fixture.
//
// It answers one question per catch arm — is this arm CLEARED? — and the two clearing spellings are
// found structurally rather than by a token search over the whole file, because both are local
// properties of the arm and its chain:
//
//   * `ensureActive()` ANYWHERE IN THE ARM'S OWN BODY. The body is delimited by a forward brace
//     walk from the arm's `{`, so an `ensureActive()` in a *sibling* arm, or three functions down,
//     does not clear this one.
//   * AN EARLIER `catch (…: CancellationException) { … throw … }` IN THE SAME CHAIN. Found by
//     walking BACKWARDS through the chain — `}` ⇒ its `{` ⇒ the `catch (…)` heading it ⇒ repeat —
//     until the walk reaches the `try` (whose block is not preceded by a parameter list) or
//     something it does not recognise. Only arms of THIS chain are consulted, which is what stops
//     an unrelated cancellation rethrow elsewhere in the file from clearing the site.
//
// The second spelling exists because #2528 fixed `NwSeamConcurrencyTest` that way rather than with
// `ensureActive()`, and a guard keyed on the `ensureActive` token alone would have opened its life
// by falsely accusing an already-correct site — which is how a new guard gets an allowlist entry
// instead of a fix.
object CancellationSwallowingCatchScanner {
    /** One `catch (…: IllegalStateException)` arm. [cleared] names the spelling that excused it. */
    data class Site(val line: Int, val cleared: String?)

    // A chain longer than this is not a shape this walk should keep chasing; bail rather than spin.
    private const val MAX_CHAIN_ARMS = 16

    // Kotlin allows no multi-catch, so one type per arm. The capture takes the whole (possibly
    // qualified) name and the simple name is compared, so `kotlin.IllegalStateException` counts.
    private val CATCH_ARM =
        Regex("""(?<![A-Za-z0-9_])catch\s*\(\s*(?:[A-Za-z_][A-Za-z0-9_]*|_)\s*:\s*([A-Za-z0-9_.]+)\s*\)\s*\{""")

    // No `.` in the lookbehind: the canonical call is `currentCoroutineContext().ensureActive()`,
    // so the character before the name is a dot in every real occurrence.
    // The caught type inside a catch arm's parameter list, for the chain walk below. Same shape as
    // CATCH_ARM's capture, applied to a `(name: Type)` fragment rather than to whole code.
    private val ARM_TYPE = Regex("""\(\s*(?:[A-Za-z_][A-Za-z0-9_]*|_)\s*:\s*([A-Za-z0-9_.]+)\s*\)""")

    private val ENSURE_ACTIVE = Regex("""(?<![A-Za-z0-9_])ensureActive\s*\(""")
    private val THROW_KEYWORD = Regex("""(?<![A-Za-z0-9_])throw(?![A-Za-z0-9_])""")

    /** Every `catch (…: IllegalStateException)` in already-stripped Kotlin code, with its verdict. */
    fun sites(code: String): List<Site> = CATCH_ARM.findAll(code).mapNotNull { arm ->
        if (arm.groupValues[1].substringAfterLast('.') != "IllegalStateException") return@mapNotNull null
        val line = code.take(arm.range.first).count { it == '\n' } + 1
        val braceAt = arm.range.last
        val body = closingBrace(code, braceAt)?.let { code.substring(braceAt, it + 1) } ?: ""
        val cleared = when {
            ENSURE_ACTIVE.containsMatchIn(body) -> "ensureActive()"
            rethrowsCancellationEarlier(code, arm.range.first) ->
                "an earlier `catch (…: CancellationException) { throw … }` arm"
            else -> null
        }
        Site(line, cleared)
    }.toList()

    private fun rethrowsCancellationEarlier(code: String, catchAt: Int): Boolean {
        var cursor = catchAt
        repeat(MAX_CHAIN_ARMS) {
            var i = cursor - 1
            while (i >= 0 && code[i].isWhitespace()) i--
            // Anything but a `}` here means this is not a chained arm at all.
            if (i < 0 || code[i] != '}') return false
            val blockOpen = matchingOpen(code, i, '{', '}') ?: return false
            var j = blockOpen - 1
            while (j >= 0 && code[j].isWhitespace()) j--
            // A block NOT preceded by `)` is the `try` block — the head of the chain, so there is
            // no earlier arm and the walk is done.
            if (j < 0 || code[j] != ')') return false
            val paramOpen = matchingOpen(code, j, '(', ')') ?: return false
            var k = paramOpen - 1
            while (k >= 0 && code[k].isWhitespace()) k--
            var wordStart = k + 1
            while (wordStart > 0 && (code[wordStart - 1].isLetterOrDigit() || code[wordStart - 1] == '_')) wordStart--
            if (code.substring(wordStart, k + 1) != "catch") return false
            val param = code.substring(paramOpen, j + 1)
            val body = code.substring(blockOpen, i + 1)
            // EXACT simple name, not a substring. `"CancellationException" in param` also matches
            // `catch (e: TimeoutCancellationException)`, and rethrowing a TIMEOUT cancellation does
            // not stop an ordinary one: a plain `JobCancellationException` sails past that arm into
            // the `IllegalStateException` arm below, is swallowed exactly as before, and this guard
            // then reports the site as "cleared by an earlier rethrow" — a false clearance, which
            // is worse than no guard because it is asserted. The header already says a
            // `TimeoutCancellationException` arm is not itself an offence; it never said it clears
            // a SIBLING arm, so the substring test contradicted this scanner's own documentation.
            val caught = ARM_TYPE.find(param)?.groupValues?.get(1)?.substringAfterLast('.')
            if (caught == "CancellationException" && THROW_KEYWORD.containsMatchIn(body)) return true
            cursor = wordStart
        }
        return false
    }

    private fun closingBrace(code: String, openAt: Int): Int? {
        var depth = 0
        var i = openAt
        while (i < code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return i
            }
            i++
        }
        return null
    }

    private fun matchingOpen(code: String, closeAt: Int, open: Char, close: Char): Int? {
        var depth = 0
        var i = closeAt
        while (i >= 0) {
            when (code[i]) {
                close -> depth++
                open -> if (--depth == 0) return i
            }
            i--
        }
        return null
    }

    // name → (source, expected sites as line-to-clearing-spelling). Written with escapes rather
    // than raw strings, matching `NotNullAssertionScanner`'s fixture.
    private val cases: List<Triple<String, String, List<Pair<Int, String?>>>> = listOf(
        Triple(
            "a bare arm",
            "try { f() } catch (e: IllegalStateException) { }\n",
            listOf(1 to null),
        ),
        Triple(
            "an underscore parameter",
            "try { f() } catch (_: IllegalStateException) { }\n",
            listOf(1 to null),
        ),
        Triple(
            "a fully-qualified type",
            "try { f() } catch (e: kotlin.IllegalStateException) { }\n",
            listOf(1 to null),
        ),
        Triple(
            "an arm carrying ensureActive()",
            "try { f() } catch (e: IllegalStateException) { currentCoroutineContext().ensureActive() }\n",
            listOf(1 to "ensureActive()"),
        ),
        Triple(
            "an earlier CancellationException rethrow",
            "try { f() } catch (e: CancellationException) { throw e } " +
                "catch (e: IllegalStateException) { }\n",
            listOf(1 to "an earlier `catch (…: CancellationException) { throw … }` arm"),
        ),
        // The shape #2528 left in `NwSeamConcurrencyTest`: the rethrow is not adjacent.
        Triple(
            "a non-adjacent earlier rethrow",
            "try { f() } catch (e: CancellationException) { throw e } " +
                "catch (e: ConcurrentModificationException) { throw AssertionError(\"x\", e) } " +
                "catch (e: IllegalStateException) { }\n",
            listOf(1 to "an earlier `catch (…: CancellationException) { throw … }` arm"),
        ),
        // A TIMEOUT cancellation rethrow clears NOTHING: an ordinary `JobCancellationException`
        // is not a `TimeoutCancellationException`, so it sails past that arm into the
        // `IllegalStateException` arm and is swallowed just the same. A substring test on the
        // parameter passed this and reported a false clearance; this case is what pins it.
        Triple(
            "an earlier TimeoutCancellationException rethrow",
            "try { f() } catch (e: TimeoutCancellationException) { throw e } " +
                "catch (e: IllegalStateException) { }\n",
            listOf(1 to null),
        ),
        // The qualified spelling of the real thing still clears, so the fix is an EXACT SIMPLE-NAME
        // test rather than an exact-string one.
        Triple(
            "a fully-qualified CancellationException rethrow",
            "try { f() } catch (e: kotlinx.coroutines.CancellationException) { throw e } " +
                "catch (e: IllegalStateException) { }\n",
            listOf(1 to "an earlier `catch (…: CancellationException) { throw … }` arm"),
        ),
        // A Cancellation arm that SWALLOWS clears nothing — it is the same bug one arm over.
        Triple(
            "an earlier CancellationException that does not rethrow",
            "try { f() } catch (e: CancellationException) { ignore() } " +
                "catch (e: IllegalStateException) { }\n",
            listOf(1 to null),
        ),
        // A rethrow in a DIFFERENT chain must not reach across.
        Triple(
            "a rethrow in an unrelated earlier try",
            "try { a() } catch (e: CancellationException) { throw e }\n" +
                "try { b() } catch (e: IllegalStateException) { }\n",
            listOf(2 to null),
        ),
        // Sibling arms do not lend each other an ensureActive().
        Triple(
            "ensureActive in a sibling arm only",
            "try { f() } catch (e: IllegalArgumentException) { currentCoroutineContext().ensureActive() } " +
                "catch (e: IllegalStateException) { }\n",
            listOf(1 to null),
        ),
        Triple(
            "an unrelated exception type",
            "try { f() } catch (e: IllegalArgumentException) { }\n",
            emptyList(),
        ),
        // The prose case the issue predicted: an early count of 13 included a KDoc line that merely
        // NAMES the construct. Stripping is what keeps it out.
        Triple(
            "KDoc naming the construct",
            "/** The `catch (e: IllegalStateException)` below is the shape #2535 is about. */\nval n = 1\n",
            emptyList(),
        ),
        Triple(
            "a string literal naming the construct",
            "val s = \"catch (e: IllegalStateException) {\"\n",
            emptyList(),
        ),
        Triple(
            "line numbers survive stripping",
            "// catch (e: IllegalStateException) { }\n\n/* filler\n more */\n" +
                "try { f() } catch (e: IllegalStateException) { }\n",
            listOf(5 to null),
        ),
    )

    fun selfTestFailures(): List<String> = cases.mapNotNull { (name, source, expected) ->
        val actual = sites(KotlinCodeScanner.stripNonCode(source)).map { it.line to it.cleared }
        if (actual == expected) null else "$name — expected $expected, got $actual"
    }
}

// Guard: forbid an unguarded `catch (…: IllegalStateException)` in TEST sources (#2598; the bug
// class is #2535).
//
// THE FACT THIS EXISTS FOR, and it is a fact rather than a judgement:
//
//     IllegalStateException.class.isAssignableFrom(java.util.concurrent.CancellationException.class) == true
//
// `kotlinx.coroutines.CancellationException` IS an `IllegalStateException` on the JVM, so a narrow,
// specific, apparently-safe `catch (e: IllegalStateException)` swallows a structured-concurrency
// cancel exactly as a bare `runCatching` does. The catch looks nothing like the shapes
// `.claude/rules/conventions/kotlin.md` warns about, which is why eight of these passed review
// repeatedly.
//
// THE MEASURED CONSEQUENCE, from #2535: an arm with an assertion in it throws an `AssertionError`
// INSTEAD OF the `TimeoutCancellationException` the wedge harness watches for — so the whole hang
// report is destroyed, and a wedged test reports a plain assertion failure in the arm rather than
// the dump that would name the wedge. The guard therefore protects DIAGNOSIS, which is the thing
// nobody notices is missing.
//
// SCOPED TO `*Test`, DELIBERATELY, and not by widening a sibling. Both existing cancellation guards
// scan `"*Main/**/*.kt"` — production only — so neither could have fired on any #2535 site
// whatever its shape, and neither pattern matches this one either:
// `forbidRunCatchingCancellableUnderNonCancellable` looks for the `runCatchingCancellable` token
// inside a `withContext(NonCancellable)` shield, and `forbidCancellationRethrowAroundBound` looks
// for a cancellation rethrow wrapping a `withTimeout`. An `IllegalStateException` arm has neither.
// SCOPE IS THE WHOLE TREE, production and test. The first cut of this guard was test-only, on the
// argument that "in production the arm is usually a real precondition catch". That claim had a
// sample size of ONE — `WarpNode.registerOrResolve`, the only production arm in the tree — which is
// not a basis for a permanent scope decision, and the reasoning ran the wrong way besides: in a
// TEST a swallowed cancellation costs the DIAGNOSIS (the hang report is destroyed), while in
// PRODUCTION it costs BEHAVIOUR (the cancel is never observed and the coroutine carries on). The
// stronger case is the one the narrower scope excluded. Production is also where the population is
// smallest and the marker cheapest, so there was nothing to buy by leaving it out.
//
// `catch (…: TimeoutCancellationException)` is deliberately NOT covered. Catching the bound's own
// expiry BY TYPE is handling it, not swallowing it — it is the spelling
// `forbidCancellationRethrowAroundBound` already treats as clearing a site, and folding it in here
// would contradict a sibling guard rather than extend one.
//
// THE ESCAPE HATCH is a line-tight marker with a MANDATORY reason, matching
// `forbidProductionDispatcherInTests`' `// ALLOW-realDispatcher:` and #1329's `// ALLOW-runCatching:`:
//
//     } catch (_: IllegalStateException) { // ALLOW-ise: nothing in the try can suspend — accept() is not `suspend`
//
// Trailing on the `catch` line or on the line immediately above. Every legitimate site in the tree
// has the same reason — the guarded body cannot suspend, so no cancellation can be delivered inside
// the `try` — and writing it down is the point: it is a claim that stops being true the moment
// somebody makes that body `suspend`, and a marker is where a reader will look for it. An EMPTY
// reason is itself a violation.
//
// KNOWN COVERAGE EDGES, the same set the sibling guards carry: `src/commonSamples/` matches none of
// the four patterns and is unscanned, `:spike` is absent unless `-PincludeSpike`, `build-logic/` is
// a separate included build, and `*.kts` is unscanned. Two limits specific to this walk, stated rather than found later: an
// `ensureActive()` reached through a HELPER called from the arm reads as absent (ask for a marker,
// or inline the call), and an `ensureActive()` inside a nested `try` within the arm reads as
// present. Both are the "cannot see through a helper" limit `forbidNotNullAssertionInUnresolvedSource`
// records; the fixture pins the cases that matter.
val forbidCancellationSwallowingCatch by tasks.registering {
    group = "verification"
    description = "Fails if any source catches IllegalStateException without an ensureActive(), a cancellation rethrow, or an ALLOW-ise marker — CancellationException IS one (#2598)."
    // Production AND test, in both layouts: KMP `src/<target>Main/` + `src/<target>Test/`, and the
    // plain-JVM `src/main/` + `src/test/`. See the header for why the scope is not test-only.
    val sources = kotlinSourcesIn(
        subprojects.map { it.projectDir.resolve("src") },
        listOf("*Main/**/*.kt", "main/**/*.kt", "*Test/**/*.kt", "test/**/*.kt"),
    )
    inputs.files(sources).withPropertyName("kotlinTestSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a pure function of file contents — there is no allowlist, the markers live in the sources
    // themselves — so a RELATIVE fingerprint hit genuinely means "this exact source was verified".
    val stamp = layout.buildDirectory.file("verification/forbid-cancellation-swallowing-catch.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val selfTest = CancellationSwallowingCatchScanner.selfTestFailures()
        if (selfTest.isNotEmpty()) {
            error(
                "The cancellation-swallow scanner does not agree with its own fixture, so this " +
                    "guard's verdict — in EITHER direction — means nothing:\n  " +
                    selfTest.joinToString("\n  "),
            )
        }
        // Group 1 is everything after the colon; blank ⇒ a reasonless marker, itself a violation.
        val marker = Regex("""//\s*ALLOW-ise:(.*)""")
        val unmarked = mutableListOf<String>()
        val reasonless = mutableListOf<String>()
        var cleared = 0
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            if ("IllegalStateException" !in raw) return@forEach
            val rawLines = raw.lines()
            CancellationSwallowingCatchScanner.sites(KotlinCodeScanner.stripNonCode(raw)).forEach { site ->
                if (site.cleared != null) {
                    cleared++
                    return@forEach
                }
                // Markers are comments, so they are matched against the RAW text while the offence
                // is found in the STRIPPED text; `stripNonCode` preserves newlines, so the two line
                // spaces coincide. Trailing on the `catch` line or the line immediately above —
                // deliberately NOT a wider lookback window.
                val candidates = listOfNotNull(rawLines.getOrNull(site.line - 1), rawLines.getOrNull(site.line - 2))
                val reasons = candidates.mapNotNull { marker.find(it)?.groupValues?.get(1)?.trim() }
                val where = "${file.relativeTo(rootPath)}:${site.line}  " +
                    rawLines.getOrElse(site.line - 1) { "" }.trim()
                when {
                    reasons.any { it.isNotEmpty() } -> cleared++
                    reasons.isNotEmpty() -> reasonless += where
                    else -> unmarked += where
                }
            }
        }
        if (unmarked.isNotEmpty() || reasonless.isNotEmpty()) {
            val detail = buildString {
                if (unmarked.isNotEmpty()) {
                    append("\n  ").append(unmarked.joinToString("\n  "))
                }
                if (reasonless.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-ise:` marker with an EMPTY reason is itself a ")
                    append("violation. The reason is a claim that stops being true the moment the ")
                    append("guarded body gains a suspension point, and the marker is where the next ")
                    append("reader will look for it:\n  ")
                    append(reasonless.joinToString("\n  "))
                }
            }
            error(
                "A source catches `IllegalStateException` without guarding against " +
                    "cancellation (#2598). `CancellationException` IS an `IllegalStateException` " +
                    "(`IllegalStateException.class.isAssignableFrom(java.util.concurrent." +
                    "CancellationException.class)` is `true`), so a narrow, specific, " +
                    "apparently-safe arm swallows a structured-concurrency cancel exactly as a bare " +
                    "`runCatching` does — and an arm containing an assertion then throws an " +
                    "`AssertionError` INSTEAD OF the `TimeoutCancellationException` the wedge " +
                    "harness watches for, destroying the whole hang report.\n" +
                    "  THE FIX is one line at the top of the arm:\n" +
                    "      currentCoroutineContext().ensureActive()\n" +
                    "  It rethrows only a cancellation of THIS job and falls through on a " +
                    "callee-minted one. An earlier `catch (…: CancellationException) { throw e }` " +
                    "arm on the same `try` clears the site too. If nothing inside the `try` can " +
                    "suspend — every call in it is non-`suspend`, so no cancellation can be " +
                    "delivered there — keep the arm and say so on this line or the line above:\n" +
                    "      // ALLOW-ise: <why no cancellation can reach this arm>" +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${sources.files.size} Kotlin sources scanned (production and test), " +
                "$cleared guarded IllegalStateException arm(s) confirmed\n",
        )
    }
}

// Guard: forbid a bare duration literal as a `runTest(…)` timeout — at a CALL SITE (pass 1, a
// per-file count ratchet) or in a WRAPPER's parameter default (pass 2, zero tolerance). #1739.
//
// WHAT IS BANNED. `runTest(StandardTestDispatcher(), timeout = 5.seconds)`. Under a test dispatcher
// with seeded RNG and in-memory transports a test has no real-clock input anywhere on its execution
// path, so its virtual trajectory — and therefore the total quantity of real work it performs — is
// identical on every run. A wall-clock cap over a fixed quantity of work asserts nothing about the
// code; it asserts "this host can retire N units of work in T seconds", which is false exactly when
// the box is busy. Measured on the worst site: 2.65× contention degradation against 1.8× headroom,
// i.e. a DETERMINISTIC red on a busy runner, not a flake (#1891, mutation-verified 5 s → 4/4 FAIL,
// 30 s → 4/4 PASS). It also produces the worst diagnostic in the tree — a bare
// `UncompletedCoroutinesError` — by pre-empting the bounded `await*`/`settle()` assertions inside
// the test, which are the fast, load-INDEPENDENT detector and dump state when they fire.
//
// THE FIX IS A NAMED CONSTANT, NOT A DIFFERENT NUMBER: `TEST_WEDGE_BACKSTOP` (`:kuilt-test`), or a
// harness's own (`RAFT_SIM_WEDGE_BACKSTOP`, `WARP_SIM_WEDGE_BACKSTOP`). A `runTest(…)` with NO
// `timeout` argument is also fine — the 60 s library default is a perfectly good backstop.
//
// WHY THE RULE IS "ANY LITERAL" AND NOT "5.seconds". #1918 corrected the prose (the root
// `CLAUDE.md` used to instruct "a tight timeout, never the 60 s default"; the rule now lives in
// `.claude/rules/consensus.md`); a new 5 s ceiling was written HOURS later, in a module that
// correction had just red-lit, by a worker branching off a commit that contained it. Local
// convention beat the document. A rule keyed to the number 5 is satisfied by 4; a rule requiring a
// NAME is not, and a name is also the correct thing for the next contributor to copy.
//
// WHY A PER-FILE COUNT RATCHET AND NOT A FILE ALLOWLIST. This is the load-bearing design decision.
// The instance that escalated #1739 was an 11th ceiling written into `HeddleFenceTest.kt`, which
// already had ten — the ten are WHY the eleventh was written. Under the `forbidPortProbeRebind`-shape
// file allowlist that file is exempt, so the new violation lands green and the guard is decorative
// against the exact event it exists to stop (the #1086/#1133 failure). So the baseline records a
// COUNT per file and the guard fails when a count INCREASES. Sweeping a file drives it to zero and
// deletes its entry; the baseline only moves down.
//
// THE WRAPPER SHAPE, AND WHY IT NEEDS ITS OWN PASS. A harness that feeds `runTest`'s timeout from a
// PARAMETER DEFAULT (`fun simTest(timeout: Duration = 5.seconds, …) = runTest(timeout = timeout)`) is
// a DECLARATION, not a call site: the literal never appears in an argument list, so the call-site
// rule above can neither flag it nor vouch for it, while every caller taking the default silently
// inherits the ceiling. That is how `warpSimTest`'s 5 s hid on a published `commonMain` harness. This
// comment used to say the blind spot was open and enumerate the four in-tree wrappers by hand, with
// `voterMeshSimTest` marked LIVE; both the enumeration and the defect are now gone — pass 2
// (`RunTestWrapperTimeoutScanner`) decides it mechanically, with NO baseline, so the correct count is
// zero and a fifth wrapper fails on arrival rather than needing a reviewer to notice.
//
// Its boundary is exact, and stated here rather than implied. It fires on a parameter whose default
// CONTAINS A DIGIT (same test as pass 1 — `4.seconds` must be the same defect as `5.seconds`, and
// every sanctioned constant is digit-free) when the parameter either (a) is named in the enclosing
// declaration's `runTest(… timeout = …)` argument, or (b) is itself called `timeout`. Rule (a) is
// name-agnostic on purpose, so renaming the parameter evades nothing; rule (b) is what catches a
// POSITIONAL forward, where there is no `timeout =` argument to read. The anchor keeping it off the
// many legitimate timeout-taking APIs — `HeartbeatConfig(timeout = …)`, `awaitCommit(within =
// 2.seconds)`, `assertAbortsOnMidHandshakeCollapse(timeout = 5.seconds)`, all VIRTUAL bounds, which
// are the detectors #1739 wants — is that the declaration must itself call `runTest(`. Nothing but a
// `runTest` wrapper does.
//
// That anchor is why pass 2 depends on `KotlinCodeScanner.stripNonCode` for its PRECISION and not
// merely for tidiness, and there is a live receipt in the tree: `:kuilt-test`'s
// `assertAbortsOnMidHandshakeCollapse` takes `timeout: Duration = 5.seconds` — a virtual `withTimeout`
// bound, entirely correct — and its KDoc says "pair with `runTest(timeout = TEST_WEDGE_BACKSTOP)`".
// On raw text that is a `timeout` parameter with a literal default in a declaration containing
// `runTest(`, i.e. a false positive on a published `commonMain` helper. Stripped, the KDoc is gone
// and it does not fire. Anything that weakens the stripper re-arms it.
//
// It reads the SAME whole-tree source set as pass 1 rather than a curated list of test source sets
// plus the test-support modules' `commonMain` (where two of the four wrappers live — `raftSimTest`
// and `warpSimTest` ship in a published `commonMain`, so a `*Test`-only scan would miss exactly the
// two with the widest blast radius). A curated list would itself be the next blind spot, since the
// module that needs adding to it is by definition the one nobody thought of; the `runTest(`-in-
// declaration anchor already does all the filtering, at no cost, on files pass 1 has open anyway.
//
// KNOWN LIMITS, stated rather than papered over:
//   * The ratchet does not auto-tighten. Sweeping a file without deleting its entry leaves the
//     baseline loose for that path until someone notices. Failing on a DECREASE would fix it, and is
//     deliberately not done here: it would red-light every in-flight branch that merely deletes a
//     test, for a diff this PR is explicitly trying not to be a bad neighbour to.
//   * Pass 2 sees the literal, not the value. A wrapper that COMPUTES its default from something
//     digit-free — `timeout: Duration = tightBudget()`, `= SOMETHING / 6` — reads as a named
//     constant and passes, exactly as `timeout = tightBudget()` does at a call site. Both passes buy
//     "the number lives in one reviewable named place", not "the number is generous"; nothing
//     mechanical can assert the latter, which is why `TEST_WEDGE_BACKSTOP`'s KDoc argues it instead.
//   * Pass 2 resolves a parameter one hop. A wrapper wrapping a wrapper (`fun a(t: Duration =
//     5.seconds) = b(timeout = t)`) has no `runTest(` in its own declaration and is invisible; the
//     literal is caught only if it reaches a declaration that calls `runTest` directly. Zero in-tree
//     sites are two hops deep, and the honest reason not to chase it is that call-graph resolution is
//     not something a lexical scanner should be asked to do.
//   * A wrapper that hard-codes the ceiling in its BODY (`= runTest(timeout = 5.seconds)`) is not a
//     pass-2 shape at all — it is an ordinary call site, and pass 1 has it.
//   * Declaration ownership is the nearest preceding `fun` keyword, not a computed extent (all four
//     in-tree wrappers are expression-bodied, for which no brace walk yields one). A `runTest(` that
//     is not inside any function body would therefore borrow the parameters of whatever `fun`
//     precedes it in the file. It would also have to mention one of them by name to fire.
//   * `:spike` (only present under `-PincludeSpike`) and `build-logic/` are not scanned, same as the
//     sibling guards.
val forbidTightRunTestTimeout by tasks.registering {
    group = "verification"
    description = "Fails on a runTest timeout that is a bare duration literal — at a call site beyond its baseline, or in a wrapper's parameter default. Use a named backstop constant (#1739)."
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") })
    inputs.files(sources).withPropertyName("kotlinSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict is
    // a function of file PATHS (the baseline keys) and file CONTENTS, both captured by a RELATIVE
    // fingerprint — so a cache hit genuinely means "this exact source was verified green".
    val stamp = layout.buildDirectory.file("verification/forbid-tight-runtest-timeout.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    // The baseline MUST stay a literal here. Per "Guard plumbing" above it is covered by the cache
    // key only because it is folded into the task-action implementation hash; moving it to
    // `gradle.properties` or a resource would silently drop it out and reintroduce the stale-green
    // class the stamps were made safe against. Regenerate after a sweep with the same scanner rather
    // than by hand. Entries are paths relative to the root, violation counts as of #1739's first PR.
    //
    // THE GRANDFATHERED POPULATION IS GONE. `:kuilt-cluster` was the last module with a sweepable
    // one and its thirteen entries are retired; what remains is not migration debt at all but two
    // deliberate KEEPS, whose ceilings sit ABOVE the named constant. Migrating them would TIGHTEN
    // them, which is the defect this guard exists to stop, so they stay as literals and stay
    // baselined. That makes the ratchet's floor zero-for-everything-else: any bare literal in any
    // other file is now a regression against no baseline, which is what makes a green run of this
    // task a completeness proof rather than a "no worse than before".
    val baseline = mapOf(
        "kuilt-warp-compiler/src/jvmTest/kotlin/us/tractat/kuilt/warp/RealVariantTieringTest.kt" to 1,
        "kuilt-warp-runtime/src/jvmTest/kotlin/us/tractat/kuilt/warp/ChicoryWasmRuntimeTest.kt" to 1,
    )
    doLast {
        val found = sortedMapOf<String, List<Int>>()
        val wrappers = sortedMapOf<String, List<RunTestWrapperTimeoutScanner.Violation>>()
        sources.files.forEach { file ->
            val raw = file.readText()
            if ("runTest" !in raw) return@forEach
            val code = KotlinCodeScanner.stripNonCode(raw)
            val path = file.relativeTo(rootPath).invariantSeparatorsPath
            val hits = RunTestTimeoutScanner.violations(code)
            if (hits.isNotEmpty()) found[path] = hits
            val wrapped = RunTestWrapperTimeoutScanner.violations(code)
            if (wrapped.isNotEmpty()) wrappers[path] = wrapped
        }
        // Pass 2: the wrapper defaults. NO baseline and NO ratchet — unlike the call sites there is
        // no grandfathered population to burn down, so the only correct count is zero. A wrapper is
        // also strictly worse than a call site: it is one edit that retimes every test that takes
        // the default, which is normally all of them.
        if (wrappers.isNotEmpty()) {
            val detail = wrappers.entries.joinToString("\n") { (path, hits) ->
                "  $path\n" + hits.joinToString("\n") { "    :${it.line}  ${it.parameter} = ${it.default}" }
            }
            error(
                "A `runTest(…)` wrapper defaults its timeout to a bare duration literal (#1739).\n" +
                    "The literal is in the PARAMETER DEFAULT, so the call site reads `timeout = timeout` and " +
                    "the call-site rule can neither flag it nor vouch for it — while every caller that takes " +
                    "the default silently inherits the ceiling. That is how a 5 s cap rode a published " +
                    "`commonMain` harness into every test using it.\n" +
                    "  THE FIX IS A NAMED CONSTANT, NOT A DIFFERENT NUMBER — `4.seconds` is the same defect " +
                    "as `5.seconds`:\n" +
                    "      timeout: Duration = TEST_WEDGE_BACKSTOP        // us.tractat.kuilt.test, :kuilt-test\n" +
                    "      timeout: Duration = RAFT_SIM_WEDGE_BACKSTOP    // :kuilt-raft-test\n" +
                    "      timeout: Duration = WARP_SIM_WEDGE_BACKSTOP    // :kuilt-warp-test\n" +
                    "  A harness far enough from those to want its own declares one beside itself, with KDoc " +
                    "saying it is a generous wall-clock WEDGE BACKSTOP and not a performance assertion — fast " +
                    "failure is the job of the bounded virtual-time `await*`/`settle()` calls inside the test, " +
                    "which are immune to host load.\n" +
                    "  If this parameter is a VIRTUAL bound (a `withTimeout` inside the test body) rather than " +
                    "`runTest`'s wall-clock ceiling, the repo's name for it is `within` — see " +
                    "`RaftTestFixtures.awaitCommit`.\n" + detail,
            )
        }
        val regressions = found.filter { (path, hits) -> hits.size > (baseline[path] ?: 0) }
        if (regressions.isNotEmpty()) {
            val detail = regressions.entries.joinToString("\n") { (path, hits) ->
                val was = baseline[path]
                val from = if (was == null) "no baseline (this file is new to the ratchet)" else "baseline $was"
                "  $path — $from, now ${hits.size}\n    line(s): ${hits.joinToString(", ")}"
            }
            error(
                "A `runTest(…)` gained a bare duration-literal timeout (#1739).\n" +
                    "A wall-clock ceiling over a VIRTUAL-time trajectory asserts nothing about the code — it " +
                    "asserts \"this host can retire N units of work in T seconds\", which is false exactly when " +
                    "the box is busy, and it pre-empts the bounded `await*`/`settle()` assertions that are the " +
                    "fast, load-independent detector.\n" +
                    "  THE FIX IS A NAMED CONSTANT, NOT A DIFFERENT NUMBER — `4.seconds` is the same defect as " +
                    "`5.seconds`:\n" +
                    "      timeout = TEST_WEDGE_BACKSTOP        // us.tractat.kuilt.test, :kuilt-test\n" +
                    "      timeout = RAFT_SIM_WEDGE_BACKSTOP    // :kuilt-raft-test\n" +
                    "      timeout = WARP_SIM_WEDGE_BACKSTOP    // :kuilt-warp-test\n" +
                    "  Dropping the `timeout` argument entirely is also fine (the 60 s library default).\n" +
                    "  This is a per-file COUNT ratchet: a file already over baseline is not an excuse to add " +
                    "one more. Do NOT raise the baseline in `build.gradle.kts` — sweep the file (all-or-none, " +
                    "so the next contributor copies the constant rather than a neighbour) and delete its " +
                    "entry.\n" + detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${sources.files.size} Kotlin sources scanned, " +
                "${found.size} file(s) at or below baseline (${found.values.sumOf { it.size }} sites), " +
                "0 wrapper timeout defaults\n",
        )
    }
}

// Locates a `runTest` whose result its function does not return, for `forbidUnreturnedRunTest` below. Same `object`
// rationale as `KotlinCodeScanner`: it is called from inside `doLast`.
//
// It reads declarations and calls out of the stripped text. A call is RETURNED when it is the first thing in an expression
// body (`= runTest(…) { … }`) or stands right after `return`. A function that returns one is a helper, and a call of a
// helper is held to the same rule, however many helpers deep.
object UnreturnedRunTestScanner {
    /** [path] is relative to the root, `<module>/src/<source set>/…`. */
    class Source(val path: String, val raw: String)

    data class Hit(val path: String, val line: Int, val callee: String)

    private class Function(val name: String, val nameAt: Int, val isPrivate: Boolean, val takesNothing: Boolean, val body: IntRange, val isExpression: Boolean)

    private class Call(val name: String, val at: Int, val passesNothing: Boolean)

    private class Parsed(val path: String, val code: String) {
        val module = path.substringBefore("/src/")
        val isMain = path.substringAfter("/src/").substringBefore('/').endsWith("Main")
        val functions = functionsIn(code)
        val calls = callsIn(code, functions.map { it.nameAt }.toSet())

        fun enclosing(call: Call): Function? = functions.filter { call.at in it.body }.maxByOrNull { it.body.first }

        fun isReturned(call: Call): Boolean {
            val function = enclosing(call) ?: return false
            val before = code.substring(function.body.first, call.at)
            return (function.isExpression && before.isBlank()) || returned.containsMatchIn(before)
        }

        fun lineOf(call: Call): Int = code.take(call.at).count { it == '\n' } + 1
    }

    private class Helper(val file: Parsed, val function: Function) {
        fun isVisibleIn(other: Parsed) =
            file === other || (!function.isPrivate && (file.module == other.module || file.isMain))
    }

    private val returned = Regex("""\breturn\s+$""")
    private val declaration = Regex("""\bfun\b""")
    private val word = Regex("""\w+""")
    private val bodyStart = Regex("""\s*(?::[^={\n]+)?(?:\s*\bwhere\s[^={\n]+(?:(?<=,)\n[^={\n]+)*)?\s*([={])""")
    private val callee = Regex("""(?<![\w.])(\w+)(?:[ \t]*(?=[({])|(?=<))""")
    private val delegation = Regex("""\bby\s+$""")
    private val backticked = Regex("""(\bfun\s[^`(\n]*)`[^`\n]+`""")

    /** Every `runTest`, or call of a helper that returns one, that is not returned. */
    fun hits(sources: List<Source>): List<Hit> {
        val files = sources.map { Parsed(it.path, KotlinCodeScanner.stripNonCode(withPlainNames(it.raw))) }
        val helpers = mutableMapOf<String, MutableList<Helper>>()
        fun returnsOne(file: Parsed, call: Call): Boolean {
            if (call.name == "runTest") return true
            val named = helpers[call.name] ?: return false
            // A file's own function of that name is the one it means.
            val own = file.functions.any { it.name == call.name }
            return named.any { (if (own) it.file === file else it.isVisibleIn(file)) && (call.passesNothing || !it.function.takesNothing) }
        }
        val pending = files.flatMap { file -> file.calls.filter(file::isReturned).map { file to it } }.toMutableList()
        do {
            val found = pending.filter { (file, call) -> returnsOne(file, call) }
            found.forEach { (file, call) ->
                val function = file.enclosing(call)!!
                helpers.getOrPut(function.name) { mutableListOf() }.add(Helper(file, function))
            }
            pending.removeAll(found.toSet())
        } while (found.isNotEmpty())
        return files.flatMap { file ->
            file.calls.filter { returnsOne(file, it) && !file.isReturned(it) }.map { Hit(file.path, file.lineOf(it), it.name) }
        }
    }

    /** `stripNonCode` takes the apostrophe in a test's name for a char literal and drops the rest of the line. */
    private fun withPlainNames(raw: String): String {
        var n = 0
        return backticked.replace(raw) { "${it.groupValues[1]}backticked${n++}" }
    }

    private fun functionsIn(code: String): List<Function> = declaration.findAll(code).mapNotNull { match ->
        val name = nameAfter(code, match.range.last + 1) ?: return@mapNotNull null
        val open = code.indexOf('(', name.range.last)
        val close = closing(code, open)
        val start = bodyStart.matchAt(code, close + 1) ?: return@mapNotNull null
        val isExpression = start.groupValues[1] == "="
        val from = start.range.last + 1
        val line = code.substring(code.lastIndexOf('\n', match.range.first) + 1, match.range.first)
        val to = if (isExpression) endOfExpression(code, from, line.length - line.trimStart().length) else closing(code, start.range.last)
        val isPrivate = "private" in word.findAll(line.substring(line.indexOfLast { it in "{};" } + 1)).map { it.value }
        Function(name.value, name.range.first, isPrivate, code.substring(open + 1, close).isBlank(), from until to, isExpression)
    }.toList()

    /** The name in a head that goes on at [from], after the type parameters and the receiver. None if it is not a named function's. */
    private fun nameAfter(code: String, from: Int): MatchResult? {
        var at = afterTypes(code, from)
        while (at < code.length) {
            if (code[at] == '(') {
                // The receiver is a function type.
                at = afterSpace(code, closing(code, at) + 1)
            } else {
                val name = word.matchAt(code, at) ?: return null
                at = afterSpace(code, name.range.last + 1)
                if (code.startsWith("(", at)) return name
                at = afterTypes(code, at)
            }
            if (code.startsWith("?", at)) at++
            if (!code.startsWith(".", at)) return null
            at = afterSpace(code, at + 1)
        }
        return null
    }

    private fun afterSpace(code: String, from: Int): Int = (from until code.length).firstOrNull { !code[it].isWhitespace() } ?: code.length

    /** The next thing after [from] that is no space, and is not in the `<…>` there, if there is one. */
    private fun afterTypes(code: String, from: Int): Int {
        val open = afterSpace(code, from)
        if (!code.startsWith("<", open)) return open
        var depth = 0
        for (k in open until code.length) {
            when (code[k]) {
                '<' -> depth++
                '>' -> if (code[k - 1] != '-' && --depth == 0) return afterSpace(code, k + 1)
                // Not types, but a comparison.
                '{', '}', ';', '=' -> return open
            }
        }
        return open
    }

    /** An expression body ends before the first line that is indented no deeper than its function and closes nothing. */
    private fun endOfExpression(code: String, from: Int, indent: Int): Int {
        var newline = code.indexOf('\n', from)
        while (newline != -1) {
            val next = code.indexOf('\n', newline + 1).let { if (it == -1) code.length else it }
            val line = code.substring(newline + 1, next)
            val text = line.trimStart()
            if (text.isNotEmpty() && line.length - text.length <= indent && text[0] !in ")}]") return newline
            newline = if (next == code.length) -1 else next
        }
        return code.length
    }

    private fun callsIn(code: String, declared: Set<Int>): List<Call> = callee.findAll(code).mapNotNull { match ->
        val at = match.range.first
        if (at in declared || delegation.containsMatchIn(code.substring(maxOf(0, at - 8), at))) return@mapNotNull null
        val open = afterTypes(code, match.range.last + 1)
        if (code.getOrNull(open) != '(' && code.getOrNull(open) != '{') return@mapNotNull null
        val passesNothing = code[open] == '(' && closing(code, open).let { close ->
            code.substring(open + 1, close).isBlank() && code.drop(close + 1, 40).trimStart(' ', '\t').firstOrNull() != '{'
        }
        Call(match.groupValues[1], at, passesNothing)
    }.toList()

    private fun String.drop(from: Int, length: Int) = substring(minOf(from, this.length), minOf(from + length, this.length))

    private fun closing(code: String, open: Int): Int {
        var depth = 0
        for (k in open until code.length) {
            when (code[k]) {
                '(', '[', '{' -> depth++
                ')', ']', '}' -> if (--depth == 0) return k
            }
        }
        return code.length
    }

    private class Arm(val name: String, val expected: List<String>, vararg val sources: Pair<String, String>)

    private const val TEST = "a/src/commonTest/T.kt"

    // Each arm: sources, and the `path:line` of every hit they must yield.
    private val arms: List<Arm> = listOf(
        Arm("a block body", listOf("$TEST:2"), TEST to "@Test\nfun t() { runTest { } }\n"),
        Arm(
            "a block body with something before it",
            listOf("$TEST:3"),
            TEST to "fun t() {\n    val dispatcher = StandardTestDispatcher()\n    runTest(dispatcher, timeout = LONG) {\n    }\n}\n",
        ),
        Arm("a loop", listOf("$TEST:3"), TEST to "fun t() {\n    for (seed in 1..20) {\n        runTest { check(seed) }\n    }\n}\n"),
        Arm("a loop as an expression body", listOf("$TEST:2"), TEST to "fun t() = repeat(200) { order ->\n    runTest { check(order) }\n}\n"),
        Arm("a list of promises", listOf("$TEST:1"), TEST to "fun t() = (0 until 9).filter { runTest { } }\n"),
        Arm("a property", listOf("$TEST:1"), TEST to "val result = runTest { }\n"),
        Arm("a return from a lambda alone", listOf("$TEST:1"), TEST to "fun t() = seeds.map { return@map runTest { } }\n"),
        Arm(
            "a helper that returns one, called twice",
            listOf("$TEST:4", "$TEST:5"),
            TEST to "private fun at(hour: Int) =\n    runTest(DISPATCHER) { }\nfun t() {\n    at(0)\n    at(2)\n}\n",
        ),
        Arm(
            "a helper of a helper",
            listOf("$TEST:3"),
            TEST to "fun one(n: Int): TestResult { return runTest { } }\nfun two() = one(1)\nfun t() { two() }\n",
        ),
        Arm(
            "a helper that loops",
            listOf("$TEST:1"),
            TEST to "private fun both(body: () -> Unit) { for (n in 0..1) runTest { body() } }\nfun t() = both { }\n",
        ),
        Arm(
            "a helper in another file of the module",
            listOf("$TEST:1"),
            TEST to "fun t() { simTest { } }\n",
            "a/src/commonTest/H.kt" to "internal fun simTest(body: () -> Unit) = runTest { body() }\n",
        ),
        Arm(
            "a published helper of another module",
            listOf("$TEST:1"),
            TEST to "fun t() { simTest { } }\n",
            "b/src/commonMain/H.kt" to "public fun simTest(body: () -> Unit): TestResult = runTest { body() }\n",
        ),
        Arm("a name with an apostrophe", listOf("$TEST:1"), TEST to "fun `a peer's board`() { runTest { } }\n"),
        Arm("an expression body", emptyList(), TEST to "@Test\nfun t() = runTest { }\nfun u(): TestResult =\n    runTest(timeout = LONG) {\n    }\n"),
        Arm(
            "a return",
            emptyList(),
            TEST to "fun t(): TestResult {\n    val dispatcher = StandardTestDispatcher()\n    return runTest(dispatcher) { for (n in 0..9) check(n) }\n}\n",
        ),
        Arm("a returned helper", emptyList(), TEST to "private fun test(body: () -> Unit) = runTest { body() }\nfun t() = test { }\n"),
        Arm(
            "a test whose name an overload shares",
            emptyList(),
            TEST to "fun kept(): TestResult = runTest { run(this) }\nsuspend fun run(s: TestScope) { kept(s, 1) }\nsuspend fun kept(s: TestScope, n: Int) { }\n",
        ),
        Arm(
            "a delegation to a value that shares a helper's name",
            emptyList(),
            TEST to "private fun held(body: () -> Unit) = runTest { body() }\nfun t() = runTest { val c = object : Connection by held { } }\n",
        ),
        Arm(
            "a private helper of another file",
            emptyList(),
            TEST to "fun t() { test { } }\n",
            "a/src/commonTest/H.kt" to "private fun test(body: () -> Unit) = runTest { body() }\n",
        ),
        Arm("prose and strings", emptyList(), TEST to "/** `fun t() { runTest { } }` */\nval s = \"runTest { }\" // runTest { }\n"),
        Arm(
            "a call with type arguments",
            listOf("$TEST:2"),
            TEST to "fun <S> h(s: S) = runTest { }\nfun t() { h<Q<Int>>(1) }\nfun u() = h<Q<Int>>(1)\n",
        ),
        Arm("a name in backticks after type parameters", listOf("$TEST:1"), TEST to "fun <S> `a peer's board`() { runTest { } }\n"),
    ) + listOf(
        "nested type parameters" to "private fun <S : Q<S>> h(s: S): TestResult",
        "a function type as a bound" to "fun <S : (Q<S>) -> Unit> h(s: S)",
        "a receiver with nested type arguments" to "fun Foo<Bar<X>, Y>.h(n: Int)",
        "a receiver with a dot in it" to "fun Outer.Inner?.h(n: Int)",
        "a function as the receiver" to "fun (() -> Unit).h(n: Int)",
        "a where clause" to "fun <S> h(s: S): TestResult where S : Q<S>",
        "a where clause over two lines" to "fun <S> h(s: S): TestResult\n    where S : Q<S>,\n          S : Any",
        "a where clause and no return type" to "fun <S> h(s: S) where S : Any",
        "a function type with a default" to "fun h(n: Int, body: (Int) -> Map<Int, Int> = { mapOf(it to (1)) })",
        "an annotation with a call in it" to "@Foo(bar(1), [2]) private fun h(n: Int)",
        "an annotation with a dot and type arguments" to "@a.Foo<Int>(1) fun h(n: Int)",
    ).flatMap { (name, head) ->
        // The `runTest` in a function with this head is returned, and a test that drops a call of it is a hit.
        val line = head.count { it == '\n' } + 2
        listOf(
            Arm("$name, returned", emptyList(), TEST to "$head = runTest { }\nfun t() = h(1)\n"),
            Arm("$name, dropped", listOf("$TEST:$line"), TEST to "$head = runTest { }\nfun t() { h(1) }\n"),
        )
    }

    val armCount: Int get() = arms.size

    fun selfTestFailures(): List<String> = arms.mapNotNull { arm ->
        val actual = hits(arm.sources.map { (path, raw) -> Source(path, raw) }).map { "${it.path}:${it.line}" }.sorted()
        if (actual == arm.expected.sorted()) null else "${arm.name} — expected ${arm.expected}, got $actual"
    }
}

// Guard: every `runTest` is returned by its test, and by every helper on the way (#4868).
//
// WHAT IS BANNED. On wasm `runTest` starts the test and hands back a promise. Only a test that returns the promise is waited
// for. One that calls `runTest` in a `{ }` body or in a loop is green before its body has run, and stays green when the body
// fails. On the JVM and on Kotlin/Native `runTest` blocks, so the same test works there, and nobody sees the difference:
// sixteen tests in two modules had it. The first was noticed because it counted its own rounds.
//
// THE FIX. `fun t() = runTest { … }`, or `fun t(): TestResult { …; return runTest { … } }`. A loop goes inside the `runTest`,
// with a scope for each round that ends with it.
//
// WHY A SCAN. A type would be stronger, and there is none to use: on the JVM and on Native `TestResult` is `Unit`, so the
// compiler accepts a test that drops it, on wasm too. Kotlin's check for unused return values
// (`-Xreturn-value-checker=check`, tried with Kotlin 2.4.21 and coroutines 1.11.0) reports only functions that are marked for
// it, and `runTest` is not. A type-resolving linter could do it, and there is none here (#2540). A helper that takes the loop
// inside does not stop anybody from leaving the helper out. Retire this scan once the compiler reports `runTest`.
//
// SCOPE. Every source set that wasm may compile, so all but those named for the JVM, Android and Apple. `*Main` is in, since
// `:kuilt-raft-test` and its like publish helpers from there. A new source set is scanned until somebody excludes it.
//
// THERE IS NO MARKER to opt out with. In these source sets a dropped `runTest` is always wrong.
//
// THE POSITIVE CONTROL is `UnreturnedRunTestScanner.selfTestFailures()`, run on every execution before the tree is scanned.
//
// WHAT IT DOES NOT SEE:
//   * A `runTest` under an import alias or its full name, or passed on as a reference (`::runTest`).
//   * A helper that is called on a receiver (`rig.test { }`), or by a name in backticks.
//   * A `return runTest { … }` in a function without a name (`fun(n: Int): TestResult { … }`), which counts as its function's.
//   * A helper that returns a `runTest` in another way than the two above. The `runTest` in it is a hit, so it cannot get in.
//     For the same reason `= if (c) runTest { … } else …` is a hit, though it is right. Put the `if` inside.
//   * Another function that returns a promise, such as Ktor's `testApplication`. No source set in scope uses it.
//   * Overloads that both take arguments. If one of them is a helper, a call of the other is a hit too.
//   * `:spike`, `build-logic/` and `*.kts`, as with every sibling guard.
val forbidUnreturnedRunTest by tasks.registering {
    group = "verification"
    description = "Fails if a test or a helper does not return its runTest, so that on wasm nobody waits for it (#4868)."
    val sources = files(subprojects.map { it.projectDir.resolve("src") }).asFileTree.matching {
        include("**/*.kt")
        exclude("jvm*/**", "android*/**", "apple*/**", "ios*/**", "macos*/**", "main/**", "test/**")
    }
    inputs.files(sources).withPropertyName("kotlinSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the verdict is a function of the paths (a helper's module) and the contents.
    val stamp = layout.buildDirectory.file("verification/forbid-unreturned-runtest.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val selfTest = UnreturnedRunTestScanner.selfTestFailures()
        if (selfTest.isNotEmpty()) {
            error(
                "The scanner for a runTest that is not returned does not agree with its own positive control, so its " +
                    "verdict, in EITHER direction, means nothing:\n  " + selfTest.joinToString("\n  "),
            )
        }
        val hits = UnreturnedRunTestScanner.hits(
            sources.files.sortedBy { it.invariantSeparatorsPath }
                .map { UnreturnedRunTestScanner.Source(it.relativeTo(rootPath).invariantSeparatorsPath, it.readText()) },
        )
        if (hits.isNotEmpty()) {
            error(
                "A test or a helper does not return its `runTest` (#4868). On wasm `runTest` only hands back a promise, so " +
                    "nobody waits for this one: the test is green before its body has run, and stays green if it fails.\n" +
                    "  Return it, and put a loop inside it:\n" +
                    "      fun t() = runTest { for (seed in 1..20) { … } }\n" +
                    "      fun t(): TestResult { val rig = …; return runTest { … } }\n" +
                    "  Give each round of a loop a scope of its own, and cancel it at the end of the round.\n  " +
                    hits.joinToString("\n  ") { "${it.path}:${it.line}  ${it.callee}" },
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${sources.files.size} Kotlin sources scanned; positive control agreed on all " +
                "${UnreturnedRunTestScanner.armCount} arms\n",
        )
    }
}

// Locates a coroutine STARTED WHILE THE OBJECT IS STILL BEING CONSTRUCTED — from a class-member
// property initialiser (#2465), or from an `init { }` block that is not last in its class body
// (#2482) — for `forbidCoroutineLaunchDuringConstruction` below. Same `object` rationale as the
// sibling scanners: it is invoked from inside `doLast`, where a script-level function reference would
// capture the unserializable `Build_gradle` instance.
//
// THE DEFECT. Kotlin initialises a class's properties in DECLARATION ORDER, so a `launch {}` written
// as a property initialiser runs its body against a partly-constructed object: every field declared
// BELOW it is still its zero value. #2462 was exactly that — a watchdog launched from a property
// initialiser whose body read a `MutableStateFlow` declared 840 lines further down, so it
// dereferenced a null backing field (an NPE on the JVM, a SIGSEGV on Kotlin/Native) from inside a
// `launch`, where nothing catches it. It shipped: every `runTest` suite stayed green, because a
// `StandardTestDispatcher` defers the body past the constructor and the null is gone by the time the
// body runs. Only an EAGER dispatcher — or a real device — reaches it.
//
// WHY THE RULE IS BLUNT AND NOT PRECISE. The precise question — does the launched body TRANSITIVELY
// read a property declared after the launch? — needs a call graph. The tool that could have computed
// one was detekt with type resolution, and in this build it reached neither `appleMain` nor
// `commonTest` (detekt was dropped entirely in #2540; while it was here, its type-resolved tasks
// covered `commonMain`+`jvmMain`+`androidMain` and the jvm/android test source sets, and nothing
// else), which is most of the surface that matters: #2462 lived in `commonMain` but only
// ever ran on Apple targets. A plain file scan reaches every source set on every platform at no build
// cost. So this over-approximates deliberately, and flags a launch that happens to be the LAST
// property in its class — which is safe today. That is the point rather than a shortcoming: that
// safety is POSITIONAL and silently revocable by an unrelated edit adding one property below it,
// which is precisely how #2462 arrived (the launch was correct when written; a field moved in
// underneath it later). A rule that exempted "last property" would have gone green on the defect.
//
// THE SECOND SHAPE, and why the first rule alone was positional (#2482). An `init { }` block runs in
// the SAME declaration-order pass as the property initialisers around it, so a launch inside one may
// only touch state declared ABOVE the block. #2464's fix — "move it to an `init { }` placed LAST" —
// is therefore two claims, and the rule above only enforced the first: a launch that has been moved
// into an `init { }` sitting mid-class is back to being safe by POSITION, revocable by the next edit
// that adds a property below it. That is the exact objection #2464's own KDoc raises against hoisting
// a field ("leaves a pairwise constraint standing … re-checked on every future edit, with nothing to
// catch a violation"), and it applied to the fix as much as to the defect. So an `init { }` that
// starts a coroutine is flagged when a CONSTRUCTION-INITIALISED property is declared below it —
// `val x = e` or `val x by lazy { … }`, the two spellings whose backing field the constructor fills
// in declaration order. Not `val x get() = e`: an accessor has no field, runs on read, and cannot be
// observed uninitialised, so flagging it would be noise with no failure behind it. Not `lateinit`
// either — it is null until some later call assigns it, which is true whether it sits above the block
// or below, so its hazard is not the POSITIONAL one this rule decides.
//
// WHAT IT DOES DISTINGUISH, mechanically and exactly:
//   * a launch in an `init { }` block placed LAST — NOT flagged. That is the prescribed fix, and
//     where all of `NwSeam`'s launches now live.
//   * a launch in a function body, including a LOCAL `val job = scope.launch { … }` — NOT flagged.
//     Pre-fix `NwSeam` had one of those too, and it was never the defect.
//   * a launch in a `get()`/`set()` accessor or behind `by` — NOT flagged; neither runs at
//     construction. The property's unit is cut at those keywords.
//   * an assignment to an already-declared field or a map entry (`r.job = scope.launch { … }`,
//     `deferrals[name] = scope.launch { … }`, both in `NwLoom`) — NOT flagged. It is not a
//     declaration, so no `val`/`var` opens a unit there.
//
// WHAT IT CANNOT DISTINGUISH, stated rather than papered over:
//   * a launch textually inside a property initialiser but not actually invoked during construction —
//     `val x = register { scope.launch { … } }`, where the lambda is stored rather than called.
//     Deciding that needs to know what `register` does with its lambda, i.e. the call graph this rule
//     exists to avoid needing. It is flagged, and the fix (hoist into `init { }`) is harmless when the
//     site was already safe.
//   * a property in a PRIMARY CONSTRUCTOR (`class Foo(val job: Job = scope.launch { … })`). The scan
//     begins at the class body's `{`, so the header is out of scope. That default is evaluated by the
//     CALLER, before the constructor runs, so the shape genuinely differs; zero in-tree sites have it.
//   * a TOP-LEVEL property. Declaration order applies to a file's top-level properties too, but the
//     class-member case is the one with a shipped defect and the one #2465 scopes.
//   * a cold builder written INSIDE an `init { }` — `init { _incoming = channelFlow { launch { … } } }`.
//     The property rule declines to over-approximate there, because the brace tells it the launch is
//     not on the constructor's execution path; the init rule cannot borrow that test, because a
//     brace-depth requirement would equally drop `init { if (enabled) { scope.launch { … } } }`, which
//     is a genuine construction-time start. So the init rule takes ANY launch textually in the block
//     and accepts the cold-builder false positive. Zero in-tree sites have it, and its cost is one
//     mechanical hoist.
//
// Ownership of a class body is resolved by scanning forward from a `class`/`interface`/`object`
// keyword for the first `{` at paren-depth 0, stepping over any brace nested in the header (a lambda
// in a default argument, a superclass constructor call) and abandoning at the next declaration
// keyword. That last clause is what stops a BODILESS class — `private class Batch(val logs: List<L>,
// val code: C)`, as `KuiltLogRecordExporter` once had immediately above two launching properties — from
// claiming the next unrelated `{` as its body and mis-scoping everything after it.
object ConstructionLaunchScanner {
    /** Which construct starts the coroutine. The two have different fixes, so they baseline separately. */
    enum class Site { PROPERTY_INITIALISER, INIT_BLOCK }

    /**
     * One offending site: where the coroutine is started, and the property that makes it one.
     *
     * For [Site.PROPERTY_INITIALISER] [property] is the property whose initialiser starts it. For
     * [Site.INIT_BLOCK] it is the first construction-initialised property declared BELOW the block —
     * the thing that makes the block's position load-bearing, and the one to name when explaining why
     * the block has to move.
     */
    data class Violation(val site: Site, val line: Int, val property: String, val starter: String)

    // `:` and `.` in every keyword lookbehind here are load-bearing, and both were found by a red
    // rather than reasoned in. `::class` is a CLASS LITERAL, not a declaration, and this repo writes
    // `@OptIn(ExperimentalForeignApi::class)` above ~every Apple bridge function — reading one as a
    // declaration sends the body scan off from inside the annotation's parens, where the paren counter
    // is already negative, and it then claims a top-level FUNCTION body as a class body and reports
    // every local `val` in it (measured: 4 false positives across `BridgeBrowser`/`BridgeClient`).
    // `.` is the same story for `map.get(…)` truncating a unit at a non-accessor `get`.
    private val classKeyword = Regex("""(?<![A-Za-z0-9_.:])(?:class|interface|object)(?![A-Za-z0-9_])""")
    // A keyword that can only begin the NEXT declaration, so the class being read has no body. Note
    // what is NOT here: `constructor`. An explicit PRIMARY constructor (`class RoutedRaftTransport
    // internal constructor(…)`) writes it inside the header at paren depth 0, so bailing on it
    // declares the class bodiless and skips its entire body — which is how the two `:kuilt-cluster`
    // sites in #2465's own list went unreported on the first run. A SECONDARY constructor can only
    // appear inside a body, where `unitEnd` still ends a property unit on it.
    private val headerBail =
        Regex("""(?<![A-Za-z0-9_.:])(?:fun|val|var|class|interface|object|typealias|init)(?![A-Za-z0-9_])""")
    private val property = Regex("""(?<![A-Za-z0-9_.:])(?:val|var)(?![A-Za-z0-9_])""")
    private val initKeyword = Regex("""(?<![A-Za-z0-9_.:])init(?![A-Za-z0-9_])""")
    // What ends a property's INITIALISER: the next member, or an accessor/delegate, none of which runs
    // at construction.
    private val unitEnd =
        Regex(
            """(?<![A-Za-z0-9_.:])(?:val|var|fun|init|constructor|class|interface|object|companion|get|set|by)""" +
                """(?![A-Za-z0-9_])""",
        )
    private val starter = Regex("""(?<![A-Za-z0-9_])(launch|async)\s*[({]""")
    // An assignment, not a comparison or a compound operator. `start = CoroutineStart.UNDISPATCHED`
    // inside `launch(…)` sits at paren depth 1 and is never read as the property's own.
    private val assign = Regex("""(?<![=!<>+\-*/%])=(?!=)""")
    private val identifier = Regex("""^\s*(`[^`]+`|[A-Za-z_][A-Za-z0-9_]*)""")

    /** In source order, over already-stripped [code]. */
    fun violations(code: String): List<Violation> {
        val bails = headerBail.findAll(code).map { it.range.first }.toSet()
        val properties = property.findAll(code).map { it.range.first }.toSet()
        val stops = unitEnd.findAll(code).map { it.range.first }.toSet()
        val inits = initKeyword.findAll(code).map { it.range.first }.toSet()
        val out = mutableListOf<Violation>()
        for (open in classBodyOpeners(code, bails)) {
            val bodyEnd = (matchingBrace(code, open) ?: continue) - 1 // index OF the closing `}`
            var i = open + 1
            var depth = 0
            var paren = 0
            // `init { }` blocks of THIS class body that start a coroutine and have not yet met a
            // construction-initialised property below them. Every one still pending when the body ends
            // is an init block with nothing underneath that could be read too early — the safe shape.
            // Each entry is one block's starters, as (absolute offset, `launch`/`async`).
            val pending = mutableListOf<List<Pair<Int, String>>>()
            while (i < bodyEnd) {
                val c = code[i]
                when {
                    c == '{' -> { depth++; i++ }
                    c == '}' -> { depth--; i++ }
                    c == '(' || c == '[' -> { paren++; i++ }
                    c == ')' || c == ']' -> { paren--; i++ }
                    // Directly in the class body — not in a function, an `init`, or a lambda.
                    depth == 0 && paren == 0 && i in properties -> {
                        val stop = unitStop(code, i + 3, bodyEnd, stops)
                        out += initialiserViolations(code, i, stop)
                        if (pending.isNotEmpty() && constructionInitialised(code, i, stop)) {
                            val name = propertyName(code, i, stop)
                            // One violation per starter, matching the property rule's granularity; the
                            // whole block is cleared, because ONE property below is what makes its
                            // position load-bearing and further ones add no information.
                            pending.flatten().forEach { (at, token) ->
                                out += Violation(
                                    site = Site.INIT_BLOCK,
                                    line = code.take(at).count { it == '\n' } + 1,
                                    property = name,
                                    starter = token,
                                )
                            }
                            pending.clear()
                        }
                        i += 3 // `val` and `var` are both three characters
                    }
                    depth == 0 && paren == 0 && i in inits -> {
                        val brace = code.indexOf('{', i).takeIf { it >= 0 && code.subSequence(i + 4, it).isBlank() }
                        val end = brace?.let { matchingBrace(code, it) }
                        if (brace == null || end == null) {
                            i += 4 // `init` is four characters; not a block, so nothing to record
                        } else {
                            // Absolute offsets, so a reported line is the file's own.
                            val starters = starter.findAll(code.substring(brace, end))
                                .map { (brace + it.range.first) to it.groupValues[1] }
                                .toList()
                            if (starters.isNotEmpty()) pending += starters
                            i = end // past the block's `}`: nothing inside it is a class-body member
                        }
                    }
                    else -> i++
                }
            }
        }
        return out.sortedBy { it.line }
    }

    /**
     * Does the property declared at [start] and ending at [stop] get its backing field filled DURING
     * CONSTRUCTION — the only kind an `init { }` block above it can observe half-built?
     *
     * `val x = e` does (a top-level `=`). `val x by lazy { … }` does too: the delegate is itself a
     * field written in declaration order, and [unitStop] cuts the unit AT the `by`, so it has no `=`
     * to find — hence the second arm rather than one test. `val x get() = e` does not (no field), and
     * neither does a `lateinit var`, whose null is not positional.
     */
    private fun constructionInitialised(code: String, start: Int, stop: Int): Boolean =
        topLevelAssign(code.substring(start, stop)) != null || code.startsWith("by", stop)

    /** The declared name of the property at [start], or `<unnamed>` if the declaration is unreadable. */
    private fun propertyName(code: String, start: Int, stop: Int): String =
        identifier.find(code.substring(start, stop).substring(3))?.groupValues?.get(1)?.trim('`') ?: "<unnamed>"

    /** Coroutines started in the initialiser of the property declared at [start] and ending at [stop]. */
    private fun initialiserViolations(code: String, start: Int, stop: Int): List<Violation> {
        val unit = code.substring(start, stop)
        val eq = topLevelAssign(unit) ?: return emptyList() // accessor-only or delegated: no initialiser
        val name = propertyName(code, start, stop)
        val braceDepth = braceDepths(unit)
        return starter.findAll(unit)
            // The launch call itself must be at BRACE DEPTH 0 of the initialiser — i.e. the initialiser
            // starts the coroutine, rather than merely containing one inside a lambda it hands to
            // something else. `scope.launch(start = X) { … }` qualifies (the token precedes every
            // brace); `channelFlow { val frames = launch { … } }` does not, and is why
            // a cold `incoming` is not on the baseline — a `channelFlow` body runs on
            // COLLECTION, not at construction, so there is no partly-constructed object to read.
            // This is the one place the rule declines to over-approximate, because the brace tells it
            // something real: the launch is not on the constructor's own execution path.
            .filter { it.range.first > eq && braceDepth[it.range.first] == 0 }
            .map { hit ->
                Violation(
                    site = Site.PROPERTY_INITIALISER,
                    line = code.take(start + hit.range.first).count { it == '\n' } + 1,
                    property = name,
                    starter = hit.groupValues[1],
                )
            }
            .toList()
    }

    /** Index of the `{` opening each class/interface/object BODY, in source order. */
    private fun classBodyOpeners(code: String, bails: Set<Int>): List<Int> {
        val out = mutableListOf<Int>()
        for (m in classKeyword.findAll(code)) {
            var i = m.range.last + 1
            var paren = 0
            while (i < code.length) {
                val c = code[i]
                when {
                    c == '(' || c == '[' -> { paren++; i++ }
                    c == ')' || c == ']' -> { paren--; i++ }
                    // A brace nested in the header is a lambda (a default argument, a superclass
                    // constructor call), never the body — step over it whole.
                    c == '{' && paren > 0 -> i = matchingBrace(code, i) ?: code.length
                    c == '{' -> { out += i; break }
                    c == '}' -> break // left the enclosing body without meeting one: bodiless
                    // Underflow means the walk began inside a construct it never saw opened, so the
                    // paren counter is lying and every verdict past here would be too. Bail loudly-by-
                    // silence rather than claim a body. (What made this reachable was `::class`; the
                    // lookbehind now prevents it, and this stays as the structural backstop.)
                    paren < 0 -> break
                    paren == 0 && i in bails -> break // the next declaration began: bodiless
                    else -> i++
                }
            }
        }
        return out
    }

    /** Where the property declared just before [from] stops owning text, bounded by [bodyEnd]. */
    private fun unitStop(code: String, from: Int, bodyEnd: Int, stops: Set<Int>): Int {
        var i = from
        var depth = 0
        var paren = 0
        while (i < bodyEnd) {
            val c = code[i]
            when {
                c == '{' -> { depth++; i++ }
                c == '}' -> { if (depth == 0) return i; depth--; i++ }
                c == '(' || c == '[' -> { paren++; i++ }
                c == ')' || c == ']' -> { paren--; i++ }
                depth == 0 && paren == 0 && i in stops -> return i
                else -> i++
            }
        }
        return bodyEnd
    }

    /** Brace nesting at every offset of [unit], counting the opener's own position as still outside. */
    private fun braceDepths(unit: String): IntArray {
        val out = IntArray(unit.length)
        var depth = 0
        for (i in unit.indices) {
            if (unit[i] == '}') depth--
            out[i] = depth
            if (unit[i] == '{') depth++
        }
        return out
    }

    /** Offset of the initialiser's `=` within [unit], at its top level, or null if it has none. */
    private fun topLevelAssign(unit: String): Int? {
        val marks = assign.findAll(unit).map { it.range.first }.toSet()
        var depth = 0
        for (i in unit.indices) {
            when (unit[i]) {
                '{', '(', '[' -> depth++
                '}', ')', ']' -> depth--
                else -> if (depth == 0 && i in marks) return i
            }
        }
        return null
    }

    /** Index just PAST the `}` matching the `{` at [open], or null if unbalanced. */
    private fun matchingBrace(code: String, open: Int): Int? {
        var depth = 0
        var i = open
        while (i < code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i + 1 }
            }
            i++
        }
        return null
    }
}

// The guard's own POSITIVE CONTROL, run at the head of every execution of
// `forbidCoroutineLaunchDuringConstruction` below.
//
// WHY IT IS IN THE TASK AND NOT IN A TEST SOURCE SET. The scanner lives in this script, which no test
// source set can reach — `build-logic` has no test harness and neither does the root build. The
// alternative to running it here is not running it. And running it here is strictly better than a
// separate test would be: the fixtures are folded into the task-action implementation hash, so the
// controls re-run exactly when the scanner could have changed, and never when it could not.
//
// WHY IT EXISTS AT ALL. A lexical guard that stops matching is GREEN BY ABSENCE — the whole tree
// passes, `check` succeeds, and the only symptom is the next instance of the defect shipping. That
// failure mode is #2465's own subject matter, so proving the scanner still FIRES is not optional
// ceremony: without it a green here means "no file matched", which is also what a broken regex says.
// So the arms are two-sided on purpose. The `#2462` arm is the exact structure of the pre-fix
// `NwSeam` (seven launching properties, plus the local `val job = scope.launch { … }` inside a
// function that was never the defect); the `fixed` arm is that same class rewritten the way #2464
// rewrote it, and it must be SILENT. An arm that only proved firing would pass a scanner that flagged
// everything, which is the other way to be useless.
//
// The `init { }` arms (#2482) are the same two-sidedness one construct over: `initNotLast` must fire
// and `fixed` must stay silent, and between them they pin the ONE thing that distinguishes the shapes
// — whether anything the block could read half-built is declared below it.
object ConstructionLaunchControls {
    /** The pre-fix `NwSeam` shape (#2462): launches as property initialisers, and one that is not. */
    private val defect = """
        class NwSeam(private val scope: CoroutineScope) : Seam {
            private val conns = mutableMapOf<String, Conn>()
            private val openedJob: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { openedLoop() }
            private val bytesJob: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { bytesLoop() }
            private val closedJob: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { closedLoop() }
            private val statesJob: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { statesLoop() }
            private val drainJob: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { drainLoop() }
            private val pathJob: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { pathLoop() }
            private val silenceJob: Job = scope.launch { inboundSilenceLoop() }

            private fun reconcile(endpoint: Endpoint) {
                val job = scope.launch(start = CoroutineStart.LAZY) { onGraceExpired(endpoint) }
                graceJobs[endpoint] = job
            }

            // The field #2462's `silenceJob` body read: declared BELOW it, so still null when it ran.
            private val watchdogWake = MutableStateFlow(0L)
        }
    """.trimIndent()

    /** The same class as #2464 rewrote it: one `init { }`, placed last. Must be silent. */
    private val fixed = """
        class NwSeam(private val scope: CoroutineScope) : Seam {
            private val conns = mutableMapOf<String, Conn>()
            private val watchdogWake = MutableStateFlow(0L)

            private fun reconcile(endpoint: Endpoint) {
                val job = scope.launch(start = CoroutineStart.LAZY) { onGraceExpired(endpoint) }
                graceJobs[endpoint] = job
            }

            init {
                scope.launch(start = CoroutineStart.UNDISPATCHED) { openedLoop() }
                scope.launch(start = CoroutineStart.UNDISPATCHED) { bytesLoop() }
                scope.launch { inboundSilenceLoop() }
            }
        }
    """.trimIndent()

    /** Every shape the rule must stay OFF, in one file. Must be silent. */
    private val quiet = """
        class Bystander(private val scope: CoroutineScope) {
            private class Batch(val rows: List<Row>, val code: Code)

            private val queue = Channel<Batch>(Channel.UNLIMITED)
            private val lazyJob by lazy { scope.launch { drain() } }
            private val computed: Job get() = scope.launch { drain() }
            private var assigned: Job? = null

            // A COLD builder: its body runs on collection, not at construction.
            override val incoming: Flow<Swatch> = channelFlow {
                val frames = launch { userFrames.collect { send(it) } }
                _state.first { it is SeamState.Torn }
                frames.cancel()
            }

            private fun rearm(id: String) {
                assigned = scope.launch { drain() }
                deferrals[id] = scope.launch { redial(id) }
                val local = scope.async { probe() }
                registry.forEach { r -> r.job = scope.launch { drain() } }
            }

            init {
                scope.launch { drain() }
            }
        }

        interface Marker

        object Registry {
            fun start(scope: CoroutineScope) { scope.launch { drain() } }
        }
    """.trimIndent()

    /**
     * A class LITERAL above a top-level function, the shape every Apple bridge file opens with. Read as
     * a declaration it captures `mc_browser_start`'s body as a class body and reports its local `val`s;
     * measured as 4 false positives before the `:` went into the keyword lookbehind. Must be silent.
     */
    private val literals = """
        internal class BrowserState(val factory: Factory, dispatcher: CoroutineDispatcher) {
            val scope: CoroutineScope = CoroutineScope(dispatcher + SupervisorJob())
        }

        @OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)
        @CName("mc_browser_start")
        public fun mc_browser_start(runtimeHandle: COpaquePointer?): COpaquePointer? {
            val factory = runtimeHandle.asStableRef<Factory>().get()
            val state = BrowserState(factory, Dispatchers.Default)
            state.scope.launch { browser.discoveries().collect { emit(it) } }
            return StableRef.create(state).asCPointer()
        }
    """.trimIndent()

    /**
     * A multi-line initialiser, an `async`, an explicit primary constructor, and computed properties
     * above the launch. `RoutedRaftTransport`'s shape: `internal constructor` in the header used to be
     * read as the start of the next declaration, so the class was called bodiless and its launch went
     * unreported — a silent MISS, the failure direction a baselined guard cannot show you.
     */
    private val awkward = """
        public class Awkward internal constructor(
            private val inner: Transport,
            scope: CoroutineScope,
        ) : Transport {
            override val selfId: NodeId get() = inner.selfId
            override val cap: Int? get() = inner.cap?.let { (it - 1).coerceAtLeast(0) }

            private val late: Deferred<Int> =
                scope
                    .async { compute() }
        }
    """.trimIndent()

    /**
     * An `init { }` block that is NOT last: a construction-initialised property sits below it, so the
     * launched body could read that field before the constructor filled it. #2482's shape, and the one
     * the property rule alone was blind to. The accessor above [incoming] is load-bearing in the other
     * direction — it must NOT be what closes the block out, or the rule would fire on every decorator
     * in the tree.
     */
    private val initNotLast = """
        class Bridge(private val scope: CoroutineScope, private val delegate: Seam) : Seam {
            private val staging = Channel<Frame>(64)
            private val spool = Spool<Frame>()

            init {
                scope.launch { for (frame in staging) spool.deliver(frame) }
            }

            override val selfId: PeerId get() = delegate.selfId
            override val incoming: Flow<Frame> = spool.incoming

            fun close() { scope.cancel() }
        }
    """.trimIndent()

    /**
     * `BridgeNwApi`'s actual shape, which must stay SILENT: below the block there are only accessors,
     * functions holding local `val`s, a nested class whose constructor properties live in its header,
     * and a `companion object` whose members are initialised on the companion's own first touch rather
     * than with this instance. Each of those is a way the walk could wrongly claim a property below the
     * block, and this is the arm that says it does not.
     */
    private val initLastButForMembersWithNoField = """
        class Bridge(private val scope: CoroutineScope) {
            private val staging = Channel<Frame>(64)

            init {
                scope.launch { for (frame in staging) emit(frame) }
                scope.launch { watch() }
            }

            override val selfId: PeerId get() = delegate.selfId
            val ready: Boolean get() = staging.isEmpty

            fun close() {
                val pending = staging.tryReceive()
                scope.cancel()
            }

            private class Disposer(private val handle: Pointer) : Runnable {
                override fun run() { handle.destroy() }
            }

            private companion object {
                private const val BUFFER = 64
                private val CLEANER: Cleaner = Cleaner.create()
            }
        }
    """.trimIndent()

    /**
     * A `by lazy` below the block. Its DELEGATE is a field written in declaration order like any other,
     * so it is the same hazard — but [ConstructionLaunchScanner]'s unit ends AT the `by`, leaving no
     * `=` to find, so it takes a second test rather than one. Nothing in-tree has this shape today,
     * which is exactly why it needs an arm: an untested branch of a lexical guard is green by absence.
     */
    private val initAboveDelegate = """
        class Delegating(private val scope: CoroutineScope) {
            private val staging = Channel<Frame>(64)

            init {
                scope.launch { drain(staging) }
            }

            private val heavy: Codec by lazy { Codec(staging) }
        }
    """.trimIndent()

    /**
     * Throws with a legible diff when any arm's verdict is wrong; returns how many arms RAN, so the
     * stamp reports a number the code produced rather than one a comment claims. The distinction is
     * not pedantry — the first draft of this guard wrote "fired on all 4 arms" into the stamp as a
     * literal, and it went on saying 4 after a fifth arm was added.
     */
    fun verify(): Int {
        fun scan(source: String) =
            ConstructionLaunchScanner.violations(KotlinCodeScanner.stripNonCode(source))
        val failures = mutableListOf<String>()
        var arms = 0
        fun expect(
            arm: String,
            source: String,
            want: Int,
            wantProperties: List<String> = emptyList(),
            wantSites: List<ConstructionLaunchScanner.Site> = emptyList(),
        ) {
            arms++
            val got = scan(source)
            val wrong = got.size != want ||
                (wantProperties.isNotEmpty() && got.map { it.property } != wantProperties) ||
                (wantSites.isNotEmpty() && got.map { it.site } != wantSites)
            if (wrong) {
                failures += "  $arm — expected $want violation(s)" +
                    (if (wantProperties.isEmpty()) "" else " on $wantProperties") +
                    (if (wantSites.isEmpty()) "" else " at $wantSites") +
                    ", got ${got.size}: ${got.map { "${it.site}/${it.property}@${it.line}(${it.starter})" }}"
            }
        }
        val fromProperty = ConstructionLaunchScanner.Site.PROPERTY_INITIALISER
        val fromInit = ConstructionLaunchScanner.Site.INIT_BLOCK
        expect(
            "defect (#2462's pre-fix NwSeam shape)",
            defect,
            7,
            listOf("openedJob", "bytesJob", "closedJob", "statesJob", "drainJob", "pathJob", "silenceJob"),
            List(7) { fromProperty },
        )
        expect("fixed (#2464's init { } placed last)", fixed, 0)
        expect("quiet (accessor, delegate, cold builder, function body, local val, field assign)", quiet, 0)
        expect("literals (`::class` above a top-level function)", literals, 0)
        expect(
            "awkward (explicit primary constructor, multi-line initialiser, async)",
            awkward,
            1,
            listOf("late"),
            listOf(fromProperty),
        )
        expect("initNotLast (#2482: an initialised property below the block)", initNotLast, 1, listOf("incoming"), listOf(fromInit))
        expect("initLastButForMembersWithNoField (accessors, functions, nested class, companion)", initLastButForMembersWithNoField, 0)
        expect("initAboveDelegate (#2482: a `by lazy` below the block)", initAboveDelegate, 1, listOf("heavy"), listOf(fromInit))
        if (failures.isNotEmpty()) {
            error(
                "forbidCoroutineLaunchDuringConstruction's OWN POSITIVE CONTROL failed (#2465, #2482).\n" +
                    "The scanner no longer agrees with the shapes it exists to decide, so its verdict on " +
                    "the tree means nothing — a lexical guard that stops matching is GREEN BY ABSENCE, " +
                    "which is indistinguishable from a clean tree. Fix the scanner, or, if a fixture is " +
                    "genuinely wrong, fix the fixture and say in the PR why the new expectation is the " +
                    "correct one.\n" + failures.joinToString("\n"),
            )
        }
        return arms
    }
}

// Guard: forbid starting a coroutine BEFORE CONSTRUCTION COMPLETES — from a class-member property
// initialiser (#2465), or from an `init { }` block that something construction-initialised is declared
// below (#2482).
//
// The rule, the rationale and every boundary it does and does not decide are on
// `ConstructionLaunchScanner` above; the positive control that keeps it from going green by
// absence is on `ConstructionLaunchControls`, and runs first on every execution.
//
// THE BASELINE IS A PER-FILE COUNT RATCHET, the shape `forbidTightRunTestTimeout` uses and for the
// same reason: a file allowlist exempts exactly the file that has already proved it attracts the
// shape, so the NEXT launch added to `NearbySeam` — which has four — would land green. A count fails
// on an increase, so a file at its baseline is not a licence to add one more. Sweeping a file drives
// its count to zero and deletes its entry; the baseline only moves down.
//
// THE TWO SHAPES BASELINE SEPARATELY, in two maps rather than one summed count. A single count per
// file would let a branch sweep one property initialiser and add one init block in the same edit and
// stay green — the ratchet would hold arithmetically while the class of defect grew. They also have
// different fixes, so a merged failure message could not say what to do.
//
// It also fails on a baselined path that is no longer scanned at all — deleted, renamed, or moved out
// of a production source set — for the reason `verifyModuleTable` checks its own stale direction: an
// entry naming a file nobody has is a grandfathering claim about nothing, and no other check can
// catch it. A DECREASE within a still-present file is deliberately
// not failed, same as the sibling: it would red-light a branch that merely deletes one of the four.
val forbidCoroutineLaunchDuringConstruction by tasks.registering {
    group = "verification"
    description =
        "Fails when a coroutine is started before construction completes — from a property initialiser, or from an init { } block with a property below it (#2465, #2482)."
    // Both production layouts: the KMP `src/<target>Main/` and the plain-JVM `src/main/`, for the
    // reason the sibling guard gives — one pattern expresses either, and the KMP one silently drops
    // `:kuilt-scale`, `:demo-cli` and `:examples`.
    val sources = kotlinSourcesIn(
        subprojects.map { it.projectDir.resolve("src") },
        listOf("*Main/**/*.kt", "main/**/*.kt"),
    )
    inputs.files(sources).withPropertyName("kotlinProductionSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict is
    // a function of file PATHS (the baseline keys) and file CONTENTS, both captured by a RELATIVE
    // fingerprint — so a cache hit genuinely means "this exact source was verified green".
    val stamp = layout.buildDirectory.file("verification/forbid-coroutine-launch-during-construction.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    // The baseline MUST stay a literal here. Per "Guard plumbing" above it is covered by the cache key
    // only because it is folded into the task-action implementation hash; moving it to
    // `gradle.properties` or a resource would silently drop it out and reintroduce the stale-green
    // class the stamps were made safe against. Counts are as of #2465, from this scanner — regenerate
    // after a sweep by reading the failure, never by hand.
    val propertyBaseline = mapOf(
        "kuilt-cluster/src/commonMain/kotlin/us/tractat/kuilt/cluster/RoutedRaftTransport.kt" to 1,
        "kuilt-cluster/src/commonMain/kotlin/us/tractat/kuilt/cluster/RoutedUnicastRouter.kt" to 1,
        "kuilt-liveness/src/commonMain/kotlin/us/tractat/kuilt/liveness/SoloDeadlineDetector.kt" to 1,
        "kuilt-nearby/src/commonMain/kotlin/us/tractat/kuilt/nearby/NearbySeam.kt" to 4,
        "kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/election/SeamElectionLobby.kt" to 1,
    )
    // The #2482 shape, counted separately for the reason above. Every entry here is an `init { }` whose
    // launched body reads only state declared ABOVE it — i.e. correct today, and correct POSITIONALLY,
    // which is what the ratchet exists to stop from silently becoming untrue. All four are the same
    // decorator shape: a pipe started in `init`, with `override val incoming = <spool>` below it.
    val initBaseline = mapOf(
        "kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/MuxBase.kt" to 1,
        "kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/SingleCollectionConnection.kt" to 1,
        "kuilt-test/src/commonMain/kotlin/us/tractat/kuilt/test/FaultySeam.kt" to 1,
        "kuilt-test/src/commonMain/kotlin/us/tractat/kuilt/test/FlakyLifecycleSeam.kt" to 1,
    )
    doLast {
        val arms = ConstructionLaunchControls.verify()
        val found = sortedMapOf<String, List<ConstructionLaunchScanner.Violation>>()
        val scanned = mutableSetOf<String>()
        sources.files.forEach { file ->
            val path = file.relativeTo(rootPath).invariantSeparatorsPath
            scanned += path
            val raw = file.readText()
            if ("launch" !in raw && "async" !in raw) return@forEach
            val hits = ConstructionLaunchScanner.violations(KotlinCodeScanner.stripNonCode(raw))
            if (hits.isNotEmpty()) found[path] = hits
        }
        val stale = (propertyBaseline.keys + initBaseline.keys).filter { it !in scanned }.sorted()
        if (stale.isNotEmpty()) {
            error(
                "forbidCoroutineLaunchDuringConstruction's baseline names production source that no " +
                    "longer exists (#2465). A grandfathering entry for a file nobody has is a claim about " +
                    "nothing — if the file was swept, renamed or moved, delete its entry in the same " +
                    "edit:\n  " + stale.joinToString("\n  "),
            )
        }

        fun regressionsFor(site: ConstructionLaunchScanner.Site, baseline: Map<String, Int>) =
            found.mapValues { (_, hits) -> hits.filter { it.site == site } }
                .filter { (path, hits) -> hits.size > (baseline[path] ?: 0) }

        fun detailFor(regressions: Map<String, List<ConstructionLaunchScanner.Violation>>, baseline: Map<String, Int>) =
            regressions.entries.joinToString("\n") { (path, hits) ->
                val was = baseline[path]
                val from = if (was == null) "no baseline (this file is new to the ratchet)" else "baseline $was"
                "  $path — $from, now ${hits.size}\n" +
                    hits.joinToString("\n") {
                        val where = when (it.site) {
                            ConstructionLaunchScanner.Site.PROPERTY_INITIALISER ->
                                "in the initialiser of `${it.property}`"
                            ConstructionLaunchScanner.Site.INIT_BLOCK ->
                                "in an init { } block, with `${it.property}` declared below it"
                        }
                        "    :${it.line}  ${it.starter} $where"
                    }
            }

        // Shared tail: both shapes have the same fix and the same ratchet discipline.
        val theFix =
            "  THE FIX IS STRUCTURAL, not a reordering: start it from an `init { }` block placed " +
                "LAST in the class body, or from an explicit `start()` called after construction. " +
                "Hoisting the field above the launch fixes only the instance and leaves a pairwise " +
                "constraint standing that the next edit silently breaks.\n" +
                "      init { scope.launch { … } }            // last in the class body — NwSeam (#2464)\n" +
                "      fun start() { scope.launch { … } }     // called after construction — NwLoom\n" +
                "  `NwLoom` is the counter-example done right: it launches nothing from a property, " +
                "only from `start()`, so it is immune BY CONSTRUCTION rather than by where its fields " +
                "happen to sit.\n" +
                "  This is a per-file COUNT ratchet, and being at baseline is not a licence to add one " +
                "more. Do NOT raise the baseline in `build.gradle.kts` — sweep the file (all-or-none, " +
                "so the next contributor copies the `init { }` rather than a neighbour) and delete its " +
                "entry.\n"

        val propertyRegressions =
            regressionsFor(ConstructionLaunchScanner.Site.PROPERTY_INITIALISER, propertyBaseline)
        if (propertyRegressions.isNotEmpty()) {
            error(
                "A coroutine is started from a CLASS-MEMBER PROPERTY INITIALISER (#2465).\n" +
                    "Kotlin initialises properties in DECLARATION ORDER, so the body runs against a " +
                    "partly-constructed object and every field declared BELOW the launch is still null. " +
                    "That is #2462: an NPE on the JVM and a SIGSEGV on Kotlin/Native, thrown inside a " +
                    "`launch` where nothing catches it — and invisible to the whole test suite, because a " +
                    "`StandardTestDispatcher` defers the body past the constructor.\n" +
                    theFix + detailFor(propertyRegressions, propertyBaseline),
            )
        }
        val initRegressions = regressionsFor(ConstructionLaunchScanner.Site.INIT_BLOCK, initBaseline)
        if (initRegressions.isNotEmpty()) {
            error(
                "A coroutine is started from an `init { }` block that is NOT LAST — something whose " +
                    "backing field the constructor fills is declared below it (#2482).\n" +
                    "An `init { }` block runs in the same DECLARATION-ORDER pass as the properties around " +
                    "it, so moving a launch into one is only half the fix: below the block, every such " +
                    "field is still null when the body runs, exactly as in #2462. Nothing is broken yet if " +
                    "the body does not happen to read one — which is the problem. That is a PAIRWISE " +
                    "constraint between two declarations, re-checked by hand on every future edit, with " +
                    "nothing to catch a violation.\n" +
                    theFix + detailFor(initRegressions, initBaseline),
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${sources.files.size} production Kotlin sources scanned, " +
                "${found.size} file(s) at or below baseline (${found.values.sumOf { it.size }} sites); " +
                "positive control agreed on all $arms arms\n",
        )
    }
}

// Locates a suspend-shaped call inside a THREAD-BOUND lock body, for `forbidSuspendCallUnderLock`
// below (#2480). Same `object` rationale as the sibling scanners: it is invoked from inside `doLast`,
// where a script-level function reference would capture the unserializable `Build_gradle` instance.
//
// THE DEFECT. `kotlinx.atomicfu.locks.reentrantLock` is a THREAD-bound mutex: the thread that locked
// it must be the thread that unlocks it. `withLock` is `inline` with a NON-`crossinline` block, so a
// `suspend` call written inside it compiles silently whenever the enclosing function is `suspend` —
// the compiler raises nothing. If that call actually suspends, the coroutine resumes wherever the
// dispatcher puts it, and the `finally { unlock() }` runs on a thread that never owned the lock.
//
// Nothing in this repo's suite can reach it. Every `:kuilt-nw` test runs on a `StandardTestDispatcher`,
// which resumes on the same thread, so the illegal unlock never happens and the defect is
// STRUCTURALLY unreachable. Only a real multi-threaded dispatcher reaches it, and then only
// probabilistically (#2466). `NwSeam` states the rule in its own KDoc — "No `suspend`/`api.*` call
// ever runs under the lock; targets are snapshotted under the lock, then sent/disconnected/delivered
// outside it" — and until #2480 nothing enforced it.
//
// WHY THE RULE IS BLUNT AND NOT PRECISE, per #2465's reasoning: the precise question — does this call
// transitively suspend? — needs a call graph, and the tool that could have computed one was detekt
// with type resolution, which reached neither `appleMain` nor `commonTest`, and is gone as of #2540.
// A file scan reaches
// every source set on every platform at no build cost. So the token list below over-approximates on
// purpose, and the per-file count ratchet absorbs it.
//
// WHAT IT IS NOT BLUNT ABOUT, because being blunt there would make it USELESS rather than merely
// noisy. Two distinctions are load-bearing, and both were derived by measurement rather than reasoned
// in; the issue's premise named neither, and taking it literally produced 13 findings of which all 13
// were false:
//
//   * A `kotlinx.coroutines.sync.Mutex` is COROUTINE-bound, not thread-bound. Holding one across a
//     suspension point is its entire purpose — ownership follows the coroutine, so resuming on
//     another thread is harmless. It is spelled `withLock` too, and 18 production files import it.
//     Flagging those is not over-approximation, it is a category error, and the fix this guard
//     prescribes ("snapshot, then act outside the lock") is wrong advice for a `Mutex`. So the
//     receiver is resolved per call site — `= reentrantLock()`/`: ReentrantLock` is thread-bound,
//     `= Mutex()`/`: Mutex` is not — rather than keying on the method name or the file's imports.
//     Six files import BOTH, three of them UNALIASED (`WarpMetricExporter` and its two siblings), so
//     the name genuinely cannot decide it; and `NearbySeam` imports the atomicfu one ALIASED
//     (`withReentrantLock`) while leaving the bare `withLock` bound to `Mutex`, which is the exact
//     inversion a name-keyed rule gets backwards. Resolving the receiver makes aliasing a non-issue.
//
//   * A lambda CONSTRUCTED under the lock does not RUN under it. `scope.launch { … }` is dispatched
//     later; a SAM constructor (`OutboundSender { payload -> rawSeam.broadcast(…) }` in
//     `MuxServerLoom`) is stored and invoked by someone else. Both bodies are outside the critical
//     section, and both are the PRESCRIBED fix — `NwLoom` writes the argument inline at its own
//     redial site ("Eager launch: the body is dispatched (never runs inline under this lock — no
//     suspend under the lock)"). Counting them would have baselined `NwSeam` at 5, `SeamRoom` at 4
//     and `NwLoom` at 2 — grandfathering the three files this guard most exists to protect, so that
//     the next REAL violation added to any of them lands green under the ratchet. That is the
//     "fixture config picks the vacuous case" failure arriving through the front door: the blunter
//     rule is the WEAKER one here, not the safer one. `forEach`/`let`/`getOrPut` are deliberately NOT
//     treated as deferring — those run inline, under the lock, and a suspend call in one is real.
//
// WHAT IT CANNOT DISTINGUISH, stated rather than papered over:
//   * `.close(` is not a token. `Seam.close()` IS suspend and `Channel.close()` is NOT, they are
//     lexically identical, and the one in-tree instance is the safe one (`spool.close()` under
//     `NwSeam`'s lock). Including it would grandfather `NwSeam` at 1 forever to catch a shape that
//     the same-file-`suspend fun` rule already catches whenever the close goes through a helper.
//   * `.first(` IS a token, and `List.first()` is not suspend. It fires nowhere in the tree today, so
//     it costs nothing now; if it ever false-positives, the shape to reach for is the same one the
//     deferring mask uses — decide it structurally, do not silently drop the token.
//   * A lock reached through a helper, a superclass, or another file. The receiver must be resolvable
//     in the SAME file. Rather than skip such a site silently, `unresolvedLockReceivers` reports it
//     and the task fails: an unresolvable receiver is the guard's single largest silent-miss mode, so
//     it is made loud. The remedy is to give the property an explicit type (`private val lock:
//     ReentrantLock`), which is also what makes it readable. Zero sites need this today.
//   * A capitalised identifier before `{` is read as a SAM constructor and masked, so a suspend call
//     inside a capitalised INLINE helper's lambda would be missed. No such helper exists in tree.
//   * A thread-bound WRAPPER is known by name: `ReplicatorLock` (`:kuilt-quilter`), `NodeLock` and
//     `ControlLock` (`:kuilt-heddle`), `WarpLock` (`:kuilt-warp`) and `RoomLock` (`:kuilt-session`), each a `reentrantLock` behind an
//     inline body call that publishes or runs its effects on release (#4128, #4165). A new wrapper
//     whose body call is not named `with…Lock` is neither scanned nor reported until its type joins
//     the two regexes below: `ReplicatorLock`'s `section` was missed that way. A wrapper whose body
//     call IS `withLock` but whose type is missing here fails as unresolved, which is how #4165's two
//     were caught.
object LockBodyScanner {
    /**
     * The cheap text pre-filter the task runs before stripping a file: a file naming none of these
     * is not scanned at all. The wrappers' type names are here because `Quilter`'s sections are
     * `lock.section`, with no `withLock` in the file — dropping `Quilter.kt` from the scan silently is
     * how #4128 found it. `LockBodyControls` sends one arm through this, so it cannot drift alone.
     */
    private val mayLockTokens =
        listOf("withLock", "synchronized(", "withMutex", "ReplicatorLock", "NodeLock", "ControlLock", "WarpLock", "RoomLock")

    /** Whether [raw], a file's whole text, can hold a lock body at all: the task's pre-filter. */
    fun mayLock(raw: String): Boolean = mayLockTokens.any { it in raw }

    /** One offending site: the suspend-shaped call, and the lock whose body it sits in. */
    data class Violation(val line: Int, val call: String, val holder: String, val lockLine: Int)

    /** A lock-shaped call whose receiver this file does not declare, so the scanner cannot judge it. */
    data class Unresolved(val line: Int, val receiver: String, val call: String)

    // `.` and `:` in the lookbehinds are load-bearing for the same reason the sibling scanner records:
    // a qualified name is not a declaration, and `a.val` / `Foo::class` must not open one.
    private val threadBoundInit =
        Regex(
            """(?<![A-Za-z0-9_.:])(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*[^=\n]+?)?=\s*""" +
                """(?:reentrantLock|ReentrantLock|SynchronizedObject|ReplicatorLock|NodeLock|ControlLock|WarpLock|RoomLock)\s*\(""",
        )
    private val threadBoundTyped =
        Regex(
            """(?<![A-Za-z0-9_.:])(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*:\s*""" +
                """(?:ReentrantLock|SynchronizedObject|ReplicatorLock|NodeLock|ControlLock|WarpLock|RoomLock)(?![A-Za-z0-9_])""",
        )
    private val coroutineBoundInit =
        Regex(
            """(?<![A-Za-z0-9_.:])(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*[^=\n]+?)?=\s*""" +
                """Mutex\s*\(""",
        )
    private val coroutineBoundTyped =
        Regex(
            """(?<![A-Za-z0-9_.:])(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*:\s*Mutex(?![A-Za-z0-9_])""",
        )

    // The types whose `afterRelease` runs its effect once the outermost hold lets go: the only receivers
    // whose `afterRelease { … }` body is deferred. A type joins here when it declares one (#4165).
    private val afterReleaseInit =
        Regex(
            """(?<![A-Za-z0-9_.:])(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*(?::\s*[^=\n]+?)?=\s*""" +
                """(?:ReplicatorLock|ControlLock|RoomLock)\s*\(""",
        )
    private val afterReleaseTyped =
        Regex(
            """(?<![A-Za-z0-9_.:])(?:val|var)\s+([A-Za-z_][A-Za-z0-9_]*)\s*:\s*""" +
                """(?:ReplicatorLock|ControlLock|RoomLock)(?![A-Za-z0-9_])""",
        )

    /** A `fun` declared in this file, by its name: `launchAfterRelease` is deferred only where it is one. */
    private val funDecl = Regex("""(?<![A-Za-z0-9_.:])fun\b([^(\n]*)\(""")

    /** What a file declares that decides whether a `…AfterRelease { … }` body is deferred. */
    private class Deferral(val afterReleaseHolders: Set<String>, val localFuns: Set<String>)

    private fun deferralOf(code: String) = Deferral(
        afterReleaseHolders = (afterReleaseInit.findAll(code) + afterReleaseTyped.findAll(code))
            .map { it.groupValues[1] }
            .toSet(),
        localFuns = funDecl.findAll(code)
            .mapNotNull { trailingIdentifier.find(it.groupValues[1])?.groupValues?.get(1) }
            .toSet(),
    )

    /** `receiver.method {` — the shape every `withLock` call site takes, whatever the alias. */
    private val trailingLambdaCall =
        Regex("""(?<![A-Za-z0-9_.])([A-Za-z_][A-Za-z0-9_]*)\s*\.\s*([A-Za-z_][A-Za-z0-9_]*)\s*\{""")

    /** A method name that can only be a lock acquisition, for the unresolved-receiver report. */
    private val lockMethod = Regex("""^with[A-Za-z0-9_]*(?:Lock|Mutex)$""")

    private val synchronizedCall = Regex("""(?<![A-Za-z0-9_.:])synchronized\s*\(""")

    /**
     * A `suspend fun` declared in this file. Modifiers precede `suspend` (`private suspend fun`), and
     * `inline`/`operator` can follow it, so the run between `suspend` and `fun` stays open. The name
     * is the last identifier before the parameter list, which strips both a generic parameter list
     * and an extension receiver (`suspend fun <T> Foo.bar(` → `bar`).
     */
    private val suspendFunDecl = Regex("""(?<![A-Za-z0-9_.:])suspend\s+(?:[A-Za-z]+\s+)*fun\b([^(\n]*)\(""")
    private val trailingIdentifier = Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*$""")

    /**
     * Lambdas that do NOT execute under the lock: the coroutine builders (dispatched onto a scope) and
     * cold-flow builders (run on collection). A SAM constructor is handled separately, by the
     * capitalised-identifier test — it is stored and invoked by its consumer.
     *
     * Matched by bare name, whatever the receiver. The two after-release names are not here, because
     * a bare name is not enough for them: see [isDeferredOpener].
     */
    private val deferring = setOf(
        "launch", "async", "flow", "channelFlow", "callbackFlow", "produce", "lazy",
    )

    /**
     * Calls the scanner can see are suspending. Over-approximate by design; the two exceptions where
     * precision was bought deliberately are on the object's KDoc. `api.x(` is a CALL rather than the
     * issue's bare `api.`, because `api.connectionStates.value` is a `StateFlow` field read that does
     * not suspend and appears twice under `NwSeam`'s lock — the bare token flags both.
     */
    private val suspendShapes: List<Pair<String, Regex>> = listOf(
        "delay(" to Regex("""(?<![A-Za-z0-9_.])delay\s*\("""),
        "withContext(" to Regex("""(?<![A-Za-z0-9_.])withContext\s*\("""),
        "withTimeout(" to Regex("""(?<![A-Za-z0-9_.])withTimeout(?:OrNull)?\s*\("""),
        "coroutineScope {" to Regex("""(?<![A-Za-z0-9_.])(?:coroutineScope|supervisorScope)\s*\{"""),
        ".send(" to Regex("""\.send\s*\("""),
        ".emit(" to Regex("""\.emit\s*\("""),
        ".collect(" to Regex("""\.collect\s*[({]"""),
        ".first(" to Regex("""\.first\s*[({]"""),
        ".await(" to Regex("""\.await\s*\("""),
        ".join()" to Regex("""\.join\s*\(\s*\)"""),
        ".receive(" to Regex("""\.receive\s*\("""),
        ".broadcast(" to Regex("""\.broadcast\s*\("""),
        ".sendTo(" to Regex("""\.sendTo\s*\("""),
        "api.x(" to Regex("""(?<![A-Za-z0-9_.])api\s*\.\s*[A-Za-z_][A-Za-z0-9_]*\s*\("""),
    )

    /** In source order, over already-stripped [code]. */
    fun violations(code: String): List<Violation> {
        val threadBound = threadBoundHolders(code)
        val localSuspend = suspendFunDecl.findAll(code)
            .mapNotNull { trailingIdentifier.find(it.groupValues[1])?.groupValues?.get(1) }
            .toSet()
        val deferral = deferralOf(code)
        val out = mutableListOf<Violation>()
        for ((brace, holder) in lockRegions(code, threadBound, deferral)) {
            val end = matchingBrace(code, brace) ?: continue
            val body = maskDeferredLambdas(code, brace + 1, end, deferral)
            val lockLine = code.take(brace).count { it == '\n' } + 1
            fun record(at: Int, call: String) {
                out += Violation(
                    line = code.take(brace + 1 + at).count { it == '\n' } + 1,
                    call = call,
                    holder = holder,
                    lockLine = lockLine,
                )
            }
            suspendShapes.forEach { (name, rx) -> rx.findAll(body).forEach { record(it.range.first, name) } }
            // A call to a `suspend fun` of the same file, UNQUALIFIED. Requiring no leading `.` is what
            // keeps a file that declares `suspend fun close()` from flagging its own `channel.close()`.
            localSuspend.forEach { name ->
                Regex("""(?<![A-Za-z0-9_.])${Regex.escape(name)}\s*\(""")
                    .findAll(body)
                    .forEach { record(it.range.first, "$name(") }
            }
        }
        return out.sortedWith(compareBy({ it.line }, { it.call }))
    }

    /**
     * Lock acquisitions whose receiver this file does not declare. The scanner cannot tell a
     * thread-bound lock from a `Mutex` there, and a site it cannot judge must not be silently skipped
     * — that is the whole failure mode #2480 exists to end.
     */
    fun unresolvedLockReceivers(code: String): List<Unresolved> {
        val known = threadBoundHolders(code) + coroutineBoundHolders(code)
        return trailingLambdaCall.findAll(code)
            .filter { it.groupValues[1] !in known && lockMethod.matches(it.groupValues[2]) }
            .map {
                Unresolved(
                    line = code.take(it.range.first).count { c -> c == '\n' } + 1,
                    receiver = it.groupValues[1],
                    call = it.groupValues[2],
                )
            }
            .toList()
    }

    /** Identifiers bound to a THREAD-bound lock. A name resolved as a `Mutex` always wins. */
    private fun threadBoundHolders(code: String): Set<String> {
        val declared = (threadBoundInit.findAll(code) + threadBoundTyped.findAll(code))
            .map { it.groupValues[1] }
            .toSet()
        return declared - coroutineBoundHolders(code)
    }

    private fun coroutineBoundHolders(code: String): Set<String> =
        (coroutineBoundInit.findAll(code) + coroutineBoundTyped.findAll(code))
            .map { it.groupValues[1] }
            .toSet()

    /** Index of the `{` opening each thread-bound critical section, paired with how it was acquired. */
    private fun lockRegions(code: String, threadBound: Set<String>, deferral: Deferral): List<Pair<Int, String>> {
        val out = mutableListOf<Pair<Int, String>>()
        trailingLambdaCall.findAll(code)
            .filter { it.groupValues[1] in threadBound }
            // An after-release lock's `afterRelease { … }` is the one member whose body is not a section.
            .filterNot { it.groupValues[2] == "afterRelease" && it.groupValues[1] in deferral.afterReleaseHolders }
            .forEach { out += (it.range.last) to "${it.groupValues[1]}.${it.groupValues[2]}" }
        // `synchronized(x) { … }`: step over the balanced argument list to reach the body's `{`.
        for (m in synchronizedCall.findAll(code)) {
            var i = m.range.last
            var depth = 0
            while (i < code.length) {
                if (code[i] == '(') depth++
                if (code[i] == ')') { depth--; if (depth == 0) break }
                i++
            }
            while (i < code.length && code[i] != '{' && code[i] != '\n') i++
            if (i < code.length && code[i] == '{') out += i to "synchronized"
        }
        return out.sortedBy { it.first }
    }

    /**
     * The lock body from [from] to [end], with every DEFERRED lambda blanked out (newlines kept, so
     * line numbers survive). A body dispatched by `launch`/`async` or stored behind a SAM constructor
     * runs outside the critical section, and counting it would grandfather the very files this guard
     * protects — see the object's KDoc.
     */
    private fun maskDeferredLambdas(code: String, from: Int, end: Int, deferral: Deferral): String {
        val body = StringBuilder(code.substring(from, end))
        var i = from
        while (i < end) {
            if (code[i] == '{' && isDeferredOpener(code, i, deferral)) {
                val close = matchingBrace(code, i) ?: break
                for (k in i..minOf(close, end - 1)) {
                    if (code[k] != '\n') body[k - from] = ' '
                }
                i = close + 1
            } else {
                i++
            }
        }
        return body.toString()
    }

    /**
     * True when the lambda opening at [brace] is dispatched or stored rather than run inline. Read by
     * walking back over an optional balanced argument list to the identifier that owns the lambda, so
     * `scope.launch(start = CoroutineStart.LAZY) { … }` resolves to `launch`. Anything unrecognised is
     * treated as running INLINE, which is the conservative direction: `if`/`when`/`else`/`try` and
     * `forEach`/`let`/`getOrPut` all land there and keep their contents in scope.
     *
     * The two after-release names are decided by receiver, since a bare name would mask a body that
     * runs under the lock on any other type that declares one. `x.afterRelease { … }` is deferred only
     * when this file declares `x` as a `ReplicatorLock`, a `ControlLock` or a `RoomLock`, the types whose
     * `afterRelease` runs its effect after the outermost release (#4128, #4165).
     * `launchAfterRelease { … }` is deferred only unqualified, in a file that declares that `fun`:
     * `Quilter`'s. Another type with either member joins `afterReleaseInit`/`afterReleaseTyped`.
     */
    private fun isDeferredOpener(code: String, brace: Int, deferral: Deferral): Boolean {
        var i = brace - 1
        while (i >= 0 && code[i].isWhitespace()) i--
        if (i >= 0 && code[i] == ')') {
            var depth = 0
            while (i >= 0) {
                if (code[i] == ')') depth++
                if (code[i] == '(') { depth--; if (depth == 0) break }
                i--
            }
            i--
            while (i >= 0 && code[i].isWhitespace()) i--
        }
        val owner = trailingIdentifier.find(code.take(i + 1)) ?: return false
        val name = owner.groupValues[1]
        var j = owner.range.first - 1
        while (j >= 0 && code[j].isWhitespace()) j--
        val receiver = if (j >= 0 && code[j] == '.') {
            trailingIdentifier.find(code.take(j))?.groupValues?.get(1)
        } else {
            null
        }
        val qualified = j >= 0 && code[j] == '.'
        return when (name) {
            "afterRelease" -> receiver in deferral.afterReleaseHolders
            "launchAfterRelease" -> !qualified && name in deferral.localFuns
            else -> name in deferring || name.first().isUpperCase()
        }
    }

    /** Index OF the `}` matching the `{` at [open], or null if unbalanced. */
    private fun matchingBrace(code: String, open: Int): Int? {
        var depth = 0
        var i = open
        while (i < code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        return null
    }
}

// The guard's own POSITIVE CONTROL, run at the head of every execution of `forbidSuspendCallUnderLock`
// below. Same rationale as the sibling's, and MORE load-bearing here than anywhere else in this file:
// the tree is CLEAN, so the baseline is EMPTY, and an empty baseline is exactly what a scanner that
// matches nothing also produces. Without these arms a green means "no file matched", which is
// indistinguishable from "every regex broke". The arms are two-sided on purpose — a scanner that
// flagged everything would pass a firing-only control, and the `deferred`/`mutex` arms are precisely
// where the 13 measured false positives came from.
object LockBodyControls {
    /** Genuinely under the lock: an inline `forEach`, a direct call, and a same-file `suspend fun`. */
    private val defect = """
        class NwSeam(private val api: NwApi) {
            private val lock = reentrantLock()
            private val conns = mutableMapOf<String, Conn>()

            suspend fun evict(id: String) = lock.withLock {
                api.disconnect(id)
                conns.values.forEach { it.link.send(farewell) }
                drainSpool()
                delay(100)
            }

            private suspend fun drainSpool() { }
        }
    """.trimIndent()

    /** The prescribed fix: snapshot under the lock, act outside it. Must be silent. */
    private val fixed = """
        class NwSeam(private val api: NwApi) {
            private val lock = reentrantLock()
            private val conns = mutableMapOf<String, Conn>()

            suspend fun evict(id: String) {
                val targets = lock.withLock {
                    val snapshot = conns.values.toList()
                    conns.remove(id)
                    snapshot
                }
                api.disconnect(id)
                targets.forEach { it.link.send(farewell) }
            }
        }
    """.trimIndent()

    /**
     * Every measured false positive, in one file: a dispatched `launch` body, a stored SAM
     * constructor, and a `StateFlow` field read through `api`. All three are real in-tree shapes
     * (`NwSeam`, `NwLoom`, `MuxServerLoom`) and all three must be silent — counting them would
     * baseline the three files this guard most exists to protect.
     */
    private val deferred = """
        class NwLoom(private val api: NwApi, private val scope: CoroutineScope) {
            private val lock = reentrantLock()

            fun arm(id: String) = lock.withLock {
                val states = api.connectionStates.value
                redialers[id] = scope.launch(start = CoroutineStart.LAZY) {
                    delay(grace)
                    onGraceExpired(id)
                }
                senders[id] = OutboundSender { payload -> rawSeam.broadcast(payload) }
                states
            }

            private suspend fun onGraceExpired(id: String) { }
        }
    """.trimIndent()

    /**
     * A `kotlinx.coroutines.sync.Mutex` is COROUTINE-bound; holding it across a suspension point is
     * its purpose. Must be silent — 18 production files do exactly this.
     */
    private val mutex = """
        class RoomHost(private val seam: Seam) {
            private val startMutex = Mutex()

            suspend fun start() = startMutex.withLock {
                seam.broadcast(hello)
                delay(50)
                seam.incoming.first { it.isWelcome }
            }
        }
    """.trimIndent()

    /**
     * The lock arrives as a typed CONSTRUCTOR PROPERTY rather than an initialiser
     * (`JoinerResumeMachine`). Measured as a silent MISS of 17 whole lock regions before
     * `threadBoundTyped` went in — the failure direction an empty baseline cannot show you.
     */
    private val typedProperty = """
        internal class JoinerResumeMachine(
            private val seam: Seam,
            private val lock: ReentrantLock,
        ) {
            fun attempt() = lock.withLock {
                seam.broadcast(resume)
            }
        }
    """.trimIndent()

    /**
     * `NearbySeam`'s inversion: the atomicfu lock is ALIASED and the bare `withLock` is the `Mutex`.
     * A rule keyed on the method name gets this exactly backwards, so only the aliased call may fire.
     */
    private val aliased = """
        class NearbySeam(private val endpointPeersMutex: Mutex) {
            private val peersLock = reentrantLock()

            suspend fun send(payload: ByteArray) {
                endpointPeersMutex.withLock { link.send(payload) }
                peersLock.withReentrantLock { link.send(payload) }
            }
        }
    """.trimIndent()

    /** A JVM monitor is thread-bound too (`NsdBrowser`, `BridgeNwApi`). Must fire. */
    private val synchronized = """
        class NsdBrowser(private val lock: Any) {
            suspend fun drain() {
                synchronized(lock) {
                    queue.forEach { it.emit(pending) }
                }
            }
        }
    """.trimIndent()

    /**
     * `Quilter`'s wrapper (#4128): its body call is `section`, which no `with…Lock` pattern names, so
     * only the wrapper's type marks it thread-bound. A suspend call in the section must fire, and one
     * in a coroutine it creates to start after release must not. That holds because the file declares
     * `launchAfterRelease`, as `Quilter` does (#4165).
     */
    private val wrapper = """
        class Quilter(private val seam: Seam) {
            private val lock: ReplicatorLock<S> = ReplicatorLock(initial, snapshot, null)

            suspend fun bad() = lock.section {
                seam.broadcast(frame)
                launchAfterRelease { seam.sendTo(peer, frame) }
            }

            private fun launchAfterRelease(block: suspend () -> Unit): Job = TODO()
        }
    """.trimIndent()

    /**
     * `afterRelease` is deferred by RECEIVER (#4165): `ControlLock`'s body runs after release and must
     * be silent; the same name on a receiver this file does not declare as an after-release lock runs
     * under the lock and must fire, and so must a QUALIFIED `launchAfterRelease`. Both fired nowhere
     * while the mask matched the bare names.
     */
    private val afterReleaseReceiver = """
        class HeddleControlPlane(private val seam: Seam, private val other: Effects) {
            private val lock = ControlLock()

            fun apply() = lock.withLock {
                lock.afterRelease { seam.sendTo(peer, frame) }
                other.afterRelease { seam.broadcast(frame) }
                other.launchAfterRelease { delay(5) }
            }
        }
    """.trimIndent()

    /** A lock this file does not declare: judged by nobody, so it must be REPORTED, not skipped. */
    private val unresolvable = """
        class Downstream {
            suspend fun run() = borrowed.withLock { link.send(payload) }
        }
    """.trimIndent()

    /**
     * Throws with a legible diff when any arm's verdict is wrong; returns how many arms RAN, so the
     * stamp reports a number the code produced rather than one a comment claims.
     */
    fun verify(): Int {
        fun scan(source: String) = LockBodyScanner.violations(KotlinCodeScanner.stripNonCode(source))
        val failures = mutableListOf<String>()
        var arms = 0
        fun expect(arm: String, source: String, want: Int, wantCalls: List<String> = emptyList()) {
            arms++
            val got = scan(source)
            if (got.size != want || (wantCalls.isNotEmpty() && got.map { it.call }.sorted() != wantCalls.sorted())) {
                failures += "  $arm — expected $want violation(s)" +
                    (if (wantCalls.isEmpty()) "" else " $wantCalls") +
                    ", got ${got.size}: ${got.map { "${it.call}@${it.line}(${it.holder})" }}"
            }
        }
        expect(
            "defect (suspend calls genuinely under a reentrantLock)",
            defect,
            4,
            listOf("api.x(", ".send(", "drainSpool(", "delay("),
        )
        expect("fixed (snapshot under the lock, act outside it)", fixed, 0)
        expect("deferred (launch body, SAM constructor, api StateFlow read)", deferred, 0)
        expect("mutex (coroutine-bound: holding across suspension is its purpose)", mutex, 0)
        expect("typedProperty (lock as a constructor property)", typedProperty, 1, listOf(".broadcast("))
        expect("aliased (NearbySeam's inverted alias: only the atomicfu one fires)", aliased, 1, listOf(".send("))
        expect("synchronized (JVM monitor, inline forEach)", synchronized, 1, listOf(".emit("))
        expect("wrapper (ReplicatorLock's section; a send started after release)", wrapper, 1, listOf(".broadcast("))
        expect(
            "afterReleaseReceiver (ControlLock's afterRelease is deferred; another type's, and a qualified launchAfterRelease, are not)",
            afterReleaseReceiver,
            2,
            listOf(".broadcast(", "delay("),
        )
        expect(
            "roomLock (:kuilt-session's RoomLock is held and deferred as ControlLock is)",
            afterReleaseReceiver.replace("ControlLock()", "RoomLock()"),
            2,
            listOf(".broadcast(", "delay("),
        )
        // The same wrapper source again, through the task's own file pre-filter rather than straight
        // into the scanner: the arm above stays green when the pre-filter stops naming the wrapper,
        // which is the exact way `Quilter.kt` once fell out of the scan (#4128).
        arms++
        val throughFilter = if (LockBodyScanner.mayLock(wrapper)) scan(wrapper) else emptyList()
        if (throughFilter.map { it.call } != listOf(".broadcast(")) {
            failures += "  wrapper/pre-filter — the task's file pre-filter must let a file whose only lock is a " +
                "ReplicatorLock through to the scanner, expected [.broadcast(], got " +
                throughFilter.map { "${it.call}@${it.line}(${it.holder})" }
        }
        // The unresolved-receiver report is the guard's silent-miss detector, so it gets both arms too.
        arms++
        val unresolved = LockBodyScanner.unresolvedLockReceivers(KotlinCodeScanner.stripNonCode(unresolvable))
        if (unresolved.map { it.receiver } != listOf("borrowed")) {
            failures += "  unresolvable — expected the receiver `borrowed` to be REPORTED, got $unresolved"
        }
        arms++
        val resolved = LockBodyScanner.unresolvedLockReceivers(KotlinCodeScanner.stripNonCode(mutex))
        if (resolved.isNotEmpty()) {
            failures += "  mutex/unresolved — a declared `Mutex` receiver must NOT be reported, got $resolved"
        }
        if (failures.isNotEmpty()) {
            error(
                "forbidSuspendCallUnderLock's OWN POSITIVE CONTROL failed (#2480).\n" +
                    "The scanner no longer agrees with the shapes it exists to decide, so its verdict on " +
                    "the tree means nothing. That matters more here than on any sibling guard: the tree " +
                    "is CLEAN and the baseline is EMPTY, so a broken scanner and a healthy repo produce " +
                    "the identical green. Fix the scanner, or, if a fixture is genuinely wrong, fix the " +
                    "fixture and say in the PR why the new expectation is the correct one.\n" +
                    failures.joinToString("\n"),
            )
        }
        return arms
    }
}

// Guard: forbid a `suspend` call inside a THREAD-BOUND lock body. #2480.
//
// The rule, the rationale and every boundary it does and does not decide are on `LockBodyScanner`
// above; the positive control that keeps it from going green by absence is on `LockBodyControls`, and
// runs first on every execution.
//
// THE BASELINE IS A PER-FILE COUNT RATCHET, the shape `forbidTightRunTestTimeout` uses and for the
// same reason: a file allowlist exempts exactly the file that has already proved it attracts the
// shape. A count fails on an increase, so a file at its baseline is not a licence to add one more.
// It is EMPTY today, and that is a measured result rather than an aspiration — 419 thread-bound lock
// regions across 62 production files, none of them holding a suspend call. Keep it that way: the
// correct response to a red is to snapshot under the lock and act outside it, never to add an entry.
//
// It also fails on a baselined path that is no longer scanned at all — deleted, renamed, or moved out
// of a production source set — for the reason `verifyModuleTable` checks its own stale direction: an
// entry naming a file nobody has is a grandfathering claim about nothing, and no other check can
// catch it.
val forbidSuspendCallUnderLock by tasks.registering {
    group = "verification"
    description =
        "Fails when a suspend call runs inside a thread-bound lock body — snapshot under the lock, then act outside it (#2480)."
    // Both production layouts, for the reason the sibling guards give — one pattern expresses either,
    // and the KMP one silently drops `:kuilt-scale`, `:demo-cli` and `:examples`.
    val sources = kotlinSourcesIn(
        subprojects.map { it.projectDir.resolve("src") },
        listOf("*Main/**/*.kt", "main/**/*.kt"),
    )
    inputs.files(sources).withPropertyName("kotlinProductionSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stamp = layout.buildDirectory.file("verification/forbid-suspend-call-under-lock.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    // The baseline MUST stay a literal here. Per "Guard plumbing" above it is covered by the cache key
    // only because it is folded into the task-action implementation hash; moving it to
    // `gradle.properties` or a resource would silently drop it out and reintroduce the stale-green
    // class the stamps were made safe against. Derived by running with it EMPTY, never hand-written.
    val baseline = mapOf<String, Int>()
    doLast {
        val arms = LockBodyControls.verify()
        val found = sortedMapOf<String, List<LockBodyScanner.Violation>>()
        val unresolved = sortedMapOf<String, List<LockBodyScanner.Unresolved>>()
        val scanned = mutableSetOf<String>()
        var regions = 0
        sources.files.forEach { file ->
            val path = file.relativeTo(rootPath).invariantSeparatorsPath
            scanned += path
            val raw = file.readText()
            // The wrappers' names too: `Quilter`'s sections are `lock.section`, with no `withLock` in the file.
            if (!LockBodyScanner.mayLock(raw)) return@forEach
            val code = KotlinCodeScanner.stripNonCode(raw)
            regions++
            LockBodyScanner.violations(code).takeIf { it.isNotEmpty() }?.let { found[path] = it }
            LockBodyScanner.unresolvedLockReceivers(code).takeIf { it.isNotEmpty() }?.let { unresolved[path] = it }
        }
        if (unresolved.isNotEmpty()) {
            error(
                "forbidSuspendCallUnderLock cannot tell whether these locks are THREAD-bound (#2480).\n" +
                    "The receiver is not declared in the same file, so the scanner can see neither " +
                    "`reentrantLock()` nor `Mutex()` behind it — and a lock it cannot judge is its " +
                    "largest silent-miss mode, so it fails here rather than skipping quietly.\n" +
                    "  THE FIX IS ONE TYPE ANNOTATION on the declaration, which is also what makes the " +
                    "call site readable:\n" +
                    "      private val lock: ReentrantLock,   // thread-bound — this guard applies\n" +
                    "      private val lock: Mutex,           // coroutine-bound — it does not\n" +
                    unresolved.entries.joinToString("\n") { (path, hits) ->
                        "  $path\n" + hits.joinToString("\n") { "    :${it.line}  ${it.receiver}.${it.call}" }
                    },
            )
        }
        val stale = baseline.keys.filter { it !in scanned }.sorted()
        if (stale.isNotEmpty()) {
            error(
                "forbidSuspendCallUnderLock's baseline names production source that no longer exists " +
                    "(#2480). A grandfathering entry for a file nobody has is a claim about nothing — if " +
                    "the file was swept, renamed or moved, delete its entry in the same edit:\n  " +
                    stale.joinToString("\n  "),
            )
        }
        val regressions = found.filter { (path, hits) -> hits.size > (baseline[path] ?: 0) }
        if (regressions.isNotEmpty()) {
            val detail = regressions.entries.joinToString("\n") { (path, hits) ->
                val was = baseline[path]
                val from = if (was == null) "no baseline (this file is new to the ratchet)" else "baseline $was"
                "  $path — $from, now ${hits.size}\n" +
                    hits.joinToString("\n") { "    :${it.line}  ${it.call} under ${it.holder} taken at :${it.lockLine}" }
            }
            error(
                "A suspend call runs inside a THREAD-BOUND lock body (#2480).\n" +
                    "`reentrantLock()` must be unlocked by the thread that locked it. `withLock` is " +
                    "`inline` with a non-`crossinline` block, so a suspend call inside it COMPILES " +
                    "SILENTLY in a suspend function — and if it suspends, the coroutine resumes wherever " +
                    "the dispatcher puts it and a non-owner performs the unlock.\n" +
                    "  No test here can catch this. Every `:kuilt-nw` test runs on a " +
                    "`StandardTestDispatcher`, which resumes on the SAME thread, so the illegal unlock is " +
                    "structurally unreachable; only a real multi-threaded dispatcher reaches it, and only " +
                    "probabilistically (#2466).\n" +
                    "  THE FIX: SNAPSHOT UNDER THE LOCK, THEN ACT OUTSIDE IT. Take what you need out of " +
                    "the guarded state, release the lock, and do the suspending work on the snapshot:\n" +
                    "      val targets = lock.withLock { conns.values.toList() }   // snapshot\n" +
                    "      targets.forEach { it.send(frame) }                      // act, unlocked\n" +
                    "  `NwSeam` states exactly this rule in its own KDoc, and `NwLoom` shows the other " +
                    "legitimate shape: hand the work to `scope.launch { … }` from inside the lock, whose " +
                    "body is DISPATCHED and so never runs under it.\n" +
                    "  If the state must stay guarded across the suspension, the lock is the wrong " +
                    "primitive — a `kotlinx.coroutines.sync.Mutex` is coroutine-bound and may be held " +
                    "across a suspension point.\n" +
                    "  Do NOT add a baseline entry: it is empty by measurement, not by grandfathering.\n" +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${sources.files.size} production Kotlin sources scanned, $regions holding a lock; " +
                "${found.size} file(s) at or below baseline (${found.values.sumOf { it.size }} sites); " +
                "positive control agreed on all $arms arms\n",
        )
    }
}

// Locates a structured EVENT NAME inside a logging call and reports the LEVEL that call was made at,
// for `forbidDemotedFieldTrail` below (#2420). Same `object` rationale as the sibling scanners: it is
// invoked from inside `doLast`, where a script-level function reference would capture the
// unserializable `Build_gradle` instance.
//
// It needs the INVERSE stripping of every other scanner here. Its subject lives inside a STRING
// LITERAL (`log.info { "nw.seam.settled self=…" }`), which `KotlinCodeScanner.stripNonCode` blanks by
// design, and `KdocScanner` keeps only KDoc. So this one blanks COMMENTS and keeps strings — while
// still tracking string state, because a `//` inside a literal must not open a comment and a `"` inside
// a comment must not open a string. Blanking comments is not tidiness: the event names appear in
// PROSE all over this repo (KDoc on the very functions that log them, and the field-trail argument in
// `NwSeam`'s class doc), and every one of those would otherwise be attributed to whatever log call
// happened to precede it.
//
// OWNERSHIP is the nearest PRECEDING log call, with no extent computed. That is sound for the shape it
// reads — an event name is the first thing in its own log call's message — and its failure mode is a
// loud false positive (an event name written outside any log call is attributed to the previous one, or
// reported as `[not inside a logging call]` when there is no previous one) rather than a silent miss.
// Both spellings of the logger receiver in this tree are matched (`log` and `logger`); a third would
// read as "not inside a logging call", which fails rather than passing quietly.
object FieldTrailScanner {
    private val logCall = Regex("""(?<![A-Za-z0-9_])(?:log|logger)\s*\.\s*(trace|debug|info|warn|error)\s*[({]""")

    /** One occurrence of an event name: its 1-based line, and the level of the call it sits inside. */
    data class Sighting(val line: Int, val level: String?)

    /** Blank comments to nothing, preserving newlines (hence line numbers) and every string literal. */
    fun stripComments(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var blockDepth = 0
        var inStr = false
        var inRaw = false
        var inChar = false
        while (i < text.length) {
            val c = text[i]
            val next = if (i + 1 < text.length) text[i + 1] else ' '
            when {
                blockDepth > 0 -> when { // block comments nest, as they do in Kotlin
                    c == '/' && next == '*' -> { blockDepth++; i += 2 }
                    c == '*' && next == '/' -> { blockDepth--; i += 2 }
                    else -> { if (c == '\n') out.append('\n'); i++ }
                }
                inRaw ->
                    if (text.startsWith("\"\"\"", i)) { inRaw = false; out.append("\"\"\""); i += 3 } else { out.append(c); i++ }
                // An escape consumes its escapee, so `\"` cannot close the literal — but a `\` before a
                // newline still emits the newline, or every later line number shifts.
                inStr -> when {
                    c == '\\' -> { out.append(c); i++; if (i < text.length) { out.append(text[i]); i++ } }
                    c == '"' -> { inStr = false; out.append(c); i++ }
                    c == '\n' -> { inStr = false; out.append(c); i++ } // malformed; recover, don't run away
                    else -> { out.append(c); i++ }
                }
                inChar -> when {
                    c == '\\' -> { out.append(c); i++; if (i < text.length) { out.append(text[i]); i++ } }
                    c == '\'' || c == '\n' -> { inChar = false; out.append(c); i++ }
                    else -> { out.append(c); i++ }
                }
                c == '/' && next == '*' -> { blockDepth = 1; i += 2 }
                c == '/' && next == '/' -> while (i < text.length && text[i] != '\n') i++
                text.startsWith("\"\"\"", i) -> { inRaw = true; out.append("\"\"\""); i += 3 }
                c == '"' -> { inStr = true; out.append(c); i++ }
                c == '\'' -> { inChar = true; out.append(c); i++ }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /**
     * Every occurrence of [event] in already-comment-stripped [code], each with the level of the nearest
     * preceding logging call. The boundary check on both sides is what keeps `nw.seam.closed` from
     * matching `nw.seam.closed-state` and `nw.seam.closed.ignored` — three distinct events, two of which
     * are legitimately DEBUG.
     */
    fun sightings(code: String, event: String): List<Sighting> {
        fun tokenChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == '.' || c == '-'
        val starts = logCall.findAll(code).map { it.range.first to it.groupValues[1] }.toList()
        val out = mutableListOf<Sighting>()
        var idx = code.indexOf(event)
        while (idx >= 0) {
            val before = code.getOrNull(idx - 1)
            val after = code.getOrNull(idx + event.length)
            if ((before == null || !tokenChar(before)) && (after == null || !tokenChar(after))) {
                out += Sighting(
                    line = code.take(idx).count { it == '\n' } + 1,
                    level = starts.lastOrNull { it.first < idx }?.second,
                )
            }
            idx = code.indexOf(event, idx + 1)
        }
        return out
    }
}

// Guard: forbid a CURATED field-trail log line from being emitted below INFO — or from silently going
// away. #2420.
//
// WHAT THIS IS FOR. `:kuilt-nw`'s characteristic failure is SILENCE: a seam that has resolved a peer
// and cannot move a byte over it emits nothing for its whole lifetime, so a wedged device and an idle
// one produce identical logs. Diagnosing one therefore rests entirely on a handful of lines being
// PRESENT in a capture taken off a real phone — and DEBUG is not present there. Measured from a field
// store during the #2425 wedge: 664 INFO / 7 WARN / 1 ERROR and **zero** DEBUG records, in a store that
// had not wrapped (its oldest record was 36 days older than the session). So DEBUG was never CAPTURED,
// not evicted, and the level of these specific lines is the difference between a one-line read and a
// two-device forensic exercise. Two of them — `nw.seam.dedup.replace` / `dedup.keep` — were at DEBUG
// during that incident, which is why the deciding fact was unavailable.
//
// WHY A CURATED LIST AND NOT A HEURISTIC. This is the load-bearing design decision, and the honest
// answer is that no heuristic is available. "Every `nw.*` event must be INFO" is simply false: most of
// them are correctly DEBUG (`nw.seam.opened`, `nw.send`, `nw.api.state` on the quiet transitions), and
// promoting them would raise a device's noise floor enough to evict the very trail this protects — the
// store is bounded. Nor can the criterion be derived from the code, because it is a judgement about
// what a DIAGNOSTICIAN needs, made once per line. So the list IS the assertion: an entry means "a human
// decided this line has to survive to a field capture", and adding or removing one is an edit a
// reviewer sees. The alternative shape considered and rejected was a `// FIELD-TRAIL:` marker comment
// on each call site — cheaper to add, but it puts the claim where a mechanical level change tends to
// sweep past it, and it cannot detect the line being DELETED at all.
//
// WHAT IT CHECKS, per curated event:
//   1. every occurrence is at `info`, `warn` or `error` — the three levels a release device records;
//   2. every occurrence sits inside a logging call, so the level is knowable at all;
//   3. the event still EXISTS somewhere in production source. A rename or deletion fails, for the same
//      reason `verifyModuleTable` checks its own stale direction: the trail is a claim about what a
//      capture will contain, and an entry naming a line nobody emits is a lie that no other check
//      can catch.
// It deliberately does NOT check the CONTENT of a line — whether it carries identities rather than
// sizes is a human assertion, exactly like `verifySeamHarnessCoverage`'s row-to-harness mapping.
//
// ONE ATTRIBUTION EDGE worth knowing about, because it is invisible in a green: an event name that is
// not lexically inside its own logging call — `nw.seam.inbound-silent` is built into a string in
// `sweepInboundSilence` and logged by a `log.warn { line }` further down — is vouched for via the
// NEAREST PRECEDING log call, which happens to be that `log.warn`. The verdict is correct today, but a
// function reorder could silently retarget it to some other call. What actually pins that line's level
// is a test asserting `Level.WARN` on the emitted event (`NwSeamWedgeDiagnosticsTest`), not this guard;
// the guard's contribution there is the staleness check. Keeping the trail's lines lexically inside
// their own `log.*` call is the cheap way to stay clear of this.
//
// The LEVEL SPLIT among the curated lines is a design decision this guard preserves but cannot verify:
// ERROR for a contract violation (`nw.seam.registry.orphan` — a state `NwSeam`'s own model forbids),
// WARN for a condition (`nw.seam.inbound-silent` — a quiet link may be a wedge or an idle app). All
// three levels satisfy the guard; flattening them would pass here and lose the distinction, so it is
// stated in the code that emits them, not enforced here.
//
// SCOPE: production `*Main/**/*.kt` across every module, the same source set as the sibling guards —
// which notably INCLUDES `appleMain`, which no static analysis in this repo ever reached (detekt's
// apple tasks were parse-only, #2039; detekt itself is gone as of #2540). `:spike`, `build-logic/`
// and `*.kts` are unscanned, as with every sibling.
val forbidDemotedFieldTrail by tasks.registering {
    group = "verification"
    description = "Fails if a curated field-trail log line is emitted below INFO, or has gone missing (#2420)."
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") }, "*Main/**/*.kt")
    inputs.files(sources).withPropertyName("productionSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict is a
    // pure function of the scanned file contents and of the curated list, and the list is a literal here
    // precisely so it is folded into the task-action implementation hash — externalising it would drop it
    // out of the cache key and reintroduce the stale-green class.
    val stamp = layout.buildDirectory.file("verification/forbid-demoted-field-trail.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    // THE TRAIL a stuck `:kuilt-nw` formation is diagnosed from. Grouped by the question each answers.
    // Adding a line here is a promise that a field capture will carry it; removing one is a decision that
    // nobody needs it. Both belong in a diff.
    val fieldTrail = setOf(
        // Who did this device see, and what did it decide to do about it?
        "nw.loom.discovered",
        "nw.loom.self-skip",
        "nw.loom.name-collision",
        "nw.loom.redial-parked",
        "nw.loom.redial-resumed",
        "nw.loom.weave-timeout",
        // The campaign's own health line (#2420): a redialer that has reached the back-off ceiling without
        // ever connecting. Bounded to ONE line per campaign, so it belongs here rather than being left to
        // `nw.loom.redial-failed` — which stays at DEBUG precisely because it can fire every 250 ms, and
        // which is therefore absent from every field capture. Without this the trail can distinguish
        // "parked, dialling nothing" from nothing at all, but not "dialling hard and getting nowhere".
        "nw.loom.redial-ceiling",
        // The periodic STATE dump (#2420) — the one entry here that is not an event. Everything else on this
        // trail says what HAPPENED; a formation that is stuck emits no events at all, which is the whole
        // failure mode, so the dump is the only line a reader who arrives late is guaranteed to find. It
        // carries the settled set with provenance, every armed redialer's back-off and parked flag, the live
        // links, and the path — i.e. it is a superset of what several of the event lines above would have
        // said, minutes after they scrolled out of a bounded store.
        "nw.loom.formation-stuck",
        // What this device is ACTUALLY advertising (#2420). The `… (2)` mDNS conflict rename is delivered
        // only to the device it happens to, and nothing was listening for it — in the 2026-08-15 session it
        // was recoverable only from the OTHER phone's capture, 6 s after the dial it invalidated.
        "nw.api.advertised-name",
        // Which link resolved to whom — and, when a peer was double-dialled, which link SURVIVED. The two
        // `dedup` lines each report the direction that end kept, so two devices' captures can be compared
        // directly. In #2425 that comparison had to be reconstructed from both phones' Apple unified logs
        // instead, because these lines were at DEBUG and so were absent from the kuilt capture entirely.
        "nw.seam.resolved.first",
        "nw.seam.dedup.replace",
        "nw.seam.dedup.keep",
        "nw.seam.self-connection",
        "nw.seam.dialled-mismatch",
        "nw.seam.settled",
        // Did the link then die, and did this seam agree that it had?
        "nw.seam.closed",
        "nw.seam.closed-state",
        "nw.seam.removeByConn",
        "nw.seam.grace.expired",
        "nw.seam.viability.lost",
        "nw.seam.viability.recovered",
        "nw.seam.corrupt-inbound",
        "nw.seam.TORN",
        // Why a link was REFUSED, once the frame body became self-describing (#2425). Added with the
        // wire flag day, because a version break presents as exactly the silence this trail exists to
        // diagnose: two peers discover each other, dial, and never form a session, and without these
        // lines the capture shows a formation that simply never happens. `version-mismatch` is the one a
        // reader wants first — it is not corruption or hostility but a peer on the other side of the flag
        // day, and it names both versions. The other four are protocol violations by the remote.
        "nw.seam.wire.version-mismatch",
        "nw.seam.wire.unknown-type",
        "nw.seam.wire.truncated",
        "nw.seam.wire.hello-on-resolved",
        "nw.seam.wire.data-before-hello",
        // The #2420 wedge diagnostics — one contract violation and two conditions.
        "nw.seam.registry.orphan",
        "nw.seam.inbound-silent",
        "nw.seam.publish-swap",
        // The graceful displacement drain (#2425). `drain-end` is the mechanism's own receipt — `drained=`
        // says the drain carried something rather than merely ran, and `via=` says which of its three
        // terminators fired, which is the difference between "the goodbye works" and "the zombie backstop
        // is carrying every formation". Its ABSENCE from a capture is the report too: a drain that never
        // ended is the one shape this mechanism can fail in, and it looks like silence from every other
        // angle. `hold-overflow` is the ordering hold admitting it gave up on send order for a peer;
        // `goodbye-unmatched` is the two ends' dedups running out of step, which is the only thing that
        // would explain them disagreeing about which link survived.
        "nw.seam.drain-end",
        "nw.seam.drain.hold-overflow",
        "nw.seam.drain.goodbye-unmatched",
        "nw.seam.drain.goodbye-refused",
        // A peer dropped because it stopped reading, and for how long it is refused (#4368). Without it a capture
        // shows a peer that left, and redials that come to nothing.
        "nw.seam.stalled",
        // A replaced link cut off for holding back the new one, whose peer stays (#4368). It explains a link that
        // closed part-way through a frame with no stall and no error.
        "nw.seam.drain.overdue",
        // The transport's own account, which is the only place a browse result or a path change appears.
        "nw.api.browse-result",
        "nw.path.update",
        // A frame that went nowhere (#2455). Both were at DEBUG, which is the whole reason "no send error
        // in the log" was evidence of NOTHING on this fabric during the #2425 analysis: 182 bytes were
        // written onto a destroyed connection and the capture recorded neither line. They are pinned here
        // rather than left to the throw and the escalation alone, because those two reach a CALLER and a
        // teardown path — not a capture. This is what the fix itself now rests on for field diagnosis.
        "nw.send.no-connection",
        "nw.send.failed",
    )
    doLast {
        val captured = setOf("info", "warn", "error") // what a release device's store actually retains
        val demoted = mutableListOf<String>()
        val unlogged = mutableListOf<String>()
        val seen = mutableMapOf<String, Int>()
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            if (fieldTrail.none { it in raw }) return@forEach
            val code = FieldTrailScanner.stripComments(raw)
            val path = file.relativeTo(rootPath).invariantSeparatorsPath
            for (event in fieldTrail) {
                for (sighting in FieldTrailScanner.sightings(code, event)) {
                    seen[event] = (seen[event] ?: 0) + 1
                    val where = "$path:${sighting.line}  $event"
                    when {
                        sighting.level == null -> unlogged += "$where  [not inside a logging call]"
                        sighting.level !in captured -> demoted += "$where  [log.${sighting.level}]"
                    }
                }
            }
        }
        val missing = fieldTrail.filter { it !in seen }.sorted()
        if (demoted.isNotEmpty() || unlogged.isNotEmpty() || missing.isNotEmpty()) {
            val detail = buildString {
                if (demoted.isNotEmpty()) {
                    append("\n  BELOW INFO — a release device records nothing of these:\n  ")
                    append(demoted.joinToString("\n  "))
                }
                if (unlogged.isNotEmpty()) {
                    append("\n\n  NOT IN A LOGGING CALL — the guard cannot vouch for a level it cannot see. ")
                    append("If this is prose, it belongs in a comment (which is stripped); if it is a log ")
                    append("line on a receiver other than `log`/`logger`, rename the receiver:\n  ")
                    append(unlogged.joinToString("\n  "))
                }
                if (missing.isNotEmpty()) {
                    append("\n\n  NO LONGER EMITTED ANYWHERE — renamed or deleted:\n  ")
                    append(missing.joinToString("\n  "))
                    append("\n  A curated entry naming a line nobody emits is a lie about what a capture ")
                    append("will contain. Update the event name here in the same commit that renames it, ")
                    append("or delete the entry if the line is genuinely gone — and then say so in the ")
                    append("issue, because something that was on the trail no longer is.")
                }
            }
            error(
                "A curated FIELD-TRAIL log line is not reachable in a field capture (#2420).\n" +
                    "These lines are the diagnosis of a stuck `:kuilt-nw` formation, whose failure mode is " +
                    "SILENCE — a wedged device and an idle one otherwise produce identical logs. DEBUG does " +
                    "NOT reach a release device's store: a capture taken during the #2425 wedge held 664 " +
                    "INFO / 7 WARN / 1 ERROR and ZERO debug records, in a store that had not wrapped. So a " +
                    "line demoted to `log.debug` is not quieter, it is ABSENT.\n" +
                    "  THE FIX IS THE LEVEL, NOT THE LIST. Restore the call to `log.info` (or `warn`/`error` " +
                    "if it reports a condition or a contract violation). Do NOT drop the entry from " +
                    "`fieldTrail` in `build.gradle.kts` to get past this — that is the edit this guard " +
                    "exists to make visible, and it is the one that costs a two-device forensic exercise " +
                    "the next time a pair of phones 30 cm apart will not form a session.\n" +
                    "  If the line genuinely no longer belongs on the trail, removing its entry is a " +
                    "reviewable decision — make it deliberately, in its own commit, with the reason." +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${fieldTrail.size} curated field-trail event(s), " +
                "${seen.values.sum()} emission site(s), all at INFO or above\n",
        )
    }
}

// Locates the not-null assertion operator `!!` in Kotlin CODE, for
// `forbidNotNullAssertionInUnresolvedSource` below (#2039). Same `object` rationale as the sibling
// scanners: the caller invokes it from inside `doLast`, where a script-level function reference
// would capture the unserializable `Build_gradle` instance.
//
// It expects text already put through `KotlinCodeScanner.stripNonCode`, and that dependency is what
// keeps a `!!` written in PROSE from being reported as code. Writing `!!` in prose is an established
// habit here, not a hypothetical — `Assertions.kt`, `MappedBolt.kt`, `CardState.kt`,
// `EntitlementLedger.kt`, `MetricTapClient.kt`, `ServerClusterReconnect.kt` and `MultiNodeRaftSim.kt`
// all do it, several of them in a KDoc or comment saying *never write `!!`*, and a naive grep reports
// every one. Be precise about what that shows: all of those sit in `commonMain`, i.e. OUTSIDE this
// guard's scope, so none of them is a live receipt — the first one written in an apple or wasm file
// would be, as a false red on somebody's unrelated PR. `selfTestFailures()` is what keeps that from
// being how the dependency gets discovered. The stripper also RE-ENTERS code mode inside a
// string-template hole, so `"len=${value!!}"` is a real violation and is still reported.
//
// `selfTestFailures()` pins both directions on every execution of the guard, rather than in a
// review comment. `KotlinCodeScanner`'s own note asks whoever edits it to "re-verify BOTH
// directions with a mutation receipt on EVERY guard that calls it" — only one of those directions
// is loud, so this turns that standing obligation into a mechanism: weaken the stripper and this
// guard names the shape that broke, at the cost of a few microseconds per build.
object NotNullAssertionScanner {
    /** 1-based line numbers of every `!!` in already-stripped Kotlin code. */
    fun violations(code: String): List<Int> {
        val hits = ArrayList<Int>()
        var line = 1
        var i = 0
        while (i < code.length) {
            val c = code[i]
            when {
                c == '\n' -> { line++; i++ }
                // Non-overlapping, so `!!!` is one assertion plus a stray negation rather than two.
                c == '!' && i + 1 < code.length && code[i + 1] == '!' -> { hits += line; i += 2 }
                else -> i++
            }
        }
        return hits
    }

    // name → (source, expected line numbers). Written with escapes rather than raw strings so the
    // fixture can contain a raw-string case without fighting its own delimiters.
    private val cases: List<Triple<String, String, List<Int>>> = listOf(
        Triple("a bare assertion", "val n = value!!.length\n", listOf(1)),
        Triple("two on one line", "val n = a!!.b!!.c\n", listOf(1, 1)),
        Triple("a string literal", "val s = \"never write !! here\"\n", emptyList()),
        Triple("a line comment", "// never write !! here\nval n = 1\n", emptyList()),
        Triple("a block comment", "/* never write !! here */\nval n = 1\n", emptyList()),
        Triple("a nested block comment", "/* /* !! */ !! */\nval n = 1\n", emptyList()),
        Triple("KDoc", "/**\n * Never reach for `!!` here.\n */\nval n = 1\n", emptyList()),
        Triple("a raw string", "val s = \"\"\"\nnot !! code\n\"\"\"\n", emptyList()),
        Triple("a char literal", "val c = '!'\nval d = !flag\n", emptyList()),
        // The two template directions. A hole is CODE — an assertion there is real and must fire;
        // the literal text around it is not, and must not.
        Triple("a string-template hole", "val s = \"len=\${value!!.length}\"\n", listOf(1)),
        Triple("literal text beside a hole", "val s = \"\${a}!! literal\"\n", emptyList()),
        // Line numbers must survive stripping, or every report points at the wrong place.
        Triple("line numbers survive", "// !!\n\n/* !!\n !! */\nval n = value!!\n", listOf(5)),
    )

    fun selfTestFailures(): List<String> = cases.mapNotNull { (name, source, expected) ->
        val actual = violations(KotlinCodeScanner.stripNonCode(source))
        if (actual == expected) null else "$name — expected line(s) $expected, got $actual"
    }
}

// Guard: forbid `!!` anywhere under a module's `src/` (#2039, widened by #2471, sole mechanism
// since #2540).
//
// THIS IS THE ONLY THING IN THE REPO THAT SEES A `!!`. detekt was dropped in #2540, so there is no
// linter here at all — but do not read that as "the guard got promoted to fill a hole". It had
// already been widened to the whole repo in #2471, on evidence that the thing it was deferring to
// was not doing the work. Dropping detekt removed a bonus, not a floor. The history below is kept
// deliberately, in the past tense, because the obvious reaction to "no linter" is to propose one,
// and this is the measurement that says what such a proposal would actually have to beat.
//
// WHAT DETEKT COVERED, MEASURED (#2039, #2471). `config/detekt/detekt.yml` enabled four rules —
// `UnsafeCallOnNullableType`, `UnnecessaryNotNullOperator`, `MapGetWithNotNullAssertionOperator`,
// `CastNullableToNonNullableType` — every one of which needs TYPE RESOLUTION, and detekt resolved
// types only against a JVM classpath. A task for a wasm or native source set therefore parsed the
// files and fired nothing: an `internal fun probe(v: String?): Int = v!!.length` appended to
// `demo/web/src/wasmJsMain` left `:demo-web:detektWasmJsMain --rerun-tasks` at "0 number of total
// code smells, BUILD SUCCESSFUL", while the same line failed `:demo-shared:detektJvmMain`
// immediately. `:spike` (#1863) never had the plugin at all. So `appleMain`, `iosMain`,
// `macosMain`, `wasmJsMain` and their test siblings — all of the non-JVM platform code — were a
// green that meant "nobody looked", which a reader cannot tell from "clean".
//
// AND ON THE JVM SIDE IT WAS MOSTLY NOT WORKING EITHER, which is the part worth keeping. detekt
// 1.23.8 pinned `kotlin-compiler-embeddable:{strictly 2.0.21}` and refused to run against any
// other. That frontend's metadata READ CEILING was `[2,1,0]` — measured, not inferred: reflecting
// on `kotlin-compiler-embeddable-2.0.21.jar`, `JvmMetadataVersion.INSTANCE` is `[2,0,0]` and
// `INSTANCE_NEXT` is `[2,1,0]`, and non-strict binaries (this repo's are: the 0x8 bit of `xi` is
// clear) are checked against INSTANCE_NEXT. It accepted `[2,0,0]`/`[2,1,0]` and rejected
// `[2,2,0]`/`[2,3,0]`/`[2,4,0]`. Every Kotlin binary on the analysis classpath was past the
// ceiling — `[2,4,0]` for kotlin-stdlib-2.4.10, `kuilt-core-jvm.jar` and a module's own
// `build/classes` output, `[2,2,0]` for kotlinx-coroutines-1.11.0, each tracking the compiler that
// built it rather than this repo's. (Do not reach for `[1,9,0]` here: that is what a 2.0.21
// compiler WRITES, which is a different axis from what it READS.)
// Metadata a frontend cannot read is not an error, it is SILENCE — so type resolution saw only
// compiler BUILT-INS, JAVA/JDK classes, and declarations in the source files being analysed.
// kotlin-stdlib, kotlinx-coroutines and every sibling kuilt module were invisible, and a `!!` whose
// base expression's type came off the classpath got an error type, was not `isNullable()`, and was
// skipped without a word. Two lines in `kuilt-gossip/src/commonMain`, same file, same task:
//
//     val m: MutableMap<Long, String> = mutableMapOf()   // type DECLARED -> a built-in
//     m.remove(k)!!                                      // -> REPORTED
//     val m = mutableMapOf<Long, String>()               // type INFERRED from stdlib
//     m.remove(k)!!                                      // -> SILENT
//
// The live receipt is the one #2471 was filed on: `GossipDedup.forceForwardPastGap`'s
// `state.pending.remove(lowest)!!` sat in shipped `commonMain` production code with
// `UnsafeCallOnNullableType: active: true` and `detektAll` green.
//
// WHAT #2540 ACTUALLY COST, stated rather than waved away. Not nothing, and not the four rules
// either: it cost the BUILT-IN- AND JAVA-TYPED SUBSET of `UnnecessaryNotNullOperator` and
// `CastNullableToNonNullableType`, the two rules with no lexical substitute. That subset was real —
// four `@Suppress("CastNullableToNonNullableType")` annotations existed in the tree, every one of
// them on an SLF4J receiver, i.e. a Java type, which is exactly the sliver the frontend could still
// resolve. It was accepted deliberately (#2540) rather than replaced with a lexical approximation:
// `MapGetWithNotNullAssertionOperator` is a strict subset of `!!` and so is still covered here, and
// the two orphans fire on shapes a token scan cannot name without inventing false positives.
// Re-adopting a linter to recover them is a live option, not a foreclosed one — detekt 2.x exists
// under group `dev.detekt` and `2.0.0-alpha.6` pins `kotlin-compiler {strictly 2.4.10}`, this
// repo's exact Kotlin, ceiling `[2,5,0]`, type resolution fully restored. What such a proposal has
// to beat is everything above: an alpha in a required gate, and 2.0's KMP run-time regression
// (detekt/detekt#8882 — an ~80k-LOC monorepo went ~1 min to ~24 min because it compiles every
// Android variant), against a recovered surface of two rules on built-in and Java types only.
//
// WHAT IT IS AND IS NOT. It is a LEXICAL guard on one operator, and the limits are inherent, not
// oversights — say them out loud rather than let the next reader find them:
//   * It cannot see through a TYPEALIAS or a HELPER. `fun <T> T?.orDie(): T = this ?: error("…")`
//     is invisible to it, and so is any `!!` that has been moved behind a function. So is
//     `checkNotNull`-shaped code that is actually wrong. It buys the OBVIOUS case, not the class.
//   * It is a TOKEN match, not a semantic one. It knows nothing about nullability, so it cannot
//     distinguish a genuinely unsafe `!!` from one a human has proved safe — and it cannot fire on
//     the two orphaned rules at all (`UnnecessaryNotNullOperator` and
//     `CastNullableToNonNullableType` both need types; `MapGetWithNotNullAssertionOperator` is a
//     strict subset of `!!` and so is covered incidentally).
//   * A doubled unary negation (`if (!!flag)`) reads as an assertion here. No attempt is made to
//     tell the two apart, and the shape is worth a second look anyway.
// Its value is exactly this: in source sets that get NOTHING else — which since #2540 is all of
// them — the one rule that matters most costs something to break.
//
// HOW SCOPE IS DERIVED, and why it is not a list of source-set names. An include-list of
// `appleMain`/`wasmJsMain`/… is exactly the blind spot it is trying to close: the source set that
// needs adding to it is by definition the one nobody thought of, and a `linuxX64Main` or a
// `watchosMain` would land uncovered and silent. So the scope is EMPIRICAL and now maximal —
// every `**/*.kt` under a module's `src/`, minus only the #1960 carve-out below. A new target, a
// new module and a new source set are all in scope on arrival, with nothing to remember.
//
// Before #2471 this subtracted the `source` of a named list of type-resolved detekt tasks, and that
// list was the one thing here that could rot — a name that stopped resolving would silently widen
// the guard. Deleting the subtraction deleted that failure mode with it, two releases before #2540
// deleted the tasks themselves: there is no longer any task name, in this file or any other, that
// this guard's scope depends on.
//
// WHAT IS DELIBERATELY OUT OF SCOPE: `commonTest`, `commonSamples` and the `jvmAndAndroidTest`
// intermediate, carved back out by name because they are #1960's gap. The reason is now purely one
// of SIZE, and that is worth saying plainly since #2471 removed the reason it used to have. It used
// to be that their fix — folding them into `detektJvmTest` — would buy all four real rules, so a
// lexical ban would trade a fixable gap for a permanent approximation. #2471 measured what that
// fold actually bought and the answer was "the built-in-typed subset", not the four rules; #2540
// then removed the fold as an option entirely. What still holds is the arithmetic: by raw grep they
// are 424 lines across 83 files against this guard's whole remaining population of 15 — a baseline
// that size is indistinguishable from no guard. So they stay out until somebody sweeps them, and
// #1960 is where that is tracked.
// The carve-out checks its own stale direction: an entry matching nothing left in scope fails,
// so closing #1960 red-lights the entry that has become a lie instead of leaving it as decoration.
//
// `spike/src` is added by PATH, not through `subprojects`. `:spike` is a subproject only under
// `-PincludeSpike`, which CI does not pass, so a scope derived from the module set would cover it
// on nobody's build. Its `appleMain` is the module #1863 tracks and it is in scope on every build.
//
// THE BASELINE IS A PER-FILE COUNT RATCHET, for `forbidTightRunTestTimeout`'s reason and not a
// weaker one: under a file ALLOWLIST the file with the most `!!` — the one whose local convention
// is teaching the next contributor — is the one that becomes exempt. A count only ever moves down.
// Sweep a file all-or-none and delete its entry. It does NOT auto-tighten: sweeping a file without
// deleting its entry leaves the baseline loose for that path until someone notices, and failing on
// a DECREASE would red-light the branch doing the sweeping. What IS checked is the entry that has
// stopped meaning anything — a key naming a file no longer in scope fails, so a deleted or renamed
// path cannot sit there grandfathering whatever lands on it next.
// The #1960 tier — see the carve-out paragraph above.
val commonTierSourceSets = listOf("commonTest", "commonSamples", "jvmAndAndroidTest")

// Every Kotlin source under a module's `src/`, and the subset this guard scans (the same set minus
// the #1960 tier). Filled in `projectsEvaluated` so a module registered late is still covered.
val allKotlinSources = objects.fileCollection()
val notNullAssertionScannedSources = objects.fileCollection()

gradle.projectsEvaluated {
    // `spike/src` by path — see the note above; `files()` de-duplicates it under `-PincludeSpike`.
    val roots = rootProject.subprojects.map { it.projectDir.resolve("src") } + rootDir.resolve("spike/src")
    val everything = kotlinSourcesIn(roots)
    allKotlinSources.from(everything)
    // A local copy, not the script-level `val`: a lambda that closed over the property directly
    // would capture the `Build_gradle` instance, which the configuration cache cannot serialize.
    val carveOut = commonTierSourceSets
    notNullAssertionScannedSources.from(
        everything.filter { file ->
            carveOut.none { "/src/$it/" in file.invariantSeparatorsPath }
        },
    )
}

val forbidNotNullAssertionInUnresolvedSource by tasks.registering {
    group = "verification"
    description = "Fails on a `!!` anywhere under a module's `src/` except the #1960 carve-out — the repo's only check on the operator since detekt was dropped (#2039, #2471, #2540)."
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a function of file PATHS (the baseline keys, and the carve-out's staleness check) and file
    // CONTENTS, both captured by a RELATIVE fingerprint. The declared set is the UNFILTERED one, so
    // a file entering or leaving the carve-out invalidates the cached success too.
    inputs.files(allKotlinSources).withPropertyName("allKotlinSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stamp = layout.buildDirectory.file("verification/forbid-notnull-assertion-in-unresolved-source.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    val scanned = notNullAssertionScannedSources
    val everything = allKotlinSources
    val carveOut = commonTierSourceSets
    // The baseline MUST stay a literal here. Per "Guard plumbing" above it is covered by the cache
    // key only because it is folded into the task-action implementation hash; moving it to
    // `gradle.properties` or a resource would silently drop it out and reintroduce the stale-green
    // class the stamps were made safe against. Entries are paths relative to the root, violation
    // counts as of the PR that added them. Regenerate after a sweep with this scanner, not by hand.
    //
    // All three are what remains of #2039's original population — apple/wasm/:spike, which no
    // static analysis in this repo ever reached. (Two more, `kuilt-store`'s
    // `NSFileManagerDurableStoreTest` and
    // `IndexedDbDurableStoreTest`, were swept to zero by #2500 and are deleted here: both files are
    // still scanned, so the `dangling` check below could not see them, and a decrease is tolerated
    // — they were entries that had stopped grandfathering anything. Deleting them makes this map
    // reconcile with the stamp's file/site counts.)
    //
    // #2471's widening added six more entries — 11 sites detekt had never reported, all in
    // test/example sources — grandfathered to keep that PR a lint fix rather than a cross-module
    // refactor. #2530 swept all six to zero and deleted them: `assertNotNull` where the value was
    // asserted anyway, `CoroutineContext.job` where the key is present by construction, `minBy`
    // where a `groupBy` group cannot be empty, and a `?.let` where a `mapNotNull` lambda was
    // building a pair it then filtered on. Each says the same thing and fails with a diagnostic
    // instead of an NPE. Nothing is left to burn down here outside the apple/`:spike` tier.
    val baseline = mapOf(
        "kuilt-nw/src/appleMain/kotlin/us/tractat/kuilt/nw/RealNwApi.kt" to 1,
        "kuilt-nw/src/appleTest/kotlin/us/tractat/kuilt/nw/NwHalfCloseProbeTest.kt" to 2,
        "spike/src/appleMain/kotlin/spike/nw/SpikeNw.kt" to 1,
    )
    doLast {
        val selfTest = NotNullAssertionScanner.selfTestFailures()
        if (selfTest.isNotEmpty()) {
            error(
                "The `!!` scanner does not agree with its own fixture, so this guard's verdict — in " +
                    "EITHER direction — means nothing. Almost always the cause is an edit to " +
                    "`KotlinCodeScanner.stripNonCode`, which every one of these cases depends on:\n  " +
                    selfTest.joinToString("\n  "),
            )
        }
        val allPaths = everything.files.map { it.invariantSeparatorsPath }
        val staleCarveOut = carveOut.filter { name -> allPaths.none { "/src/$name/" in it } }
        if (staleCarveOut.isNotEmpty()) {
            error(
                "`commonTierSourceSets` carves ${staleCarveOut.joinToString(", ")} out of this guard " +
                    "because #1960 leaves it unswept, and no such source set exists any more — it has " +
                    "been renamed or removed, so the entry is now a claim about source that is not " +
                    "there and would silently exempt whatever next lands on that name.\n" +
                    "  THE FIX is to delete the entry, then re-run and burn down whatever it was hiding.",
            )
        }
        val found = sortedMapOf<String, List<Int>>()
        val bySourceSet = sortedMapOf<String, Int>()
        scanned.files.forEach { file ->
            val path = file.relativeTo(rootPath).invariantSeparatorsPath
            bySourceSet.merge(path.substringAfter("/src/").substringBefore('/'), 1, Int::plus)
            val raw = file.readText()
            if ("!!" !in raw) return@forEach
            val hits = NotNullAssertionScanner.violations(KotlinCodeScanner.stripNonCode(raw))
            if (hits.isNotEmpty()) found[path] = hits
        }
        // The baseline's own stale direction — a DANGLING key, i.e. a path that is no longer in
        // scope at all (deleted, renamed, or moved into the carve-out). That entry has stopped
        // grandfathering anything and become a claim about a file that is not there, which is the
        // shape the carve-out's own staleness check refuses too.
        // A mere DECREASE is deliberately tolerated, for `forbidTightRunTestTimeout`'s reason: a
        // half-swept file would otherwise red-light the branch doing the sweeping.
        val dangling = baseline.keys.filterNot { key ->
            scanned.files.any { it.relativeTo(rootPath).invariantSeparatorsPath == key }
        }
        if (dangling.isNotEmpty()) {
            error(
                "The baseline grandfathers file(s) this guard no longer scans:\n    " +
                    dangling.sorted().joinToString("\n    ") +
                    "\n  Deleted, renamed, or moved into the #1960 carve-out — either way the entry is " +
                    "a claim about a file that is not there, and it " +
                    "would silently grandfather a NEW file that later lands on the same path.\n" +
                    "  THE FIX is to delete the entry (or re-key it to the new path with the count this " +
                    "scanner reports).",
            )
        }
        val regressions = found.filter { (path, hits) -> hits.size > (baseline[path] ?: 0) }
        if (regressions.isNotEmpty()) {
            val detail = regressions.entries.joinToString("\n") { (path, hits) ->
                val was = baseline[path]
                val from = if (was == null) "no baseline (this file is new to the ratchet)" else "baseline $was"
                "  $path — $from, now ${hits.size}\n    line(s): ${hits.joinToString(", ")}"
            }
            error(
                "A `!!` was written (#2039, #2471, #2540).\n" +
                    "This guard is the ONLY thing in the repo that sees the operator: detekt was " +
                    "dropped in #2540, and before that its four nullability rules fired NOTHING on " +
                    "apple/native/wasm/`:spike` (it resolved types only against a JVM classpath) and " +
                    "only on the built-in- and Java-typed subset everywhere else (its Kotlin 2.0.21 " +
                    "frontend could not read this repo's `mv=[2,4,0]` metadata, so anything typed from " +
                    "kotlin-stdlib, coroutines or a sibling module was invisible). Nothing else will " +
                    "catch this.\n" +
                    "  THE FIX is to remove the assertion, not to suppress it — there is no hatch:\n" +
                    "      requireNotNull(x) { \"…\" } / checkNotNull(x) { \"…\" }   // fail fast, with a diagnostic\n" +
                    "      x ?: error(\"…\")                                       // same, at an expression\n" +
                    "      x?.let { … } / x ?: default                           // when absence is legal\n" +
                    "  This is a per-file COUNT ratchet: a file already over baseline is not an excuse to " +
                    "add one more. Do NOT raise the baseline in `build.gradle.kts` — sweep the file " +
                    "(all-or-none, so the next contributor copies the shape rather than a neighbour) and " +
                    "delete its entry.\n" + detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${scanned.files.size} Kotlin source(s) scanned for `!!` " +
                "(${bySourceSet.entries.joinToString(", ") { "${it.key} ${it.value}" }}), " +
                "${found.size} file(s) at or below baseline (${found.values.sumOf { it.size }} sites)\n",
        )
    }
}

// Guard: notice when Android Lint's bundled Kotlin frontend catches up with the project's Kotlin
// (#2595). The #2471 shape, one layer over — and this time the blind tool sits inside `ci-required`.
//
// WHAT IS ACTUALLY TRUE, measured rather than assumed, because this issue's first attribution was
// wrong. The Kotlin COMPILE is fine: `compileDebugUnitTestKotlinAndroid --rerun-tasks` emits zero
// of the metadata diagnostics, and four `androidUnitTest` arms that would go silent if metadata
// were invisible — two of them resolving `:kuilt-core` members — are all RED. Attributing all 60
// diagnostics from a `:kuilt-nearby:build --no-build-cache` to their emitting task puts 100% under
// `lintAnalyzeDebug` / `lintAnalyzeDebugUnitTest` / `lintAnalyzeDebugAndroidTest`.
//
// ANDROID LINT IS BLIND TO EVERY KOTLIN *LIBRARY* SYMBOL. Lint 31.13.2 (AGP 8.13.2) bundles
// `com.android.tools.external.com-intellij:kotlin-compiler:31.13.2`, whose `META-INF/compiler.version`
// reads `2.2.20-Beta1-for-lint` — so `JvmMetadataVersion.INSTANCE` is `[2,2,0]` and the read ceiling
// is `[2,3,0]`. Everything on its analysis classpath is past it: kotlin-stdlib/kotlin-test 2.4.10,
// play-services-nearby, and every sibling `us.tractat.kuilt_*.kotlin_module`, all `[2,4,0]`.
// Metadata a frontend cannot read is SILENCE, not an error, so lint prints "No issues found" either
// way. Positive controls both directions, which is what makes this a verdict rather than a
// suspicion: four Java/Android-keyed lint arms FIRE, the two kotlin-stdlib arms are SILENT, and
// forcing `kotlin-stdlib:2.2.20` onto `:kuilt-nearby` alone — byte-identical source, same lint —
// makes both silent arms FIRE. Causation, not correlation.
//
// BLAST RADIUS: `lint` sits in `check` → `build` → `ci-required`, with AGP's default
// `abortOnError = true`, across every `kuilt.kmp-library` module × 3 analyze tasks. Silently
// unenforced is every lint check keyed on a Kotlin LIBRARY symbol — stdlib, coroutines,
// serialization, Ktor, and every sibling kuilt module. Still live: everything keyed on
// Java/JDK/Android APIs.
//
// THE DECISION, recorded rather than left implicit: lint STAYS in `check`. Its Java/Android-keyed
// half is genuinely live, this is a KMP networking library with a thin Android surface, and a
// partial gate beats no gate. What is not acceptable is the partial gate being indistinguishable
// from a working one, which is what this guard fixes — the claim above now fails when it stops
// being true. There is nothing to bump: lint's frontend is pinned by AGP, the same trade detekt's
// was in #2471.
//
// FAILS ON GOOD NEWS, deliberately — the shape #2471 established for detekt's own frontend, whose
// guard went with detekt in #2540, leaving this one the only surviving instance. The direction
// nobody watches is lint getting BETTER while the repo keeps acting as though it had not: somebody
// bumps AGP, CI is green, and every claim above is quietly false. `+ 1` on the minor for the reason
// that guard had it — the ceiling is `INSTANCE_NEXT`, the frontend's own metadata version plus one
// minor — so a frontend one minor behind reads the project's binaries fine and is NOT lagging in
// the sense meant here. Do not "simplify" it away.
//
// The frontend version cannot be read from the jar NAME the way detekt's could: this jar is versioned
// on the LINT line (31.13.2), not the Kotlin one, and the Kotlin version lives in
// `META-INF/compiler.version` inside it. So the probe opens the jar. If either the coordinate or
// that entry ever moves, the guard fails loudly — which is itself the packaging-changed event it
// exists to catch.
val agpCatalogVersion = libs.versions.agp.get()

// AGP and the Android tools libraries — lint included — ship in lockstep on two version lines that
// differ by exactly 23 in the major: AGP 8.13.2 is lint 31.13.2. DERIVED rather than pinned, so an
// AGP bump carries the probe with it and cannot leave this guard describing a lint nobody runs;
// the derivation is then checked by resolving the coordinate, which fails if it is ever wrong.
val lintProbeVersion = agpCatalogVersion.split('.').let { parts ->
    val major = parts.firstOrNull()?.toIntOrNull() ?: error(
        "Could not read a major version from `agp = \"$agpCatalogVersion\"` in " +
            "`gradle/libs.versions.toml`, so `forbidLintFrontendSkew` cannot derive the matching " +
            "lint version (lint major = AGP major + 23).",
    )
    (listOf((major + 23).toString()) + parts.drop(1)).joinToString(".")
}
val lintProbeCoordinates = "com.android.tools.external.com-intellij:kotlin-compiler:$lintProbeVersion"

// NON-TRANSITIVE, and that is the point rather than an optimisation. The alternative — resolving
// `com.android.tools.lint:lint-gradle` and finding this jar on its graph, which is the shape the
// detekt frontend-skew guard used — drags in the whole lint runtime (analytics, sdk-common, guava)
// on every `check`, and makes a REQUIRED gate fail whenever any corner of that graph is
// unresolvable. Naming the one artifact keeps the probe to ONE jar — not a small one (~49 MB), but
// one file from one coordinate instead of a graph with a dozen ways to fail. What that trades
// away is re-deriving the lint→frontend EDGE every build; it is asserted instead by the version
// derivation above, and a wrong derivation cannot pass silently — the coordinate simply stops
// resolving and this guard fails loudly, which is the same outcome.
val lintFrontendProbe: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isVisible = false
    isTransitive = false
}

dependencies {
    lintFrontendProbe(lintProbeCoordinates)
}

// The catalog entry `build-logic` actually applies AGP through, as `group` to `version`. It was
// written as a focused sibling of the detekt catalog scanner rather than a generalisation over
// both — each regex is shaped to one entry, and two focused parsers read better than one
// parameterised one. That sibling went with detekt in #2540; this parser stays as it is, since
// generalising a parser with one remaining caller buys nothing. Same `object` rationale (see "Guard
// plumbing"), and the same reason it needs no fixture — its subject is a single real file every
// build parses, so a spelling change returns null and fails the next run.
object AgpCatalogScanner {
    /** The version of `com.android.tools.build:gradle` the catalog declares, or null. */
    fun pluginVersion(toml: String): String? {
        // `(?m)^\s*` is MANDATORY, not decoration — see "Guard plumbing" above, and the same note
        // at `KotlinCatalogScanner`. Unanchored, `legacy-android-gradlePlugin` satisfies the
        // pattern. What it returns reaches only the confirmation below and the message text, never
        // the verdict, so the cost is a MISLEADING RED against `agpCatalogVersion` — pointing the
        // reader at `agpCatalogVersion` when the real cause is a neighbour alias. Measured with a
        // decoy alias (#2701).
        val entry = Regex(
            """(?m)^\s*android-gradlePlugin\s*=\s*\{[^}]*module\s*=\s*""" +
                """"com\.android\.tools\.build:gradle"[^}]*version\.ref\s*=\s*"([^"]+)"""",
        ).find(toml) ?: return null
        val versionRef = entry.groupValues[1]
        return Regex("""(?m)^\s*${Regex.escape(versionRef)}\s*=\s*"([^"]+)"""")
            .find(toml)?.groupValues?.get(1)
    }
}

val forbidLintFrontendSkew by tasks.registering {
    group = "verification"
    description = "Fails when Android Lint's bundled Kotlin frontend catches up with the project's Kotlin, so the partial-gate claims that rest on the skew get revisited (#2595)."
    // See "Guard plumbing" above. The verdict is a function of three things: the project's Kotlin
    // and the derived lint coordinate (task input properties), and the frontend's own Kotlin, read
    // from inside the resolved jar — declared as a file input so resolution stays lazy.
    inputs.files(lintFrontendProbe).withPropertyName("lintRuntimeClasspath")
        .withPathSensitivity(PathSensitivity.NAME_ONLY)
    val projectKotlin = libs.versions.kotlin.get()
    inputs.property("projectKotlinVersion", projectKotlin)
    inputs.property("lintProbeCoordinates", lintProbeCoordinates)
    val catalogFile = rootDir.resolve("gradle/libs.versions.toml")
    inputs.file(catalogFile).withPropertyName("versionCatalog")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val stamp = layout.buildDirectory.file("verification/forbid-lint-frontend-skew.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val frontendJars = lintFrontendProbe.incoming.files
    val probeCoordinates = lintProbeCoordinates
    val probeVersion = lintProbeVersion
    val agpVersion = agpCatalogVersion
    doLast {
        val applied = AgpCatalogScanner.pluginVersion(catalogFile.readText())
            ?: error(
                "Could not find an `android-gradlePlugin = { module = " +
                    "\"com.android.tools.build:gradle\", version.ref = \"…\" }` entry in " +
                    "`gradle/libs.versions.toml`, so this guard cannot confirm it is probing the lint " +
                    "the build actually runs — and an unconfirmed probe must fail rather than pass.\n" +
                    "  THE FIX is to re-sync the parser in `build.gradle.kts` with however that entry " +
                    "is spelled now.",
            )
        if (applied != agpVersion) {
            error(
                "This guard derived lint $probeVersion from `agp = \"$agpVersion\"`, but " +
                    "`gradle/libs.versions.toml` applies `com.android.tools.build:gradle:$applied`. " +
                    "Its verdict would be about a lint that is not in the build.\n" +
                    "  THE FIX is to point `agpCatalogVersion` in `build.gradle.kts` at whichever " +
                    "catalog entry `build-logic` takes AGP from.",
            )
        }
        val frontendJar = frontendJars.files.firstOrNull { it.name == "kotlin-compiler-$probeVersion.jar" }
            ?: error(
                "Could not find `kotlin-compiler-$probeVersion.jar` on the resolved " +
                    "`$probeCoordinates` graph, so this guard cannot tell whether lint's frontend " +
                    "still lags the project's Kotlin — and a guard that cannot see its subject must " +
                    "fail rather than pass.\n" +
                    "  Either lint's packaging changed, or the lint-major = AGP-major + 23 " +
                    "convention did. Both are themselves the event this guard exists to catch.\n" +
                    "  Files on the configuration: " +
                    (frontendJars.files.map { it.name }.sorted().takeIf { it.isNotEmpty() }
                        ?.joinToString(", ") ?: "none"),
            )
        // The Kotlin version is NOT in the jar name — that carries the lint line (31.x). It is in
        // `META-INF/compiler.version`, which reads e.g. `2.2.20-Beta1-for-lint`.
        val declared = java.util.zip.ZipFile(frontendJar).use { zip ->
            zip.getEntry("META-INF/compiler.version")
                ?.let { zip.getInputStream(it).use { input -> input.readBytes().decodeToString().trim() } }
        } ?: error(
            "`${frontendJar.name}` carries no `META-INF/compiler.version`, so this guard cannot read " +
                "which Kotlin frontend lint bundles — and a guard that cannot see its subject must " +
                "fail rather than pass.\n" +
                "  That entry moving is itself the packaging change this guard exists to catch.",
        )
        val parsed = Regex("""^(\d+)\.(\d+)\.(\d+)""").find(declared)
            ?: error(
                "`${frontendJar.name}` declares its Kotlin frontend as \"$declared\", which does not " +
                    "start with a `<major>.<minor>.<patch>` version, so this guard cannot compare it " +
                    "with the project's Kotlin $projectKotlin.",
            )
        val (frontendMajor, frontendMinor) = parsed.groupValues.drop(1).take(2).map { it.toInt() }
        val frontendVersion = parsed.groupValues.drop(1).take(3).joinToString(".")
        val projectParts = projectKotlin.split('.').mapNotNull { it.toIntOrNull() }
        val projectMajor = projectParts.getOrElse(0) { 0 }
        val projectMinor = projectParts.getOrElse(1) { 0 }
        // `+ 1` because the read ceiling is `JvmMetadataVersion.INSTANCE_NEXT` — the frontend's own
        // metadata version plus one minor. See the header; the mutation receipt for the `+ 1` is the
        // one-minor-behind case, not the equal case.
        val frontendLags =
            frontendMajor < projectMajor ||
                (frontendMajor == projectMajor && frontendMinor + 1 < projectMinor)
        if (!frontendLags) {
            error(
                "Android Lint's bundled frontend (Kotlin $frontendVersion, from " +
                    "`${frontendJar.name}`) can now read this repo's binary metadata — its ceiling is " +
                    "`[$frontendMajor,${frontendMinor + 1},0]` and the project's Kotlin is " +
                    "$projectKotlin — so the partial-gate claims written while it could not are " +
                    "stale.\n" +
                    "  THIS IS GOOD NEWS, and the failure is the point: nothing else would tell you, " +
                    "because lint prints \"No issues found\" in both states. Three things to " +
                    "re-open, in this order:\n" +
                    "    1. Re-run #2595's positive control — a lint check keyed on a kotlin-stdlib " +
                    "symbol against an `androidMain` source — and confirm lint now REPORTS it. Until " +
                    "it does, the skew is not really gone and this guard should be pinned, not " +
                    "deleted.\n" +
                    "    2. Re-read the Android Lint paragraph in `.claude/rules/conventions/build.md`. It " +
                    "describes a partial gate; it would now be wrong, and it is the paragraph a " +
                    "reader trusts when deciding what a green `lint` proves.\n" +
                    "    3. Re-run a `--no-build-cache` module build and triage whatever lint has " +
                    "started reporting. The unmeasured half of #2595 is whether any REAL finding was " +
                    "being missed repo-wide; a frontend that has caught up is the first chance to " +
                    "answer it.",
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — Android Lint frontend Kotlin $frontendVersion (declared \"$declared\" in " +
                "${frontendJar.name}, probed via $probeCoordinates, derived from catalog agp " +
                "$applied) reads metadata up to [$frontendMajor,${frontendMinor + 1},0], below " +
                "project Kotlin $projectKotlin, so lint remains blind to every Kotlin library " +
                "symbol and is a partial gate\n",
        )
    }
}

// Guard: notice when either premise of the `clean`-leads-the-gate MEASUREMENT moves (#2692).
//
// The #2471 / #2595 shape a third time, and this time the subject is not a tool's bundled frontend
// but a measurement of this build's own behaviour. Point (4) of the pre-merge gate paragraph — kept
// in `.claude/rules/conventions/build.md`, while the gate itself is in `AGENTS.md` — says `clean`
// must LEAD the mandated command because `--rerun-tasks` does not clear Kotlin's
// incremental-compilation state, and backs that with a sentinel experiment: plant a file in
// every Kotlin IC directory, run one `:kuilt-core:build --rerun-tasks`, count survivors BY TASK
// FAMILY. That paragraph is the command every contributor and agent runs before arming auto-merge,
// and nothing re-runs the experiment.
//
// TWO INDEPENDENTLY-MOVING INPUTS FALSIFY IT, and today neither fails anything:
//
//   1. `kotlin.incremental.wasm=false` in `gradle.properties` — #1893's fix, which #1914 tracks
//      REMOVING once a stable Kotlin carries the upstream ICE fix. Flip it and the set of IC
//      directories that exist at all changes, so the measured population changes with it.
//   2. The Kotlin version. A release can change which task families keep IC state, or turn a new
//      one on by default. The live example is Kotlin/Native link IC (`kotlin.incremental.native`):
//      2.4.20-Beta2 defaulted it ON, which would have handed the NATIVE lane its own retained-IC
//      surface, and 2.4.20 shipped with it OFF again — so the 2.4.20 re-measurement found the
//      2.4.10 population unchanged, as did 2.4.21's (still OFF). The next release can flip it back.
//
// FAILS ON CHANGE, not on regression, exactly like `forbidLintFrontendSkew`. Re-enabling wasm IC is good
// news and a Kotlin bump is routine; the point is that both silently invalidate a measurement
// nobody re-runs, and the only cheap way to stop that being silent is to red on it.
//
// DELIBERATELY NO MEASURED NUMBERS IN THE MESSAGES. Restating the survivor counts here would
// reproduce the very rot this guard exists to catch, one level down — a number in a failure string
// is exactly as unmaintained as a number in prose, and there would then be two copies to keep in
// step. The messages point AT the paragraph and name the experiment; the paragraph owns the numbers.
//
// EXACT MATCH on the Kotlin pin, not a `>`. Three reasons, in order of weight. The claim is not "IC
// is retained above version X" but "at THIS version the surviving population is this one task
// family", which a DOWNGRADE falsifies just as thoroughly as an upgrade. The boundaries that matter
// move WITHIN a minor line — 2.4.20-Beta2 turned native link IC on and 2.4.20 turned it off again —
// so any ordering comparison would have to hard-code a boundary and would then rot beside the prose
// it protects. And exact match needs no version-ordering semantics at all — `2.4.10`, `2.4.9` and
// `2.10.0` do not compare as strings, and a hand-rolled comparator is one more thing to get wrong
// inside a required gate.
//
// WHAT IT CANNOT SEE: a backend that changes its IC layout without the version moving. Nothing
// cheap can; the version pin is the proxy, and its exactness is what keeps the proxy honest. Nor
// does it watch `kotlin.incremental.native`, the native twin of the wasm flag it does watch: opting
// in (committed, `-P` or ambient) adds `<module>/build/kotlin-native-ic-cache/`, which survives
// `--rerun-tasks` just as the wasm link's state does and which `clean` removes.
//
// COSTS NOTHING AT CONFIGURATION TIME, unlike `forbidLintFrontendSkew`: it resolves no configuration and
// opens no jar. It reads two committed files and one Gradle property, all in `doLast`.

// The Kotlin version point (4)'s sentinel experiment was measured on. A LITERAL here on purpose:
// per "Guard plumbing" above, a literal in this script is folded into the task-action
// implementation hash, so editing it re-runs the guard instead of replaying a cached verdict.
val cleanGateMeasuredKotlin = "2.4.21"

// The version the catalog entry `build-logic` actually applies Kotlin through resolves to. A
// sibling of `AgpCatalogScanner` rather than a generalisation of it, for the reason given there (a
// third such scanner, `DetektCatalogScanner`, went with detekt in #2540); and it needs no fixture
// for the same reason — its subject is a single real file every build parses, so a spelling change
// returns null and fails the next run.
object KotlinCatalogScanner {
    /** The version of `org.jetbrains.kotlin:kotlin-gradle-plugin` the catalog declares, or null. */
    fun pluginVersion(toml: String): String? {
        // ANCHORED to the start of a line, as its sibling `AgpCatalogScanner` now is — this one
        // got there first (#2700) and the other was brought into line by #2701. Without `(?m)^\s*`
        // the alias is matched as a SUBSTRING, so a differently-prefixed neighbour
        // (`xkotlin-gradlePlugin`) would satisfy it. This comment used to call that "a green, which
        // is the failure mode that matters here"; it was wrong, and re-asserting it is what carried
        // the error into #2701 and #2702. `applied` reaches only the confirmation below and the
        // message text, never the verdict, so the cost is a MISLEADING RED. See "Guard plumbing"
        // above, which carries the full outcome analysis and the rule for a FOURTH scanner.
        val entry = Regex(
            """(?m)^\s*kotlin-gradlePlugin\s*=\s*\{[^}]*module\s*=\s*""" +
                """"org\.jetbrains\.kotlin:kotlin-gradle-plugin"[^}]*version\.ref\s*=\s*"([^"]+)"""",
        ).find(toml) ?: return null
        val versionRef = entry.groupValues[1]
        return Regex("""(?m)^\s*${Regex.escape(versionRef)}\s*=\s*"([^"]+)"""")
            .find(toml)?.groupValues?.get(1)
    }
}

val forbidCleanGateMeasurementSkew by tasks.registering {
    group = "verification"
    description = "Fails when a premise of the `clean`-leads-the-gate measurement (.claude/rules/conventions/build.md) moves — the wasm IC flag or the Kotlin pin (#2692)."
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a pure function of two committed files and one Gradle property, all declared as inputs.
    val propertiesFile = rootDir.resolve("gradle.properties")
    val catalogFile = rootDir.resolve("gradle/libs.versions.toml")
    inputs.file(propertiesFile).withPropertyName("gradleProperties")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(catalogFile).withPropertyName("versionCatalog")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    val measuredKotlin = cleanGateMeasuredKotlin
    inputs.property("measuredKotlinVersion", measuredKotlin)
    val catalogKotlin = libs.versions.kotlin.get()
    inputs.property("catalogKotlinVersion", catalogKotlin)
    // The EFFECTIVE property as well as the committed line, because they fail in opposite directions
    // and neither subsumes the other: `~/.gradle/gradle.properties`, a `-P` flag or an
    // `ORG_GRADLE_PROJECT_` env var can turn wasm IC back on without touching the repo, while an
    // ambient override to `false` would mask the committed line having gone away.
    val effectiveWasmIc = providers.gradleProperty("kotlin.incremental.wasm").orElse("<unset>")
    inputs.property("effectiveWasmIncremental", effectiveWasmIc)
    val stamp = layout.buildDirectory.file("verification/forbid-clean-gate-measurement-skew.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    doLast {
        val reMeasure =
            "  THE FIX is to RE-MEASURE, then move the paragraph and this guard together:\n" +
                "    1. Plant a sentinel file in every Kotlin incremental-compilation directory " +
                "under the module build directories, run one `./gradlew :kuilt-core:build " +
                "--rerun-tasks -x forbidCleanGateMeasurementSkew` (the exclusion because `check` " +
                "depends on this guard, so while it is red the measurement build would stop here " +
                "before compiling anything), and count survivors BY TASK FAMILY — confirming each " +
                "surviving task actually shows `EXECUTED` in that run, since a task that did not " +
                "run retains its state trivially and is not the finding.\n" +
                "    2. Rewrite point (4) of the gate paragraph in `.claude/rules/conventions/build.md` with the new " +
                "population. No numbers are restated in this guard on purpose, so the paragraph is " +
                "the single copy to keep true.\n" +
                "    3. Decide whether `clean` can now be narrowed or must stay the sledgehammer. " +
                "#1913 records why a path-keyed wipe rots — its own table named " +
                "`<module>/build/klib/cache`, 37 directories when filed and 0 by the time anyone " +
                "acted on it — so narrowing needs an argument, not merely a smaller population.\n" +
                "    4. Re-point this guard at whatever is true afterwards."
        val committedWasmIc = java.util.Properties()
            .also { loaded -> propertiesFile.inputStream().use { stream -> loaded.load(stream) } }
            .getProperty("kotlin.incremental.wasm")
        if (committedWasmIc != "false") {
            error(
                "`gradle.properties` no longer declares `kotlin.incremental.wasm=false` (it now " +
                    "declares " +
                    (committedWasmIc?.let { "`kotlin.incremental.wasm=$it`" } ?: "no such property") +
                    "), so point (4) of the pre-merge gate paragraph in `.claude/rules/conventions/build.md` rests on a premise " +
                    "that has moved.\n" +
                    "  THIS IS PROBABLY GOOD NEWS: #1914 tracks removing that line once a stable " +
                    "Kotlin carries the upstream ICE fix, and its removal is precisely the event " +
                    "this guard exists to catch. With wasm incremental compilation back on there " +
                    "are IC directories that did not exist when the paragraph was measured, so the " +
                    "population it reports is no longer the population.\n" +
                    reMeasure,
            )
        }
        val effective = effectiveWasmIc.get()
        if (effective != "false") {
            error(
                "`gradle.properties` declares `kotlin.incremental.wasm=false`, but the EFFECTIVE " +
                    "Gradle property in this build is `$effective` — an override from " +
                    "`~/.gradle/gradle.properties`, a `-P` flag, or an `ORG_GRADLE_PROJECT_` " +
                    "environment variable.\n" +
                    "  Point (4) of the pre-merge gate paragraph in `.claude/rules/conventions/build.md` was measured with wasm " +
                    "incremental compilation OFF, so it does not describe the build running here, " +
                    "and a gate run under this override proves something other than what the " +
                    "paragraph says it proves.\n" +
                    "  THE FIX is to drop the override. If it is deliberate and permanent — #1914 " +
                    "landing, say — make it a committed change to `gradle.properties`, which is " +
                    "the arm of this guard that prints the re-measurement steps.",
            )
        }
        val applied = KotlinCatalogScanner.pluginVersion(catalogFile.readText())
            ?: error(
                "Could not find a `kotlin-gradlePlugin = { module = " +
                    "\"org.jetbrains.kotlin:kotlin-gradle-plugin\", version.ref = \"…\" }` entry in " +
                    "`gradle/libs.versions.toml`, so this guard cannot confirm that " +
                    "`libs.versions.kotlin` is the Kotlin the build actually applies — and an " +
                    "unconfirmed probe must fail rather than pass.\n" +
                    "  THE FIX is to re-sync the parser in `build.gradle.kts` with however that " +
                    "entry is spelled now.",
            )
        if (applied != catalogKotlin) {
            error(
                "This guard compares `libs.versions.kotlin` ($catalogKotlin) with the version point " +
                    "(4) was measured on, but `gradle/libs.versions.toml` applies " +
                    "`org.jetbrains.kotlin:kotlin-gradle-plugin:$applied`. Its verdict would be " +
                    "about a Kotlin that is not in the build.\n" +
                    "  The usual cause is a literal `version = \"…\"` on the plugin entry while the " +
                    "`kotlin` alias is left behind.\n" +
                    "  THE FIX is to point this guard at whichever catalog entry `build-logic` " +
                    "takes the Kotlin Gradle plugin from.",
            )
        }
        if (catalogKotlin != measuredKotlin) {
            error(
                "This repo's Kotlin is $catalogKotlin, but point (4) of the pre-merge " +
                    "gate paragraph in `.claude/rules/conventions/build.md` records a sentinel measurement taken on $measuredKotlin, so the " +
                    "paragraph describes a build that is no longer this one.\n" +
                    "  ANY move counts, in EITHER direction — this is an exact match rather than a " +
                    "`>` because the claim is about which task families retained IC state at one " +
                    "pinned version, not about a threshold. The specific hazard is a new task " +
                    "family keeping IC state across `--rerun-tasks`: Kotlin/Native link IC " +
                    "(`kotlin.incremental.native`, which writes `build/kotlin-native-ic-cache/`) was " +
                    "on by default in 2.4.20-Beta2 and off again in 2.4.20, so check its default " +
                    "in the new release before trusting the old population.\n" +
                    reMeasure + "\n" +
                    "    5. Set `cleanGateMeasuredKotlin` in `build.gradle.kts` to $catalogKotlin.",
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — `kotlin.incremental.wasm` is `false` both in `gradle.properties` and effectively, " +
                "and this repo's Kotlin ($catalogKotlin, confirmed against catalog " +
                "org.jetbrains.kotlin:kotlin-gradle-plugin:$applied) still matches the version point " +
                "(4)'s sentinel measurement was taken on, so the gate paragraph's premises hold\n",
        )
    }
}

// Guard: forbid `:kuilt-bolt` rejoining the CRDT lattice (#2212, epic #2210).
//
// A bolt is a WRITE-ONLY archive. Its whole reason to exist is that it consumes operations, never
// states, and never joins the lattice — which is what lets a server's archive retain a year beside
// a phone that retains an hour. Suppression is monotone and contagious through `Quilted.piece`
// (`Rga.piece` takes the elementwise MAX of the compaction floors and the UNION of the compacted
// ids, then purges under both), so the instant a bolt could be `piece`d with anything, its
// retention would become the group's business again and the module would be pointless.
//
// The invariant is therefore enforced by ABSENCE, and absence is exactly what no runtime test can
// observe: there is no value to assert about a method that is not there. A source scan can, and a
// compile-level absence is worth more than a test — a consumer who cannot NAME `piece` on a bolt
// cannot call it, in any version, from any module.
//
// Scope is `:kuilt-bolt`'s MAIN sources only. Test sources legitimately build `Rga` fixtures and
// merge them, and the module's own KDoc must be free to explain what it does not do — hence the
// shared `KotlinCodeScanner`, which blanks comments and string literals so PROSE about `piece` and
// `Quilted` (there is a good deal of it, deliberately) is invisible here while code is not.
//
// `Patch` is deliberately NOT scanned. It is the state-fragment type a bolt must never absorb, but
// banning the token would guard a hypothetical: absorbing one requires `piece`, which this guard
// already forbids, and the extra rule would only fire on a KDoc-adjacent identifier some future
// backend legitimately needed. Two tokens, both load-bearing, is the whole rule.
val forbidBoltRejoiningTheLattice by tasks.registering {
    group = "verification"
    description = "Fails if :kuilt-bolt's main sources name Quilted or piece — a bolt must never merge back (#2212)."
    val sources = kotlinSourcesIn(listOf(project(":kuilt-bolt").projectDir.resolve("src")), "**/*Main/**/*.kt")
    inputs.files(sources).withPropertyName("boltMainSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a pure function of the scanned files' contents, which a RELATIVE fingerprint captures.
    val stamp = layout.buildDirectory.file("verification/forbid-bolt-rejoining-the-lattice.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val banned = Regex("""(?<![A-Za-z0-9_])(Quilted|piece)(?![A-Za-z0-9_])""")
        val offenders = sources.files.sortedBy { it.invariantSeparatorsPath }.asSequence()
            .flatMap { file ->
                KotlinCodeScanner.stripNonCode(file.readText()).lineSequence().withIndex()
                    .mapNotNull { (i, line) ->
                        banned.find(line)?.let { "${file.relativeTo(rootPath)}:${i + 1}  ${it.value}" }
                    }
            }.toList()
        if (offenders.isNotEmpty()) {
            error(
                "`:kuilt-bolt` main source names `Quilted` or `piece`. A bolt is a write-only archive: " +
                    "it consumes operations, never states, and must never merge back into the lattice — " +
                    "`piece` would make its source's forgetting contagious again and defeat the whole " +
                    "module (#2212). If a bolt genuinely needs to READ a CRDT, take an `OpLogCrdt`, not a " +
                    "`Quilted`:\n  " + offenders.joinToString("\n  "),
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${sources.files.size} :kuilt-bolt main sources scanned\n")
    }
}

// Guard: every `:kuilt-*` module has a row in AGENTS.md's module table (#2257).
//
// AGENTS.md's "Module structure & dependency direction" section is the first thing an agent reads
// in this repo, so a module missing from it is invisible to exactly the reader it exists for — an
// agent asked to keep a longer history than the live replica will not find the module that does it.
// That is not hypothetical: `:kuilt-bolt` shipped seven PRs before anyone noticed it had no row,
// and the sweep that found it found twenty-one more (the whole `:kuilt-otel` and `:kuilt-warp`
// families, plus `:kuilt-heddle`, `:kuilt-nw`, `:kuilt-gossip-test`, `:kuilt-scale`). A
// hand-maintained inventory beside a machine-maintained one drifts in one direction and does so in
// silence. `:kuilt-bom` does not drift, because it derives its constraints from the `kuilt.publish`
// marker (#1044) rather than from a list somebody must remember to edit; this is the same idea one
// level down, for the list that cannot be derived.
//
// There is deliberately NO allowlist. The table was brought to complete (#2261) BEFORE this guard
// landed, so the baseline is empty — and an allowlist over an empty baseline is nothing but a place
// to put the next omission.
//
// ── Why AGENTS.md and not README.md ─────────────────────────────────────────────────────────────
// README's module list is a CURATED consumer surface, not an inventory. It omits internal plumbing
// (`:kuilt-liveness`, `:kuilt-quilter`, `:kuilt-cluster`, `:kuilt-stream`, `:kuilt-tcp`,
// `:kuilt-bom`), omits every `*-test` module, and presents the otel and warp families as one
// umbrella row apiece pointing at a guide. Every one of those absences is a choice. Enforcing
// one-row-per-module there would need an allowlist naming most of the repo — and an allowlist that
// large IS the escape hatch, so the guard would encode nothing and rot at it.
//
// ── The model, asserted rather than assumed ─────────────────────────────────────────────────────
// The scan is scoped to the section under `## Module structure & dependency direction`, ending at
// the next `## ` heading, because a row only helps where a reader looking for the module map will
// find it — a mention in some later paragraph is prose, not an entry. That scoping is this guard's
// model of the document, so a missing heading fails LOUDLY rather than silently narrowing the
// search to nothing and passing.
//
// A row is a line beginning ``| `:kuilt-x` |``, and FENCED BLOCKS ARE SKIPPED. The fence tracking is
// not incidental tidiness: without it a ```` ```markdown ```` block illustrating the row format
// satisfied the guard, so deleting a real row and leaving an illustrative one built SUCCESSFULLY
// while the rendered table had no entry. `verifyDocCitations` tracks fences for the same reason, and
// `KotlinCodeScanner`/`KdocScanner` exist to stop exactly this — illustrative text read as content.
// (An HTML-commented row is the same mechanism and is NOT handled; a `<!-- | `:kuilt-x` | -->` line
// does not begin with `|`, so it is already invisible, but a multi-line HTML comment wrapping real
// rows would still satisfy this guard. Nothing in tree does that.)
//
// Reformatting the table the OTHER way — changing the row syntax so nothing matches — fails in the
// safe direction: every module reads as missing, which is a red somebody sees. That half of the
// asymmetry does hold; the fenced case above is why it cannot be claimed for the check as a whole,
// and a stated asymmetry with a live counterexample is worse than no statement, because it tells the
// next reader not to look.
//
// The stale direction is checked too, for the same reason every allowlist here is checked from both
// sides: a row for a module that has since been renamed or deleted describes a repo that no longer
// exists, and nothing else in the build would ever notice.

// ── A YAML parser beside the build, not on it (#4217) ────────────────────────────────────────────
// `verifySkillDescriptionBudget` reads a skill's frontmatter with SnakeYAML, which nothing on the
// root buildscript classpath provides. Putting it ON that classpath — a `buildscript` dependency or
// a catalog entry — changes the root classloader that KGP and AGP load from (both are declared
// `apply false` in this file's `plugins {}`), and a task's cache key includes the hash of the
// classloader its implementation came from. So that edit, and every later bump of the pin, would
// turn every compile and test task in the repo into a cache miss: one cold build per bump, on the
// runner that is most of the bill. Resolved here instead, the jar is an input of ONE task, and a
// bump re-runs one task. The precedent is `lintFrontendProbe`: one non-transitive coordinate,
// resolved lazily as a task input. SnakeYAML has no dependencies, so non-transitive loses nothing.
//
// The price is reflection: the script cannot compile against types it does not have, so
// `SkillYamlReader` calls SnakeYAML's composer by name, in a classloader whose parent is the
// bootstrap loader. Every name it uses is exercised on every run by the task's positive control, so
// a renamed SnakeYAML method fails the build loudly, before the tree is read.
val skillYamlParser: Configuration by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
}

dependencies {
    skillYamlParser("org.yaml:snakeyaml:2.7")
}

/**
 * How YAML reads a skill's `description:`, through SnakeYAML's composer loaded from [jars].
 * One instance per task execution; [close] releases the classloader.
 */
class SkillYamlReader(jars: Collection<java.io.File>) : AutoCloseable {
    sealed interface Read {
        /** The frontmatter is not YAML at all; [message] is the parser's first line. */
        data class Unparseable(val message: String) : Read
        /** The frontmatter parses, but not to a mapping, or the mapping has no `description`. */
        data object Absent : Read
        /**
         * The root mapping names [keys] more than once. SnakeYAML's composer keeps every tuple, so
         * this reader would measure the first `description` while a loader that keeps the last
         * would load a value nobody checked.
         */
        data class DuplicateKeys(val keys: List<String>) : Read
        /** The value is a sequence or mapping rather than a scalar. */
        data class NotScalar(val kind: String) : Read
        /**
         * The value is a scalar. [tag] is its resolved YAML tag (`str`, `null`, `bool`, …);
         * [trailing] is the frontmatter text between its end and the next key, which is blank
         * unless a comment follows the scalar.
         */
        data class Scalar(val tag: String, val value: String, val trailing: String) : Read
    }

    private val loader = java.net.URLClassLoader(jars.map { it.toURI().toURL() }.toTypedArray(), null)
    private val yamlError = loader.loadClass("org.yaml.snakeyaml.error.YAMLException")
    private val yaml: Any
    private val compose: java.lang.reflect.Method

    init {
        val options = loader.loadClass("org.yaml.snakeyaml.LoaderOptions")
        val yamlClass = loader.loadClass("org.yaml.snakeyaml.Yaml")
        yaml = yamlClass.getConstructor(options).newInstance(options.getConstructor().newInstance())
        compose = yamlClass.getMethod("compose", java.io.Reader::class.java)
    }

    // Every getter called here is non-null in SnakeYAML's node model, so a null is a changed
    // SnakeYAML, which must fail loudly rather than read as an absent description.
    private fun call(target: Any?, name: String): Any {
        val receiver = checkNotNull(target) { "SkillYamlReader: null receiver for `$name`" }
        return checkNotNull(receiver.javaClass.getMethod(name).invoke(receiver)) {
            "SkillYamlReader: `${receiver.javaClass.name}.$name()` returned null"
        }
    }

    // SnakeYAML's `Mark.index` counts code points; this file's strings are UTF-16.
    private fun offset(text: String, node: Any, mark: String): Int =
        text.offsetByCodePoints(0, call(call(node, mark), "getIndex") as Int)

    fun description(frontmatter: String): Read {
        val root = try {
            compose.invoke(yaml, java.io.StringReader(frontmatter))
        } catch (e: java.lang.reflect.InvocationTargetException) {
            val cause = e.targetException
            if (!yamlError.isInstance(cause)) throw cause
            return Read.Unparseable(cause.message.orEmpty().lineSequence().joinToString(" ").trim())
        } ?: return Read.Absent
        if (root.javaClass.simpleName != "MappingNode") return Read.Absent
        val tuples = call(root, "getValue") as List<*>
        // A non-scalar key's value is a list of nodes, which compare by identity, so only scalar
        // keys can collide here; a skill's frontmatter has no other kind.
        val keys = tuples.map { call(call(it, "getKeyNode"), "getValue") }
        val repeated = keys.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        if (repeated.isNotEmpty()) return Read.DuplicateKeys(repeated.map { it.toString() })
        val index = keys.indexOf("description")
        if (index < 0) return Read.Absent
        val value = call(tuples[index], "getValueNode")
        // An alias resolves to the anchored node, whose marks sit where the anchor was, so the text
        // between its end and the next key would be unrelated frontmatter.
        val keyEnd = offset(frontmatter, call(tuples[index], "getKeyNode"), "getEndMark")
        if (offset(frontmatter, value, "getStartMark") < keyEnd) return Read.NotScalar("alias")
        if (value.javaClass.simpleName != "ScalarNode") return Read.NotScalar(value.javaClass.simpleName)
        val end = offset(frontmatter, value, "getEndMark")
        val next = tuples.getOrNull(index + 1)
            ?.let { offset(frontmatter, call(it, "getKeyNode"), "getStartMark") }
            ?: frontmatter.length
        val tag = (call(call(value, "getTag"), "getValue") as String).substringAfterLast(':')
        return Read.Scalar(tag, call(value, "getValue") as String, frontmatter.substring(end, next))
    }

    override fun close() = loader.close()
}

// A skill's `description:` is EAGER context — Claude Code puts it in the skill listing on every
// turn of every session and every subagent, in every repo that vendors it. The Agent Skills
// specification caps a description at **1,024 characters**, and that is the cap this task enforces
// (#4211). It counts code points, as the spec counts characters.
//
// Why exceeding it matters is the harness's own cap: Claude Code truncates each listing entry at
// `skillListingMaxDescChars`, default **1,536 characters**, with an ellipsis. Past that boundary a
// trigger phrase is not weak, it is ABSENT: it never reaches the deciding model, so it can never
// route anything (#2662). Between the two numbers Claude Code still shows the text, but the file
// breaks the spec that every other client loading a vendored copy is entitled to hold it to. This
// task capped at 1,536 until #4211, so that window was green: #4200 cut `kuilt-primitives` to 1,019
// for the spec, and #4210 then took it to 1,075 with this guard passing and was trimmed by hand.
//
// That failure is invisible from inside the repo, which is why it needs a guard rather than a note.
// Nothing reds, no build fails, the file still reads as if it covers the concept — and the natural
// response to "the skill didn't fire" is to APPEND another phrase, which lands in the dead zone too
// and makes the file longer without making it more capable. `kuilt-primitives` reached 8,155
// characters before #2698 (after 2903e32b added the discovery trigger): 81% of it had never been
// seen by any model, including the routes added by #2541 and #2572 specifically to fix a skill
// that was failing to route.
//
// So the budget is zero-sum by construction, and that is the point. Adding a trigger means choosing
// one to drop. `.claude/skills/kuilt-primitives/SKILL.md` is also SOURCE OF TRUTH — consumer repos
// vendor a byte-identical copy on a sync job and cannot fix it locally — so an overflow here
// propagates unreviewed to every consumer.
//
// The second check is a different failure with the same silence. The description is one enormous
// unquoted YAML plain scalar, and a skill whose frontmatter does not parse simply STOPS LOADING. It
// fails open — no error, no red, the skill just quietly stops being offered. A description can
// also parse and still be wrong: a comment cuts it short, or it resolves to null.
//
// That property is how YAML reads the frontmatter, so it is PARSER-shaped, and the check is a parse
// (#4217). It used to be a search of the raw text for `": "` and `" #"`, and a search cannot follow
// YAML's rules: it missed a trailing `:`, `:` before a tab, a value starting with `#` (read as
// null), a tab before `#`, and a value starting with `@` or a backtick, and it red-flagged both
// strings inside quoted and block scalars, where they are legal. Each of those is an arm of the
// control below. The parse asks four questions: does the frontmatter compose at all; are the root
// mapping's keys distinct (SnakeYAML's composer keeps every copy, and loaders disagree on which one
// wins, #4235); is `description` a scalar that resolves to a STRING (not null, a bool or a number); and is the text
// between the end of that scalar and the next key blank, which it is not when a comment follows it.
// That last question is STRICT ON PURPOSE (#4235): a comment that cut a wrapped value short (a line
// starting `#1`) and a note on its own line compose identically and differ only in their column, so
// the guard refuses both rather than carry a column rule. No skill needs a note there; put it above
// `description:`. The cap then counts the PARSED value, the string the loader hands the harness,
// rather than the raw lines, so a quoted or folded description is counted as it is read.
//
// What this rests on: SnakeYAML is YAML 1.1 and the loader that reads a skill may be a YAML 1.2
// parser. The two agree on where a block-context plain scalar ends and on which characters cannot
// start one, which is every shape above; where they disagree (1.1 reads `yes` as a bool) the guard
// is the stricter, so the gap is a false red, never a silent pass. Nothing reds if a loader adopts
// a rule SnakeYAML does not have.
//
// The cap half is a count of a YAML scalar in a Markdown file, which no compiler or linter reads.
// It retires when SKILL.md is generated with its own size check (#2793). THE POSITIVE CONTROL, run
// on every execution before the tree is read, drives the same verdict function over fixtures: a
// description of exactly 1,024 characters passes, 1,025 reds on the cap (the case the old 1,536
// cap let through), each YAML hazard reds on its own shape, and each legal quoted or block form
// stays clear. A guard whose comparison never fires would otherwise read as a tree in which every
// description fits.
val verifySkillDescriptionBudget by tasks.registering {
    group = "verification"
    description = "Fails if a SKILL.md `description:` exceeds the Agent Skills spec's 1,024-character " +
        "cap or does not parse as one whole YAML string (#2662, #4211, #4217)."
    val skillFiles = rootDir.resolve(".claude/skills").listFiles()
        ?.filter { it.isDirectory }
        ?.map { it.resolve("SKILL.md") }
        ?.filter { it.isFile }
        ?.sortedBy { it.parentFile.name }
        .orEmpty()
    inputs.files(skillFiles).withPropertyName("skillFiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The SET of skill directories is half the verdict and is not itself a file this task reads —
    // same reason `verifyModuleTable` declares `modulePaths`. Without it, ADDING a skill would land
    // on a cached green.
    inputs.property("skillNames", skillFiles.map { it.parentFile.name })
    // The parser is half the verdict too: a SnakeYAML bump re-runs this task, and only this one.
    inputs.files(skillYamlParser).withPropertyName("yamlParser")
        .withPathSensitivity(PathSensitivity.NAME_ONLY)
    val parserJars = skillYamlParser.incoming.files
    val stamp = layout.buildDirectory.file("verification/verify-skill-description-budget.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    doLast {
        SkillYamlReader(parserJars.files).use { yaml ->
            // The Agent Skills specification's maximum for `description` (#4211). Claude Code's own
            // listing cap, `skillListingMaxDescChars`, is 1,536 (read out of the shipped CLI bundle and
            // confirmed against a live listing, whose ellipsis fell at exactly character 1536); it is
            // the reason an overflow costs routing, and it is looser, so the spec's number is the cap.
            val cap = 1024
            val harnessCap = 1536

            // The whole verdict for one SKILL.md, so the positive control below runs the same code the
            // tree does.
            fun failures(skill: String, text: String): List<String> {
                val out = mutableListOf<String>()
                val frontmatter = Regex("""\A---\R(.*?)\R---\R""", RegexOption.DOT_MATCHES_ALL)
                    .find(text)?.groupValues?.get(1)
                if (frontmatter == null) {
                    out += "$skill: no YAML frontmatter block, so the skill " +
                        "cannot declare a name or a description and will not load at all."
                    return out
                }
                val read = yaml.description(frontmatter)
                val body = when (read) {
                    is SkillYamlReader.Read.Unparseable -> {
                        out += "$skill: frontmatter does not parse as YAML, so the skill stops loading " +
                            "with nothing going red (${read.message}). In a plain scalar, `:` before a " +
                            "space, a tab or a line end opens a mapping, and `@` or a backtick cannot " +
                            "start one. Use an em-dash, or double-quote the whole value."
                        return out
                    }
                    is SkillYamlReader.Read.DuplicateKeys -> {
                        out += "$skill: frontmatter repeats ${read.keys.joinToString { "`$it:`" }}. " +
                            "YAML loaders disagree on which copy wins, so this guard may measure one " +
                            "value while the harness loads the other. Keep one."
                        return out
                    }
                    is SkillYamlReader.Read.NotScalar -> {
                        out += "$skill: `description:` is a YAML ${read.kind}, not a string. The " +
                            "harness needs one string; double-quote the whole value."
                        return out
                    }
                    SkillYamlReader.Read.Absent -> null
                    is SkillYamlReader.Read.Scalar -> {
                        if (read.trailing.isNotBlank()) {
                            out += "$skill: `description:` is followed by a YAML comment " +
                                "(`${read.trailing.trim().take(40)}`) before the next key, which this " +
                                "guard refuses on purpose (#4235). If that text is meant to be part of " +
                                "the description, a `#` after a space or a tab started a comment and it " +
                                "never reaches the harness: reword it, or double-quote the whole value. " +
                                "If it is a note, move it above `description:`."
                            return out
                        }
                        // An empty value is YAML null too; it gets the empty-description message below.
                        if (read.tag != "str" && !(read.tag == "null" && read.value.isBlank())) {
                            out += "$skill: `description:` reads as YAML `${read.tag}`, not a string. " +
                                "Double-quote the whole value."
                            return out
                        }
                        read.value.trim()
                    }
                }
                if (body.isNullOrEmpty()) {
                    out += "$skill: frontmatter has no non-empty `description:`. " +
                        "Without one the harness falls back to the first paragraph of the body, so the " +
                        "skill routes on text nobody wrote as a trigger."
                    return out
                }
                val chars = body.codePointCount(0, body.length)
                if (chars > cap) {
                    out += "$skill: `description:` is $chars characters, ${chars - cap} over the " +
                        "$cap-character cap the Agent Skills spec sets for a description. Claude Code " +
                        "truncates a listing entry at $harnessCap, and every trigger phrase past that " +
                        "point routes nothing. THE FIX is to remove a trigger, not to add one — the " +
                        "budget is zero-sum. Explanatory prose belongs in the cookbook; the " +
                        "kuilt-primitives body is lazy but capped by verifySkillBodyBudget. The " +
                        "description holds triggers only."
                }
                return out
            }

            // Positive control, run on every execution: each arm must red on exactly its own shape,
            // and the healthy arms must stay clear. The cap arms sit on the spec's boundary, and the
            // 1,025 arm is the case the old 1,536 cap passed. Their lengths are LITERALS, not derived
            // from `cap`: fixtures built from `cap` move with it, so raising `cap` back to 1,536 kept
            // this control green, which is how it was first written (#4211). The supplementary-plane
            // arm is one code point and two UTF-16 units (U+1F9F5), so a count by `length` would red
            // it, and so would a scalar end read as a UTF-16 index.
            fun skill(description: String) = "---\nname: x\ndescription: $description\n---\nBody.\n"
            val unparseable = "x: frontmatter does not parse as YAML"
            val commented = "x: `description:` is followed by a YAML comment"
            val controls = listOf(
                "1,024 characters" to (failures("x", skill("a".repeat(1024))) to null),
                "1,025 characters" to (failures("x", skill("a".repeat(1025))) to "x: `description:` is 1025 characters, 1 over"),
                "1,024 code points, one supplementary" to (failures("x", skill("a".repeat(1023) + "🧵")) to null),
                "no frontmatter" to (failures("x", "description: x\n") to "x: no YAML frontmatter block"),
                "empty description" to (failures("x", "---\nname: x\ndescription:\n---\n") to "x: frontmatter has no non-empty"),
                // The two arms below pin where the scalar ENDS, which the one-line arms above never
                // reach: a reader of the first line only passes all of them, and so would an end that
                // ignores the next key. The first is a plain scalar wrapped over two lines, which YAML
                // folds to 600 + 1 + 425 = 1,026 characters.
                "two-line description over the cap" to
                    (failures("x", skill("a".repeat(600) + "\n  " + "a".repeat(425))) to "x: `description:` is 1026 characters"),
                "description stops at the next key" to
                    (failures("x", "---\nname: x\ndescription: ${"a".repeat(1000)}\nlicense: ${"b".repeat(100)}\n---\n") to null),
                // YAML hazards (#4217), one arm per shape. The raw-text search this replaced caught only
                // colon-space and space-hash; every other arm here passed it.
                "colon-space" to (failures("x", skill("Use it for: rejoin")) to unparseable),
                "space-hash" to (failures("x", skill("Use it for #1")) to commented),
                "trailing colon" to (failures("x", skill("Use it for rejoin:")) to unparseable),
                "colon at a wrapped line's end" to (failures("x", skill("Use it for\n  rejoin:\n  and resume")) to unparseable),
                "colon-tab" to (failures("x", skill("Use it for:\trejoin")) to unparseable),
                "leading hash" to (failures("x", skill("#1 rejoin")) to commented),
                "tab-hash" to (failures("x", skill("Use it for\t#1")) to commented),
                "leading at-sign" to (failures("x", skill("@Rejoin")) to unparseable),
                "leading backtick" to (failures("x", skill("`Room` rejoin")) to unparseable),
                "a bool, not a string" to (failures("x", skill("yes")) to "x: `description:` reads as YAML `bool`"),
                "a sequence, not a string" to (failures("x", skill("[rejoin, resume]")) to "x: `description:` is a YAML SequenceNode"),
                // A wrapped plain-scalar line that starts with `#` is a comment, so the value stops at
                // the line before. The comment begins on a LATER line than the value's end, in the
                // same shape as a note on its own line, so this arm pins that a rule clearing
                // own-line comments must still tell the two apart (#4235).
                "wrapped line starting with a hash" to (failures("x", skill("Use it for\n  #1 rejoin")) to commented),
                // Comments that lose no text, refused on purpose (#4235): a rule that cleared these
                // would have to tell them from the arm above by column alone.
                "a note on its own line before the next key" to
                    (failures("x", "---\nname: x\ndescription: rejoin\n# note\nlicense: y\n---\n") to commented),
                "a note on its own line after a folded block" to
                    (failures("x", "---\nname: x\ndescription: >\n  rejoin\n# note\nlicense: y\n---\n") to commented),
                "a note on its own line after the last key" to
                    (failures("x", "---\nname: x\ndescription: rejoin\n# note\n---\n") to commented),
                "a comment after a quoted value" to (failures("x", skill("\"rejoin\" # note")) to commented),
                "an alias, not a string" to
                    (failures("x", "---\nname: &n x\ndescription: *n\n---\n") to "x: `description:` is a YAML alias"),
                "a repeated key" to
                    (failures("x", "---\nname: x\ndescription: first\ndescription: second\n---\n") to "x: frontmatter repeats `description:`"),
                // The legal forms of the same characters, which the raw-text search red-flagged.
                "double-quoted colon-space and space-hash" to (failures("x", skill("\"Use it for: rejoin #1\"")) to null),
                "single-quoted colon-space and space-hash" to (failures("x", skill("'Use it for: rejoin #1'")) to null),
                "double-quoted leading at-sign, backtick and hash" to (failures("x", skill("\"@x `Room` #1\"")) to null),
                "folded block scalar" to (failures("x", skill(">\n  Use it for: rejoin #1\n  and resume:")) to null),
                "literal block scalar" to (failures("x", skill("|\n  Use it for: rejoin #1\n  @x `Room`")) to null),
                "plain colon and hash inside words" to (failures("x", skill("Use it for a:b and c#d — fine")) to null),
                "a comment on another key" to (failures("x", "---\nname: x # the id\ndescription: rejoin\n---\n") to null),
            )
            val controlMisses = controls.mapNotNull { (name, case) ->
                val (got, expected) = case
                val ok = if (expected == null) got.isEmpty() else got.size == 1 && got[0].startsWith(expected)
                if (ok) null else "$name — expected ${expected ?: "no failure"}, got $got"
            }
            if (controlMisses.isNotEmpty()) {
                error(
                    "verifySkillDescriptionBudget disagrees with its own positive control (#4211, #4217), " +
                        "so its verdict on the tree means nothing in either direction:\n  " +
                        controlMisses.joinToString("\n  "),
                )
            }

            val found = skillFiles.flatMap { failures(it.parentFile.name, it.readText()) }
            if (found.isNotEmpty()) {
                error(
                    "Skill description(s) violate the eager-context contract (#2662):\n  " +
                        found.joinToString("\n  "),
                )
            }
            val out = stamp.get().asFile
            out.parentFile.mkdirs()
            out.writeText(
                "ok — ${skillFiles.size} skill description(s) within the $cap-char cap; positive control " +
                    "agreed on all ${controls.size} arms\n",
            )
        }
    }
}

/**
 * One file in the skill directory as the consumer sync sees it; path relative to that directory.
 * [text] is the content of a regular file and null otherwise; [carriageReturn] is whether any byte
 * of it is `\r`, which the consumer sync refuses outright.
 */
data class SkillSyncEntry(
    val path: String,
    val regular: Boolean,
    val executable: Boolean,
    val bytes: Long,
    val carriageReturn: Boolean = false,
    val text: String? = null,
)

/**
 * The one walk of the kuilt-primitives skill directory that both `verifySkillBodyBudget` and
 * `verifySkillReferences` read (#3601), so the budget report, the reference set and the sync
 * verdict are three views of a single list and cannot disagree about which files exist. It does
 * not follow links, keeps every non-directory entry (a symlink comes back with `regular = false`),
 * and skips only `.DS_Store`: Finder writes it locally and `.gitignore` keeps it out of git, so no
 * consumer ever receives one. Everything else a consumer could receive is here, dotfiles included,
 * which is why neither task can be fingerprinted by a `fileTree` and neither is cached.
 */
object SkillDirectory {
    fun files(skillDir: java.io.File): List<SkillSyncEntry> {
        val root = skillDir.toPath()
        if (!java.nio.file.Files.isDirectory(root)) return emptyList()
        return java.nio.file.Files.walk(root).use { stream ->
            stream.toList()
                .filter { !java.nio.file.Files.isDirectory(it, java.nio.file.LinkOption.NOFOLLOW_LINKS) }
                .filter { it.fileName.toString() != ".DS_Store" }
                .map { p ->
                    val regular = java.nio.file.Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    val content = if (regular) java.nio.file.Files.readAllBytes(p) else null
                    SkillSyncEntry(
                        path = root.relativize(p).toString().replace('\\', '/'),
                        regular = regular,
                        executable = regular && java.nio.file.Files.isExecutable(p),
                        bytes = content?.size?.toLong() ?: 0L,
                        carriageReturn = content?.contains('\r'.code.toByte()) ?: false,
                        text = content?.toString(Charsets.UTF_8),
                    )
                }
                .sortedBy { it.path }
        }
    }
}

// Cap the kuilt-primitives body at 8,192 bytes (8 KiB): a compact index routes, prose does not.
// The body loads lazily, outside the eager description cap, but still needs a bound (#2793).
// This is a text scan: SKILL.md is an artefact no compiler sees, so neither a type nor a
// type-resolving linter can enforce it.
// Retire this when the skill index is generated from the cookbook index with its own size
// --check (#2793; #2769 open decision #5). Binary units preserve the split's stated budget.
// kuilt-worker-contract is out of scope: it has no stated body target (measured 2026-09-21:
// 14,975 file bytes, 14,547 body bytes). Check only the fixed kuilt-primitives path.
//
// Since #3601 the body is a router, and the family rows live in `reference/**/*.md` beside it.
// Each of those is capped at 4,096 bytes (4 KiB), whole file, because a reference file is read
// whole on the second hop to find ONE route: the cap is where "one file loads detail the agent
// does not need" starts, and so it is the trigger for splitting a family into
// `reference/<family>/<section>.md` rather than a number to raise. At the split the largest
// (replication, session) were ~2.4 KB, leaving each about seven rows of growth; router plus one
// reference file then stays under 12 KiB, below the 14.5 KB one undivided body reached.
// `verifySkillReferences` (below) checks the links between them; this task checks only size.
val verifySkillBodyBudget by tasks.registering {
    group = "verification"
    description = "Caps the kuilt-primitives SKILL.md body at 8,192 UTF-8 bytes (8 KiB) and each " +
        "reference/ file at 4,096 bytes (4 KiB)."
    val skillPath = ".claude/skills/kuilt-primitives/SKILL.md"
    val skillFile = rootDir.resolve(skillPath)
    val skillDir = rootDir.resolve(".claude/skills/kuilt-primitives")
    // Not cached and never up to date. Its walk is `SkillDirectory.files`, the same one
    // `verifySkillReferences` makes, and a `fileTree` input could not fingerprint it: Gradle's
    // default excludes (`._*`, `CVS/`, `*~`, `#*#`, …) are global and cannot be lifted for one
    // tree, so a file they hide could change the verdict while the cache served the old one. An
    // input that sees less than the walk is a cached green waiting to differ from a fresh run, and
    // the walk costs milliseconds.
    val stamp = layout.buildDirectory.file("verification/verify-skill-body-budget.ok")
    outputs.file(stamp)
    outputs.upToDateWhen { false }
    doLast {
        val referenceCap = 4096
        // Positive control, run on every execution: a comparison that never fires would read as a
        // tree whose reference files all fit.
        fun overReferenceCap(bytes: Int): Boolean = bytes > referenceCap
        check(overReferenceCap(referenceCap + 1) && !overReferenceCap(referenceCap)) {
            "verifySkillBodyBudget's reference-file cap disagrees with its own positive control."
        }
        val referenceReport = SkillDirectory.files(skillDir)
            .filter { it.regular && it.path.startsWith("reference/") }
            .map { ".claude/skills/kuilt-primitives/${it.path}" to it.bytes.toInt() }
        val overReference = referenceReport.filter { (_, bytes) -> overReferenceCap(bytes) }
        if (overReference.isNotEmpty()) {
            error(
                "kuilt-primitives reference file(s) over the 4,096 bytes (4 KiB) limit:\n  " +
                    overReference.joinToString("\n  ") { (path, bytes) ->
                        "$path: $bytes bytes, ${bytes - referenceCap} over"
                    } + "\n" +
                    "A reference file is read whole to find one route, so past 4 KiB it loads detail " +
                    "the agent does not need. THE FIX is to split the family into " +
                    "reference/<family>/<section>.md and name each file in SKILL.md, not to raise " +
                    "the cap. Move explanatory prose to docs/agent-cookbook*, never drop a route.",
            )
        }
        val cap = 8192
        if (!skillFile.isFile) error("$skillPath: missing skill file.")
        val text = skillFile.readText(Charsets.UTF_8)
        val opening = Regex("""\A---\r?\n""").find(text)
            ?: error("$skillPath: no opening YAML frontmatter delimiter (---).")
        val closing = Regex("""^---(?:\r?\n|\z)""", RegexOption.MULTILINE)
            .find(text, opening.range.last + 1)
            ?: error("$skillPath: opening YAML frontmatter has no closing delimiter (---).")
        // Exclude the delimiter line; preserve all body whitespace and original line endings.
        val body = text.substring(closing.range.last + 1)
        if (body.isBlank()) error("$skillPath: empty body after YAML frontmatter.")
        val bytes = body.toByteArray(Charsets.UTF_8).size
        if (bytes > cap) {
            error(
                "$skillPath: body is $bytes UTF-8 bytes, ${bytes - cap} over the " +
                    "8,192 bytes (8 KiB) limit. Move explanatory prose to docs/agent-cookbook*, " +
                    "never drop a route.",
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — $skillPath body: $bytes UTF-8 bytes; limit: $cap bytes (8 KiB)\n" +
                referenceReport.joinToString("") { (path, size) ->
                    "ok — $path: $size bytes; limit: $referenceCap bytes (4 KiB)\n"
                },
        )
    }
}

// The links between the kuilt-primitives router and its reference files (#3601). Three ways a
// route goes missing without anything going red, each of which this refuses:
//
//   1. DANGLING — the router names `reference/x.md` and no such file exists. An agent following
//      the router reads nothing and, finding nothing, hand-rolls the primitive.
//   2. ORPHAN — a file under `reference/` the router never names. Its rows are present, reviewed
//      and invisible: no agent is ever told to open it. This is the shape a new
//      `reference/<family>/<section>.md` split takes if the router edit is forgotten.
//   3. A `Jump to` (`<file>.md#<anchor>`, in the router or a reference file) whose cookbook page or
//      heading is gone. The route still names the right symbol, but the explanation it promises
//      is a 404 — and renaming a cookbook heading is a docs-only edit nothing else would see.
//
// FAMILY, in both directions, against `.claude/rules/<family>.md`, which is the set
// `skill-staleness.yml` walks. A reference file (`reference/<family>.md` or `reference/<family>/…`)
// whose family has no rule file is a family no staleness arm ever watches; a rule-file family with
// neither `reference/<family>.md` nor `reference/<family>/` is one the skill routes nothing for, so
// every primitive in it is reinvented downstream.
//
// And SYNC: it holds the whole skill directory to what a consumer's sync will mirror (#3601). The
// automated consumer copies the directory, and refuses the WHOLE skill on any entry that is not a
// regular, non-executable `.md` file whose every path component matches `[A-Za-z0-9._-]` and does
// not start with `.`, on any file containing a `\r` (a CRLF line ending), or past 200 files, 1 MiB a
// file or 4 MiB in all. A refused sync leaves that consumer on its last copy, silently, so a script,
// a dotfile or one CRLF file dropped in here would freeze every route downstream. The walk is
// `SkillDirectory.files`, shared with the budget above, which skips `.DS_Store` and nothing else.
// Not cached and never up to date, because Gradle's default excludes hide exactly the dotfiles this
// looks for from an input fingerprint, and the walk costs milliseconds.
//
// Tier: a text scan, for the same reason as the budget above — these are markdown files no
// compiler sees. It would retire with that one, if the router were generated from the reference
// files. The slugger follows GitHub's: lowercase, drop everything but letters, digits, spaces,
// `-` and `_`, then spaces to hyphens, with `-1`, `-2` on repeats.
val verifySkillReferences by tasks.registering {
    group = "verification"
    description = "Fails on a kuilt-primitives reference/ file the router does not name (ORPHAN), a " +
        "named reference path that does not exist (DANGLING), a Jump-to anchor no cookbook heading " +
        "carries (JUMP), a reference file outside every .claude/rules family or a family with no " +
        "reference file (FAMILY), and any file the consumer sync would refuse (SYNC) (#3601)."
    val skillDir = rootDir.resolve(".claude/skills/kuilt-primitives")
    val skillFile = skillDir.resolve("SKILL.md")
    val cookbookDir = rootDir.resolve("docs/agent-cookbook")
    val rulesDir = rootDir.resolve(".claude/rules")
    val stamp = layout.buildDirectory.file("verification/verify-skill-references.ok")
    outputs.file(stamp)
    outputs.upToDateWhen { false }
    doLast {
        // What the consumer sync accepts, as a function so the control below runs the same code.
        val component = Regex("""[A-Za-z0-9._-]+""")
        fun syncFailures(entries: List<SkillSyncEntry>): List<String> {
            val out = mutableListOf<String>()
            entries.forEach { e ->
                val bad = e.path.split('/').filter { !component.matches(it) || it.startsWith('.') }
                when {
                    bad.isNotEmpty() -> out += "SYNC: `${e.path}` has a path component (${bad.joinToString()}) " +
                        "outside [A-Za-z0-9._-] or starting with a dot."
                    !e.regular -> out += "SYNC: `${e.path}` is not a regular file (a symlink or other)."
                    !e.path.endsWith(".md") -> out += "SYNC: `${e.path}` is not a .md file. A script " +
                        "belongs under .github/scripts/, not in the skill."
                    e.executable -> out += "SYNC: `${e.path}` is executable; the sync takes mode 100644 only."
                    e.bytes > 1L shl 20 -> out += "SYNC: `${e.path}` is ${e.bytes} bytes, over 1 MiB."
                    e.carriageReturn -> out += "SYNC: `${e.path}` contains a `\\r` (crlf); the sync refuses " +
                        "any file with one. Convert it to LF line endings."
                }
            }
            if (entries.size > 200) out += "SYNC: ${entries.size} files, over the sync's 200."
            val total = entries.sumOf { it.bytes }
            if (total > 4L shl 20) out += "SYNC: $total bytes in all, over the sync's 4 MiB."
            return out
        }
        val syncControls = listOf(
            "healthy" to (listOf(SkillSyncEntry("SKILL.md", true, false, 10), SkillSyncEntry("reference/a/b-c_1.md", true, false, 10)) to null),
            "dotfile" to (listOf(SkillSyncEntry("reference/.hidden.md", true, false, 1)) to "SYNC"),
            "bad character" to (listOf(SkillSyncEntry("reference/a b.md", true, false, 1)) to "SYNC"),
            "script" to (listOf(SkillSyncEntry("route-check.py", true, false, 1)) to "SYNC"),
            "executable" to (listOf(SkillSyncEntry("reference/a.md", true, true, 1)) to "SYNC"),
            "symlink" to (listOf(SkillSyncEntry("reference/a.md", false, false, 1)) to "SYNC"),
            "too big" to (listOf(SkillSyncEntry("reference/a.md", true, false, (1L shl 20) + 1)) to "SYNC"),
            "crlf" to (listOf(SkillSyncEntry("reference/a.md", true, false, 2, carriageReturn = true)) to "SYNC"),
            // The two directory-wide caps, each at its limit (clear) and one past it (one failure).
            "200 files" to (List(200) { SkillSyncEntry("reference/f$it.md", true, false, 1) } to null),
            "201 files" to (List(201) { SkillSyncEntry("reference/f$it.md", true, false, 1) } to "SYNC"),
            "4 MiB in all" to (List(4) { SkillSyncEntry("reference/f$it.md", true, false, 1L shl 20) } to null),
            "over 4 MiB in all" to (
                List(4) { SkillSyncEntry("reference/f$it.md", true, false, 1L shl 20) } +
                    SkillSyncEntry("reference/g.md", true, false, 1) to "SYNC"
                ),
        ).map { (name, case) -> name to (syncFailures(case.first) to case.second) }

        fun headingSlugs(lines: List<String>): Set<String> {
            val seen = mutableMapOf<String, Int>()
            var fence: String? = null
            val out = mutableSetOf<String>()
            for (line in lines) {
                val t = line.trimStart()
                val marker = Regex("""^(```+|~~~+)""").find(t)?.value
                if (marker != null) {
                    if (fence == null) fence = marker.take(3) else if (t.startsWith(fence)) fence = null
                    continue
                }
                if (fence != null) continue
                val text = Regex("""^#{1,6}\s+(.*?)\s*#*\s*$""").find(line)?.groupValues?.get(1) ?: continue
                val base = text.lowercase().replace(Regex("""[^\p{L}\p{N} _-]"""), "").replace(' ', '-')
                val n = seen.getOrDefault(base, 0)
                seen[base] = n + 1
                out += if (n == 0) base else "$base-$n"
            }
            return out
        }

        val namedRef = Regex("""`(reference/[A-Za-z0-9_./-]+\.md)`""")
        val jumpTo = Regex("""`([A-Za-z0-9_-]+\.md)#([^`\s]+)`""")

        // The whole verdict as a function of its inputs, so the positive control below runs the
        // same code the tree does. `refs` maps `reference/…` paths to their text; `cookbook` maps
        // a cookbook file name to its heading slugs.
        fun failures(
            router: String,
            refs: Map<String, String>,
            cookbook: Map<String, Set<String>>,
            families: Set<String>,
        ): List<String> {
            val out = mutableListOf<String>()
            val named = namedRef.findAll(router).map { it.groupValues[1] }.toSortedSet()
            (named - refs.keys).forEach {
                out += "DANGLING: SKILL.md names `$it`, which does not exist. An agent sent there " +
                    "reads nothing. Create it or fix the path."
            }
            (refs.keys - named).sorted().forEach {
                out += "ORPHAN: `$it` is never named in SKILL.md, so no agent is told to open it " +
                    "and every route in it is unreachable. Name it in the router's family table."
            }
            fun familyOf(path: String) = path.removePrefix("reference/").substringBefore('/').removeSuffix(".md")
            refs.keys.sorted().forEach { path ->
                val family = familyOf(path)
                if (family !in families) {
                    out += "FAMILY: `$path` belongs to no family (no .claude/rules/$family.md), so " +
                        "skill-staleness.yml never watches it. Use reference/<family>.md or " +
                        "reference/<family>/<section>.md for one of: ${families.sorted().joinToString()}."
                }
            }
            // The converse: a family the rules define, with no reference file at all.
            (families - refs.keys.map(::familyOf).toSet()).sorted().forEach { family ->
                out += "FAMILY: family `$family` (.claude/rules/$family.md) has neither " +
                    "reference/$family.md nor reference/$family/, so the skill routes nothing for it. " +
                    "Add the file and name it in the router's family table."
            }
            (listOf("SKILL.md" to router) + refs.toList()).forEach { (where, text) ->
                jumpTo.findAll(text).forEach { m ->
                    val (file, anchor) = m.destructured
                    val slugs = cookbook[file]
                    when {
                        slugs == null -> out += "JUMP: $where routes to `$file#$anchor`, but " +
                            "docs/agent-cookbook/$file does not exist."
                        anchor !in slugs -> out += "JUMP: $where routes to `$file#$anchor`, but no " +
                            "heading in docs/agent-cookbook/$file has that anchor. Was it renamed?"
                    }
                }
            }
            return out
        }

        // Positive control, run on every execution: each arm must red on exactly its own shape,
        // and the healthy arm must stay clear. A scan that matched nothing would otherwise read as
        // a router with every link intact.
        // Family `a` is one file and family `b` is split by section, so both shapes count as covered.
        val goodRouter = "Read `reference/a.md` or `reference/b/s.md`. Headline `x.md#rejoin--reconnect`."
        val goodRefs = mapOf("reference/a.md" to "|row|`x.md#rejoin--reconnect`|", "reference/b/s.md" to "")
        val goodBook = mapOf("x.md" to headingSlugs(listOf("# Title", "## Rejoin & reconnect", "```", "## Fenced", "```")))
        val fam = setOf("a", "b")
        val controls = listOf(
            "healthy" to (failures(goodRouter, goodRefs, goodBook, fam) to null),
            "dangling" to (failures("$goodRouter `reference/a/t.md`", goodRefs, goodBook, fam) to "DANGLING"),
            "orphan" to (failures(goodRouter, goodRefs + ("reference/b/u.md" to ""), goodBook, fam) to "ORPHAN"),
            "no family" to (failures("$goodRouter `reference/zz.md`", goodRefs + ("reference/zz.md" to ""), goodBook, fam) to "FAMILY: `reference/"),
            "family with no reference" to (failures(goodRouter, goodRefs, goodBook, fam + "c") to "FAMILY: family `c`"),
            "missing anchor" to (failures(goodRouter, goodRefs + ("reference/a.md" to "`x.md#gone`"), goodBook, fam) to "JUMP"),
            "fenced heading" to (failures(goodRouter, goodRefs + ("reference/a.md" to "`x.md#fenced`"), goodBook, fam) to "JUMP"),
            "missing page" to (failures(goodRouter, goodRefs + ("reference/a.md" to "`y.md#rejoin--reconnect`"), goodBook, fam) to "JUMP"),
        ) + syncControls
        val controlMisses = controls.mapNotNull { (name, case) ->
            val (got, expected) = case
            val ok = if (expected == null) got.isEmpty() else got.size == 1 && got[0].startsWith(expected)
            if (ok) null else "$name — expected ${expected ?: "no failure"}, got $got"
        }
        if (controlMisses.isNotEmpty()) {
            error(
                "verifySkillReferences disagrees with its own positive control, so its verdict on " +
                    "the skill means nothing in either direction:\n  " + controlMisses.joinToString("\n  "),
            )
        }

        if (!skillFile.isFile) error("${skillFile.name}: missing skill file.")
        val router = skillFile.readText()
        // One walk; the reference set and the sync entries are both views of it.
        val entries = SkillDirectory.files(skillDir)
        val refs = entries.filter { it.regular && it.path.startsWith("reference/") }
            .associate { it.path to it.text.orEmpty() }
        val cookbook = cookbookDir.listFiles { f -> f.isFile && f.name.endsWith(".md") }.orEmpty()
            .associate { it.name to headingSlugs(it.readLines()) }
        val families = rulesDir.listFiles { f -> f.isFile && f.name.endsWith(".md") }.orEmpty()
            .map { it.name.removeSuffix(".md") }.toSet()
        val found = syncFailures(entries) + failures(router, refs, cookbook, families)
        if (found.isNotEmpty()) {
            error(
                "kuilt-primitives routes that lead nowhere (#3601):\n  " + found.joinToString("\n  "),
            )
        }
        val jumps = (listOf(router) + refs.values).sumOf { jumpTo.findAll(it).count() }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${refs.size} reference file(s), all named by SKILL.md; $jumps Jump-to anchor(s) resolve; " +
                "${entries.size} file(s) fit the consumer sync; positive control agreed on all ${controls.size} arms\n",
        )
    }
}

val verifyModuleTable by tasks.registering {
    group = "verification"
    description = "Fails if a :kuilt-* module has no row in AGENTS.md's module table or docs/modules.md (#2257)."
    val agentsMd = rootDir.resolve("AGENTS.md")
    inputs.file(agentsMd).withPropertyName("agentsMd")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The full-row inventory is held to the same module set: a second, unguarded table drifts silently.
    val modulesMd = rootDir.resolve("docs/modules.md")
    inputs.file(modulesMd).withPropertyName("modulesMd")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The other half of the verdict is the module SET, which lives in `settings.gradle.kts` and is
    // not a file this task reads. Declared as a property because without it, adding a module would
    // land on a cached green (see "Guard plumbing" above — a stamp is only safe if the inputs are
    // honest).
    //
    // RECEIPT ORDERING, for whoever re-proves that: adding a module to `settings.gradle.kts` by hand
    // does NOT reach this task — it is pre-empted at configuration time and the red is about
    // something else. Use `-PguardProbeModule=:kuilt-zzz-probe`, or prove the property from the
    // other side by removing an `include`. See "Guard plumbing" above for why, and for what the
    // probe flag does not cover.
    val modulePaths = subprojects.map { it.path }.filter { it.startsWith(":kuilt-") }.sorted()
    inputs.property("modulePaths", modulePaths)
    val stamp = layout.buildDirectory.file("verification/verify-module-table.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    doLast {
        val heading = "## Module structure & dependency direction"
        val lines = agentsMd.readLines()
        val start = lines.indexOfFirst { it.trimEnd() == heading }
        if (start < 0) {
            error(
                "AGENTS.md has no \"$heading\" section, so this guard cannot tell a listed module " +
                    "from an unlisted one and every verdict it could give would be meaningless " +
                    "(#2257). If the section was renamed, rename it here too; if the module map " +
                    "moved elsewhere, point this task at its new home.",
            )
        }
        val relativeEnd = lines.subList(start + 1, lines.size).indexOfFirst { it.startsWith("## ") }
        val end = if (relativeEnd < 0) lines.size else start + 1 + relativeEnd
        val rowName = Regex("""^\|\s*`(:kuilt-[a-z0-9-]+)`\s*\|""")
        val section = lines.subList(start, end)
        // Fenced blocks are illustration, not table. See the fence note above for the false green
        // this closes.
        fun rowsOutsideFences(source: List<String>): Set<String> {
            var inFence = false
            return source.mapNotNull { line ->
                when {
                    line.trimStart().startsWith("```") -> { inFence = !inFence; null }
                    inFence -> null
                    else -> rowName.find(line)?.groupValues?.get(1)
                }
            }.toSet()
        }
        val listed = rowsOutsideFences(section)
        // docs/modules.md carries the full rows; every row in it is a module row, so the whole
        // file is scanned, with the same fence-skipping.
        val listedInDocs = rowsOutsideFences(modulesMd.readLines())
        val docsPhantom = (listedInDocs - modulePaths.toSet()).sorted()
        if (docsPhantom.isNotEmpty()) {
            error(
                "docs/modules.md has a row for module(s) that are not in this build:\n  " +
                    docsPhantom.joinToString("\n  ") +
                    "\n  Delete the row, or fix the name if the module was renamed.",
            )
        }
        val docsMissing = modulePaths.filterNot { it in listedInDocs }
        if (docsMissing.isNotEmpty()) {
            error(
                "Module(s) are in `settings.gradle.kts` but have no row in docs/modules.md:\n  " +
                    docsMissing.joinToString("\n  ") +
                    "\n  THE FIX is one full row there, beside the one-line row in AGENTS.md.",
            )
        }

        val phantom = (listed - modulePaths.toSet()).sorted()
        if (phantom.isNotEmpty()) {
            error(
                "AGENTS.md's module table has a row for module(s) that are not in this build — a " +
                    "row describing a repo that no longer exists is worse than no row, because a " +
                    "reader trusts it (#2257):\n  " + phantom.joinToString("\n  ") +
                    "\n  Delete the row, or fix the name if the module was renamed.",
            )
        }
        val missing = modulePaths.filterNot { it in listed }
        if (missing.isNotEmpty()) {
            // The subsection names are READ from the slice, never listed here. A hand-maintained
            // inventory beside a machine-maintained one is the exact defect this guard exists to
            // end, and a hardcoded copy inside the guard is the same defect one level in — the
            // first version of this message had already lost "Contract & core".
            val sections = section.mapNotNull { Regex("""^\*\*(.+?)\*\*""").find(it)?.groupValues?.get(1) }
            error(
                "Module(s) are in `settings.gradle.kts` but have no row in AGENTS.md's \"$heading\" " +
                    "table. That table is the first thing an agent reads here, so an unlisted " +
                    "module is invisible to exactly the reader it exists for (#2257):\n  " +
                    missing.joinToString("\n  ") +
                    "\n  THE FIX is one table row, in the subsection the module belongs to (" +
                    sections.joinToString(" / ") + "), following the shape of its neighbours: " +
                    "targets, what it does, what it depends on. There is no allowlist here, " +
                    "deliberately — the table was complete when this guard landed.",
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText("ok — ${modulePaths.size} module(s) checked against AGENTS.md's table and docs/modules.md\n")
    }
}

// Guard: every `:kuilt-*` module is claimed by EXACTLY ONE `.claude/rules/<family>.md`, every glob
// in a rule file names a real module directory, and no rule file carries a code block or a citation
// marker that nothing checks (#2769).
//
// WHAT A RULE FILE IS. `.claude/rules/<family>.md` is path-scoped agent guidance: Claude Code reads
// the frontmatter `paths:` globs and loads the file only for a session touching a matching file. The
// families partition the library, so a module's conventions arrive with the module instead of being
// read out of one root `CLAUDE.md` that has outgrown a useful prompt. That makes the `paths:` lists
// a SECOND inventory of the module set, maintained by hand beside `settings.gradle.kts` — the exact
// shape `verifyModuleTable` exists for, one directory over.
//
// WHY IT NEEDS A GUARD RATHER THAN A NOTE — both halves fail SILENTLY, in opposite ways.
//
// COVERAGE. A module claimed by no family gets no family rules at all, and a module claimed by two
// gets whichever the harness resolves, with the loser's rules simply absent. Neither fails anything,
// and neither is visible from inside either file: the verdict is a set difference between an
// `include` list and several `paths:` lists in a different directory, and nobody diffs those by
// hand. Adding a module and editing a rule file are two different PRs, so the drift opens at exactly
// the review that could have closed it. The failure mode is also the worst kind for this surface —
// the session that needed the rule never learns one existed, so nothing reports it.
//
// CONTENT. A rule file is markdown that neither doc guard handles properly. A citation marker
// written here reaches `verifyDocCitations`' unscanned-citation check and reds the build — correctly,
// but with a message about doc roots that sends the author at the wrong fix. A Kotlin/Java/Swift
// FENCE is worse: `forbidUncitedDocCodeBlock` scans the README, `docs/`, `Writerside/` and every `module.md`, so
// it cannot see this directory at all, and a block here is uncited, unchecked, and read by an agent
// as current API. Both are rejected outright rather than wired into those guards, because a rule file
// has somewhere better to put a snippet: every one of them points at `docs/agent-cookbook/<family>.md`,
// which both guards do reach. The language set is `forbidUncitedDocCodeBlock`'s, for its reason —
// those are the languages whose content can drift against a compiled source here, where a `bash`
// incantation has no declaration to cite. The fence walk carries that guard's parity assertion too,
// and for the same reason: an odd number of delimiters makes the walk read later OPENING fences as
// closing ones, which is a way for this check to go quiet rather than red.
//
// WHY A GLOB MUST NAME A MODULE DIRECTORY, which is stricter than "an existing directory" and is
// what keeps a cached green honest. A guard's verdict may only be a function of its declared inputs
// (see "Guard plumbing" above), and here those are the rule files plus the module set — the latter
// declared as a property exactly the way `verifyModuleTable` declares `modulePaths`. A module's
// directory cannot go away without its `include` going away too, since Gradle refuses to configure a
// project whose directory does not exist, so "the directory this glob names still exists" is fully
// determined by that property. Admit a glob over some OTHER directory and it stops being: deleting
// `docs/agent-cookbook/` would change neither declared input, and this guard would hold a stale green
// over a glob pointing at nothing. If a family ever needs to scope a non-module path, widen this
// deliberately and declare the new directories as inputs in the SAME change — do not relax the check
// and leave the input declaration behind.
//
// The `isDirectory` probe below feeds only the WORDING of a failure the module-set check has already
// decided — "no such directory" versus "a directory, but not a module" — never the verdict. Tracing
// a scanner's value to its use before writing down what its being wrong would cost is the discipline
// the "Guard plumbing" note states; the cost here is a less precise message, not a wrong answer.
val verifyFamilyRules by tasks.registering {
    group = "verification"
    description = "Fails if a :kuilt-* module is claimed by other than exactly one .claude/rules/ " +
        "family file, or a rule file carries an unchecked citation marker or code fence (#2769)."
    // Lazily resolved rather than a configuration-time `listFiles()`, for `moduleDocFiles()`'
    // reason: the eager form records a filesystem probe as a configuration-cache input, so adding a
    // rule file costs a full task-graph recalculation instead of an ordinary input change. A
    // RELATIVE fingerprint over the tree covers both halves of what this task reads — which files
    // exist, and what is in them — so a new rule file that double-claims a module cannot land on a
    // cached green.
    val ruleFiles = fileTree(rootDir) { include(".claude/rules/*.md") }
    inputs.files(ruleFiles).withPropertyName("ruleFiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The mutation-receipt probe (#2272) is excluded from the same property
    // `kuilt-bom/build.gradle.kts` reads, never from a `:kuilt-zzz-probe` literal — one source for
    // "is this the probe" means the two exemptions cannot drift, and the receipt stays a flag with
    // no tracked edit to revert. It could not be claimed by a family even in principle:
    // `settings.gradle.kts` repoints it at `build/guard-probe`, which is gitignored, so no
    // `<module-dir>/**` glob names it and requiring one would make the documented receipt shape red
    // this guard for a reason that says nothing about it.
    val guardProbeModule = providers.gradleProperty("guardProbeModule").orNull
    // Keyed by DIRECTORY, because that is what a glob names, and derived from `projectDir` rather
    // than from the module path, because the two are not the same string for every module in this
    // build (`:demo-web` lives at `demo/web`).
    val requiredModules = subprojects
        .filter { it.path.startsWith(":kuilt-") }
        // `:kuilt-bom` is packaging — a `java-platform` with no source for a rule to govern.
        .filterNot { it.path == ":kuilt-bom" || it.path == guardProbeModule }
        .associate { it.projectDir.relativeTo(rootDir).invariantSeparatorsPath to it.path }
        .toSortedMap()
    // The other half of the verdict, per "Guard plumbing" above: without these, adding a module —
    // or deleting the directory a glob names — would land on a cached green. `declarableDirs` is
    // every subproject, not just the required set, so a family may legitimately scope `:examples`
    // or a demo module without this guard demanding a rule file for it.
    inputs.property("requiredModules", requiredModules)
    val declarableDirs = subprojects
        .map { it.projectDir.relativeTo(rootDir).invariantSeparatorsPath }
        .sorted()
    inputs.property("declarableDirs", declarableDirs)
    val stamp = layout.buildDirectory.file("verification/verify-family-rules.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val rules = ruleFiles.files.sortedBy { it.name }
        if (rules.isEmpty()) {
            error(
                "No `.claude/rules/*.md` family rule files were found, so this guard cannot tell a " +
                    "claimed module from an unclaimed one and every verdict it could give would be " +
                    "meaningless (#2769). If the rules moved, point this task at their new home; if " +
                    "they were deleted, delete this guard in the same change rather than leaving a " +
                    "green that proves nothing.",
            )
        }
        val failures = mutableListOf<String>()
        // Directory → the rule file(s) whose globs claim it, in scan order.
        val claims = linkedMapOf<String, MutableList<String>>()
        val declarable = declarableDirs.toSet()
        val citation = Regex("""<!--\s*(?:verbatim|condensed) from""")
        val listItem = Regex("""^\s*-\s*(.+?)\s*$""")
        val nextKey = Regex("""^[A-Za-z_][\w-]*:""")
        // `forbidUncitedDocCodeBlock`'s set: the languages whose content can drift against a
        // compiled source in this repo. A `bash` or `text` block has no declaration to cite and is
        // not what this half of the guard is about.
        val checkedLanguages = setOf("kotlin", "java", "swift")

        rules.forEach { file ->
            val rel = file.relativeTo(rootPath).invariantSeparatorsPath
            val lines = file.readLines()

            // ── content: nothing here may carry a citation or a code block ──
            var open = false
            lines.forEachIndexed { n, line ->
                if (citation.containsMatchIn(line)) {
                    failures += "$rel:${n + 1}: carries a `<!-- verbatim/condensed from … -->` " +
                        "citation marker. `verifyDocCitations` does not scan this directory, so the " +
                        "marker reaches its unscanned-citation check and reds the build with a " +
                        "message about doc roots — a red whose shape misdescribes the cause.\n" +
                        "  THE FIX is to move the quoted code and its marker to " +
                        "`docs/agent-cookbook/<family>.md`, which both doc guards do scan, and " +
                        "leave the rule file the prose."
                }
                val trimmed = line.trim()
                if (!trimmed.startsWith("```")) return@forEachIndexed
                if (open) {
                    open = false
                    return@forEachIndexed
                }
                open = true
                val language = trimmed.removePrefix("```").trim().substringBefore(' ').lowercase()
                if (language !in checkedLanguages) return@forEachIndexed
                failures += "$rel:${n + 1}: opens a `$language` code fence. " +
                    "`forbidUncitedDocCodeBlock` scans the README, `docs/`, `Writerside/` and every " +
                    "`module.md` — not this directory — so a block here is uncited, checked by " +
                    "nobody, and read by an agent as current API.\n" +
                    "  THE FIX is the same one: the compiled snippet belongs in " +
                    "`docs/agent-cookbook/<family>.md` under a `verbatim from` marker, which every " +
                    "rule file already points the reader at."
            }
            if (open) {
                failures += "$rel: has an odd number of ``` fence delimiters, so the walk above " +
                    "reads later OPENING fences as closing ones and stops seeing them. This check " +
                    "would go quiet rather than red, which is the failure it exists to prevent.\n" +
                    "  THE FIX is to close the block or delete the stray delimiter; the file is " +
                    "mis-rendering either way."
            }

            // ── frontmatter: the `paths:` list is this file's half of the inventory ──
            if (lines.firstOrNull()?.trimEnd() != "---") {
                failures += "$rel: has no YAML frontmatter block, so it declares no `paths:` and " +
                    "Claude Code loads it for no session at all — the file is inert.\n" +
                    "  THE FIX is a `---`-delimited block with a `paths:` list naming this " +
                    "family's module directories, following its siblings in `.claude/rules/`."
                return@forEach
            }
            val closeOffset = lines.drop(1).indexOfFirst { it.trimEnd() == "---" }
            if (closeOffset < 0) {
                failures += "$rel: opens a `---` frontmatter block that is never closed, so the " +
                    "whole file parses as frontmatter and neither its `paths:` nor its prose does " +
                    "anything.\n  THE FIX is a closing `---` line."
                return@forEach
            }
            val close = closeOffset + 1
            val pathsAt = (1 until close).firstOrNull { lines[it].trimStart().startsWith("paths:") }
            if (pathsAt == null) {
                failures += "$rel: frontmatter has no `paths:` key, so the file is scoped to " +
                    "nothing and is never loaded — and its family's modules are unclaimed, which " +
                    "is reported separately below.\n  THE FIX is a `paths:` list of " +
                    "`\"<module-dir>/**\"` entries."
                return@forEach
            }
            // A FLOW sequence (`paths: ["a/**", "b/**"]`) is valid YAML the harness would read and
            // this line-by-line walk would not — it would see an empty list and report the whole
            // family unclaimed, a red that describes the wrong thing entirely. Say what is actually
            // wrong instead, and keep the walk simple rather than growing half a YAML parser.
            if (lines[pathsAt].trimEnd().removePrefix("paths:").isNotBlank()) {
                failures += "$rel:${pathsAt + 1}: `paths:` carries its value on the key's own line. " +
                    "This guard reads the list line-by-line, so it would see no entries at all and " +
                    "report every module in the family as unclaimed — a red about the wrong thing.\n" +
                    "  THE FIX is a block list, one `  - \"<module-dir>/**\"` per line, as its " +
                    "siblings in `.claude/rules/` are written."
                return@forEach
            }
            var claimed = 0
            for (n in (pathsAt + 1) until close) {
                val raw = lines[n]
                val trimmed = raw.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                if (nextKey.containsMatchIn(raw)) break // a new top-level key ends the list
                val item = listItem.find(raw)?.groupValues?.get(1)
                if (item == null) {
                    failures += "$rel:${n + 1}: is inside the `paths:` list but is not a `- \"…\"` " +
                        "entry, so this guard cannot read it and neither, reliably, can the " +
                        "harness.\n  THE FIX is one glob per line, as `  - \"<module-dir>/**\"`."
                    continue
                }
                val glob = item.removeSurrounding("\"").removeSurrounding("'")
                if (!glob.endsWith("/**")) {
                    failures += "$rel:${n + 1}: glob `$glob` is not of the form " +
                        "`\"<module-dir>/**\"`. This guard reads these globs as the family's module " +
                        "inventory, and a shape it cannot read is a module it cannot see claimed.\n" +
                        "  THE FIX is to spell the whole module directory, `\"<module-dir>/**\"`."
                    continue
                }
                val dir = glob.removeSuffix("/**")
                if (dir !in declarable) {
                    // This probe refines the MESSAGE only; the verdict was decided by `declarable`.
                    val detail = if (rootPath.resolve(dir).isDirectory) {
                        "names `$dir`, which exists but is not a module in this build"
                    } else {
                        "names `$dir`, which is not a directory in this repo"
                    }
                    failures += "$rel:${n + 1}: glob $detail. A glob over a path this build does " +
                        "not know is scoped to nothing once the path moves, and nothing would red " +
                        "when it does — the module set is a declared input of this task, an " +
                        "arbitrary directory is not.\n" +
                        "  THE FIX is to name a module directory. If a family genuinely needs to " +
                        "scope a non-module path, widen this guard and declare that directory as " +
                        "an input in the same change."
                    continue
                }
                claims.getOrPut(dir) { mutableListOf() } += rel
                claimed++
            }
            if (claimed == 0) {
                failures += "$rel: `paths:` declares no usable glob, so the file is loaded for no " +
                    "session.\n  THE FIX is at least one `\"<module-dir>/**\"` entry."
            }
        }

        val duplicated = claims.filterValues { it.size > 1 }
        if (duplicated.isNotEmpty()) {
            failures += duplicated.entries.sortedBy { it.key }.map { (dir, files) ->
                // One file listing the same glob twice is a different fault from two families
                // claiming the same module, and "claimed by 2 rule files — session.md, session.md"
                // reads as a bug in this guard rather than in the file. Same red, honest shape.
                val distinct = files.distinct().sorted()
                if (distinct.size == 1) {
                    "${distinct.single()} lists `$dir` ${files.size} times in one `paths:` block. " +
                        "The duplicate claims nothing extra and hides whether a second family was " +
                        "meant to own the module.\n  THE FIX is to delete the repeated line."
                } else {
                    "`$dir` is claimed by ${distinct.size} rule files — ${distinct.joinToString(", ")}. " +
                        "A session editing that module gets whichever the harness resolves, and the " +
                        "other file's rules are simply absent with nothing reporting it.\n" +
                        "  THE FIX is to delete the glob from all but the one family that owns the " +
                        "module, and if that is genuinely ambiguous, to say so in both files' prose."
                }
            }
        }
        val unclaimed = requiredModules.filterKeys { it !in claims }
        if (unclaimed.isNotEmpty()) {
            // The family names are READ from the files, never listed here, for the reason
            // `verifyModuleTable` reads its subsection names out of the table: a hand-kept
            // inventory inside the guard is the same defect the guard exists to end.
            val families = rules.map { it.name.removeSuffix(".md") }.sorted()
            failures += unclaimed.entries.sortedBy { it.key }.map { (dir, path) ->
                "$path (`$dir/`) is in `settings.gradle.kts` but no `.claude/rules/*.md` `paths:` " +
                    "list claims it, so a session editing it is handed no family rules at all — " +
                    "and never learns there were any.\n" +
                    "  THE FIX is one `  - \"$dir/**\"` line in whichever family owns it (" +
                    families.joinToString(" / ") + "), added in the same PR as the module. There " +
                    "is no allowlist here, deliberately — the families were complete when this " +
                    "guard landed."
            }
        }

        if (failures.isNotEmpty()) {
            error(
                "Agent-facing family rule files are inconsistent with this build (#2769):\n\n" +
                    failures.joinToString("\n\n") + "\n",
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${requiredModules.size} module(s) each claimed by exactly one of " +
                "${rules.size} family rule file(s)\n",
        )
    }
}

// Walks Kotlin type declarations and their SUPERTYPE LISTS, for `verifySeamHarnessCoverage` below.
// Same `object` rationale as `KotlinCodeScanner`, whose output it consumes: the caller invokes it
// from inside `doLast`, where a script-level function reference would capture the unserializable
// `Build_gradle` instance.
//
// WHY A WALK AND NOT A REGEX. A class *implements* an interface through its supertype list, and the
// interface's name also appears in imports, KDoc, parameter types, property types and return types
// — so `git grep "Seam"` over-reports by an order of magnitude, and `git grep ": Seam"` under-reports
// (it misses `: Seam by inner`, a trailing-comma constructor whose `) : Seam {` sits on its own line,
// a qualified `: us.tractat.kuilt.core.Seam`, and every INDIRECT implementor). The supertype list is
// a bracket-structured region — from the type-name to the body brace, minus the primary constructor
// and the type parameters — so it is walked with depth counters, the same choice
// `RunTestTimeoutScanner` makes for an argument list and for the same reason.
//
// EVERY keyword occurrence produces a record, including object EXPRESSIONS (`object : Seam { … }`,
// name `null`). That is deliberate rather than thorough: an anonymous implementation is exactly the
// shape that would slip past a name-keyed registry, so the caller has to see it and decide, not
// silently not-see it.
//
// WHAT IT DOES NOT RESOLVE, since the guard's honesty rests on this being stated: names are matched
// as SIMPLE names, with no import/package resolution and no typealias expansion. So an `import … as`
// alias, or a `typealias` in the supertype position, reads as an unrelated type and its implementor
// is MISSED; and two same-named types in different packages are conflated, which can over-report. The
// tree today contains neither shape for `Seam` (checked when this landed), the conflation direction
// fails safe (a spurious row is visible and deletable), and the alias direction is the residual
// false-negative this guard cannot close by construction — closing it needs a compiler front end,
// not a source scan.
object KotlinTypeGraph {

    /**
     * One `class`/`interface`/`object` occurrence: its [name] (`null` for an object *expression*),
     * its 1-based [line], and the SIMPLE names in its supertype list.
     */
    data class Decl(val name: String?, val line: Int, val supertypes: List<String>)

    // `:` is in the lookbehind so `Foo::class` is not read as a declaration. `.` for the same reason.
    private val KEYWORD = Regex("""(?<![A-Za-z0-9_.:])(?:class|interface|object)(?![A-Za-z0-9_])""")

    /** Every declaration in already-[KotlinCodeScanner.stripNonCode]-ed [code], in source order. */
    fun declarations(code: String): List<Decl> {
        val out = mutableListOf<Decl>()
        for (m in KEYWORD.findAll(code)) {
            var p = m.range.last + 1
            while (p < code.length && code[p].isWhitespace()) p++
            val nameEnd = identifierEnd(code, p)
            val named = nameEnd > p
            // `companion object : Foo` has no written name but is not anonymous — it is `Companion`.
            val name = if (named) code.substring(p, nameEnd) else companionName(code, m.range.first)
            val headerFrom = if (named) nameEnd else p
            out += Decl(name, lineOf(code, m.range.first), supertypesFrom(code, headerFrom))
        }
        return out
    }

    /** Exclusive end of the identifier starting at [start], or [start] when there is none. */
    private fun identifierEnd(code: String, start: Int): Int {
        if (start >= code.length) return start
        if (!(code[start].isLetter() || code[start] == '_')) return start
        var i = start + 1
        while (i < code.length && (code[i].isLetterOrDigit() || code[i] == '_')) i++
        return i
    }

    /** `"Companion"` when the keyword at [at] is preceded by the `companion` soft keyword. */
    private fun companionName(code: String, at: Int): String? {
        var i = at - 1
        while (i >= 0 && code[i].isWhitespace()) i--
        val end = i + 1
        while (i >= 0 && (code[i].isLetterOrDigit() || code[i] == '_')) i--
        return if (end > i + 1 && code.substring(i + 1, end) == "companion") "Companion" else null
    }

    private fun lineOf(code: String, index: Int): Int = code.take(index).count { it == '\n' } + 1

    private fun supertypesFrom(code: String, from: Int): List<String> {
        val colon = supertypeColon(code, from) ?: return emptyList()
        val raw = code.substring(colon + 1, supertypeListEnd(code, colon + 1))
        // A `where` clause constrains type PARAMETERS; it is not part of the supertype list.
        val list = WHERE.find(raw)?.let { raw.substring(0, it.range.first) } ?: raw
        return splitTopLevel(list).mapNotNull(::headType)
    }

    private val WHERE = Regex("""(?<![A-Za-z0-9_])where(?![A-Za-z0-9_])""")

    /**
     * Index of the `:` opening the supertype list, or `null` when the declaration has none.
     *
     * Depth-tracked so a constructor parameter's own `:` (inside parens) and a type-parameter bound's
     * (inside angle brackets) are both skipped — those are the two `:`s that precede the one we want.
     */
    private fun supertypeColon(code: String, from: Int): Int? {
        var i = from
        var paren = 0
        var angle = 0
        var brack = 0
        while (i < code.length) {
            when (code[i]) {
                '(' -> paren++
                ')' -> paren--
                '[' -> brack++
                ']' -> brack--
                '<' -> if (paren == 0 && brack == 0) angle++
                '>' -> if (paren == 0 && brack == 0 && angle > 0) angle--
                '{' -> if (paren == 0 && brack == 0 && angle == 0) return null
                ':' -> if (paren == 0 && brack == 0 && angle == 0) return i
                '\n' -> if (paren == 0 && brack == 0 && angle == 0) {
                    // A header ends at a newline unless the next line plainly continues it. `class
                    // Foo(val a: Int)` with no body and no supertypes is the common case here.
                    val j = nextNonSpace(code, i + 1) ?: return null
                    if (code[j] != ':' && code[j] != '(' && code[j] != '{' && code[j] != '<') return null
                    i = j
                    continue
                }
                else -> Unit
            }
            i++
        }
        return null
    }

    /** Exclusive end of the supertype list that starts at [from] (just after its `:`). */
    private fun supertypeListEnd(code: String, from: Int): Int {
        var i = from
        var paren = 0
        var angle = 0
        var brack = 0
        while (i < code.length) {
            when (code[i]) {
                '(' -> paren++
                ')' -> paren--
                '[' -> brack++
                ']' -> brack--
                '<' -> if (paren == 0 && brack == 0) angle++
                '>' -> if (paren == 0 && brack == 0 && angle > 0) angle--
                '{' -> if (paren == 0 && brack == 0 && angle == 0) return i
                '\n' -> if (paren == 0 && brack == 0 && angle == 0 && !continues(code, from, i)) return i
                else -> Unit
            }
            i++
        }
        return code.length
    }

    /** True when the supertype list started at [from] carries on past the newline at [at]. */
    private fun continues(code: String, from: Int, at: Int): Boolean {
        if (code.substring(from, at).isBlank()) return true // `: \n    Seam` — nothing consumed yet
        var k = at - 1
        while (k >= from && (code[k] == ' ' || code[k] == '\t')) k--
        if (k >= from && (code[k] == ',' || code[k] == ':')) return true
        val j = nextNonSpace(code, at + 1) ?: return false
        if (code[j] == ',' || code[j] == '{') return true
        return code.startsWith("by ", j) || code.startsWith("where ", j)
    }

    private fun nextNonSpace(code: String, from: Int): Int? {
        var j = from
        while (j < code.length && code[j].isWhitespace()) j++
        return if (j < code.length) j else null
    }

    private fun splitTopLevel(list: String): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var depth = 0
        for (c in list) {
            when (c) {
                '(', '<', '[' -> depth++
                ')', '>', ']' -> depth--
                else -> Unit
            }
            if (c == ',' && depth == 0) {
                out += cur.toString()
                cur.clear()
            } else {
                cur.append(c)
            }
        }
        if (cur.isNotBlank()) out += cur.toString()
        return out
    }

    /** `Seam` from `us.tractat.kuilt.core.Seam by inner`, `Foo` from `Foo<T>(arg)`. */
    private fun headType(entry: String): String? {
        val t = entry.trim()
        var i = 0
        while (i < t.length && (t[i].isLetterOrDigit() || t[i] == '_' || t[i] == '.')) i++
        val qualified = t.substring(0, i)
        return qualified.substringAfterLast('.').ifEmpty { null }
    }

    /** Every name in [seeds]' transitive subtype closure over [supertypes], seeds included. */
    fun closureOf(seeds: Set<String>, supertypes: Map<String, Set<String>>): Set<String> {
        val reached = seeds.toMutableSet()
        var grew = true
        while (grew) {
            grew = false
            supertypes.forEach { (name, parents) ->
                if (name !in reached && parents.any { it in reached }) {
                    reached += name
                    grew = true
                }
            }
        }
        return reached
    }
}

// Guard: every production `Seam` implementation is ENUMERATED in `docs/seam-harness-coverage.md`,
// against either the conformance harness that drives it or an opt-out carrying a reason (#1871).
//
// ── WHAT THIS PROVES, AND — READ THIS FIRST — WHAT IT DOES NOT ──────────────────────────────────
// It proves ENUMERATION COMPLETENESS: no production `Seam` implementation is absent from the
// registry, and no registry row names a seam or a harness that no longer exists.
//
// It does NOT prove COVERAGE. Nothing here checks that the harness a row names actually exercises
// the seam it is written beside. A row mapping `NearbySeam` to `TcpConformanceTest` is a lie this
// guard passes without comment. The mapping is a human assertion, reviewed like any other prose.
//
// That boundary is the whole design, not a shortcoming to be fixed later. "Is seam X covered by some
// harness?" is not statically decidable here: `SeamConformanceSuite` drives seams through a `Loom`,
// so nothing in the source says `InMemoryLoomConformanceTest` exercises `InMemorySeam` — the harness
// builds a `Loom`, and which `Seam` implementation falls out is a runtime fact of `weave`. A guard
// that CLAIMED to detect coverage would be a stronger reassurance than it could pay for, and #1871
// is precisely a report of a reassuring artifact (a 6/6-correct blast-radius matrix) that was blind.
// Overstating this one would repeat that mistake with more ceremony.
//
// ── WHY THE GAP IS WORTH A GUARD AT ALL ────────────────────────────────────────────────────────
// #1859 added a new `Seam` obligation and measured its blast radius across every harness. The
// measurement was correct — and still missed two production `commonMain` seams (`TieredSeam`,
// `RoomHubSeam`) that violated both halves of the obligation, because enumerating the HARNESSES
// answers "which seams are reachable from a `Loom` that has a bound conformance subclass", not
// "which seams exist". Those two sets differ, and nothing reported the difference. #1937 bound the
// two missing harnesses; it did not make the difference visible. This does: the untested set is now
// a list somebody has to look at, and adding to it costs a written reason.
//
// ── WHY A MARKDOWN TABLE AND NOT A `mapOf` IN THIS SCRIPT ──────────────────────────────────────
// The registry's PAYLOAD is its opt-out list — the first honest count of how many production seams
// no conformance harness touches. That number only does its job if a person reads it, so it lives
// where `verifyModuleTable`'s inventory lives: in a document, as a table, diffable in a PR. A
// `mapOf` two thousand lines into a build script is an allowlist wearing a registry's clothes.
//
// The reason string is MANDATORY for an opt-out, and long enough that `n/a` cannot pass. Same
// mechanism as `forbidProductionDispatcherInTests`'s `// ALLOW-realDispatcher: <reason>`, whose
// group-1-blank case is itself a violation: a bare name on an allowlist re-hides exactly what the
// list exists to surface.
//
// ── SCOPE ──────────────────────────────────────────────────────────────────────────────────────
// Production source only, in both KMP and plain-JVM layouts (`src/*Main/`, `src/main/`) — the mirror
// of `forbidProductionDispatcherInTests`'s two test shapes. That deliberately INCLUDES the
// test-support modules' `commonMain` (`:kuilt-test`, `:kuilt-session-test`, `:kuilt-conformance`):
// `FakeSeam` and `FlakyLifecycleSeam` were fixed for a real contract violation in #1854, so a fixture
// seam is a seam. `spike/src` is added by hand because `:spike` is only in the build under
// `-PincludeSpike`, and a guard whose reach depends on a flag is a guard with a hole in it.
//
// The harness side scans TEST source for the transitive subclasses of `SeamConformanceSuite`, and of
// `SingleSeamConformanceSuite` for the wrappers that no `Loom` weaves (#2439); the
// ANONYMOUS harnesses (`object : SeamConformanceSuite()` inside the suite's own meta-tests) have no
// name to cite and are correctly absent from it. So `git grep ": SeamConformanceSuite"` always
// over-reports what this task sees — object expressions and factory-function return types match the
// same string. Compare NAMED `class … : SeamConformanceSuite()` declarations against the registry,
// never the raw hit count (a literal here rotted once already, and nothing failed when it did).
//
// The transitive closure there is deliberate but has one known friction, stated before it bites: an
// ABSTRACT harness base (`abstract class BaseFooConformanceTest : SeamConformanceSuite()`, subclassed
// twice) lands in the set alongside its subclasses, so the cited-by-no-row check would want all three
// named. Nothing in the tree has that shape today; when something does, cite them all — the extra
// names are true, and narrowing the closure to leaf classes would let a base that drives a seam its
// subclasses do not go unattributed.
val verifySeamHarnessCoverage by tasks.registering {
    group = "verification"
    description = "Fails if a production Seam implementation has no row in docs/seam-harness-coverage.md (#1871)."
    val srcRoots = (subprojects.map { it.projectDir.resolve("src") } + rootDir.resolve("spike/src")).distinct()
    val productionSources = kotlinSourcesIn(srcRoots, listOf("*Main/**/*.kt", "main/**/*.kt"))
    val harnessSources = kotlinSourcesIn(srcRoots, listOf("*Test/**/*.kt", "test/**/*.kt"))
    val registryFile = rootDir.resolve("docs/seam-harness-coverage.md")
    inputs.files(productionSources).withPropertyName("productionSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.files(harnessSources).withPropertyName("harnessSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(registryFile).withPropertyName("registry")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict is
    // a function of file NAMES (registry rows are keyed by path) and file CONTENTS only, both of which
    // a RELATIVE fingerprint captures — so a cache hit genuinely means "this exact tree was verified".
    val stamp = layout.buildDirectory.file("verification/verify-seam-harness-coverage.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val heading = "## Registry"
        // A row: | `TypeName` | `path/to/Decl.kt` | `Harness`[, `Harness`…] or none | reason |
        val row = Regex(
            """^\|\s*`([A-Za-z_][A-Za-z0-9_]*)`\s*\|\s*`([^`|]+)`\s*\|\s*([^|]*?)\s*\|\s*(.*?)\s*\|\s*$""",
        )
        val harnessCell = Regex("""`([A-Za-z_][A-Za-z0-9_]*)`""")
        // Long enough that `n/a`, `TODO`, `later` and a bare `-` cannot pass for a reason.
        val minReason = 20

        // ── The tree ────────────────────────────────────────────────────────────────────────────
        val supertypes = mutableMapOf<String, MutableSet<String>>()
        val sites = linkedMapOf<String, MutableList<Int>>() // "path#Name" -> declaration line(s)
        val siteName = mutableMapOf<String, String>()
        val anonymous = mutableListOf<Triple<String, Int, List<String>>>()
        productionSources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val rel = file.relativeTo(rootPath).invariantSeparatorsPath
            KotlinTypeGraph.declarations(KotlinCodeScanner.stripNonCode(file.readText())).forEach { d ->
                if (d.name == null) {
                    anonymous += Triple(rel, d.line, d.supertypes)
                    return@forEach
                }
                supertypes.getOrPut(d.name) { mutableSetOf() } += d.supertypes
                val key = "$rel#${d.name}"
                sites.getOrPut(key) { mutableListOf() } += d.line
                siteName[key] = d.name
            }
        }
        // One takes its seams from a `Loom`, and the other puts a wrapper that no `Loom` weaves over a seam (#2439).
        val suites = setOf("SeamConformanceSuite", "SingleSeamConformanceSuite")
        val harnessSupertypes = supertypes.mapValuesTo(mutableMapOf()) { it.value.toMutableSet() }
        val harnesses = mutableSetOf<String>()
        harnessSources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            KotlinTypeGraph.declarations(KotlinCodeScanner.stripNonCode(file.readText())).forEach { d ->
                if (d.name != null) harnessSupertypes.getOrPut(d.name) { mutableSetOf() } += d.supertypes
            }
        }
        val harnessNames = KotlinTypeGraph.closureOf(suites, harnessSupertypes)
        harnessSources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            KotlinTypeGraph.declarations(KotlinCodeScanner.stripNonCode(file.readText())).forEach { d ->
                if (d.name != null && d.name !in suites && d.name in harnessNames) {
                    harnesses += d.name
                }
            }
        }

        val seamNames = KotlinTypeGraph.closureOf(setOf("Seam"), supertypes)
        // `Seam` itself is the contract, not an implementation of it.
        val scanned = sites.keys.filter { siteName.getValue(it) != "Seam" && siteName.getValue(it) in seamNames }
            .sorted()
        val failures = mutableListOf<String>()

        // ── An unnameable implementation cannot carry a row ─────────────────────────────────────
        val anonymousSeams = anonymous.filter { (_, _, sup) -> sup.any { it in seamNames } }
        if (anonymousSeams.isNotEmpty()) {
            failures += "Anonymous `object : Seam` in PRODUCTION source. The registry is keyed by " +
                "`<path>#<TypeName>`, so an unnamed implementation cannot carry a row — and being " +
                "unregisterable is exactly how it would slip past this guard (#1871). Give it a name:" +
                anonymousSeams.joinToString("") { (path, line, sup) -> "\n    $path:$line  : ${sup.joinToString(", ")}" }
        }
        val ambiguous = scanned.filter { sites.getValue(it).size > 1 }
        if (ambiguous.isNotEmpty()) {
            failures += "Two `Seam` implementations share a simple name in ONE file, so `<path>#<Type>` " +
                "cannot identify either (#1871). Rename one:" +
                ambiguous.joinToString("") { "\n    $it  lines ${sites.getValue(it).joinToString(", ")}" }
        }

        // ── The registry ────────────────────────────────────────────────────────────────────────
        if (!registryFile.isFile) {
            error(
                "$registryFile is missing. It is the registry of every production `Seam` implementation " +
                    "and the conformance harness (or written opt-out) each one has — see #1871.",
            )
        }
        val lines = registryFile.readLines()
        val start = lines.indexOfFirst { it.trimEnd() == heading }
        if (start < 0) {
            error(
                "${registryFile.relativeTo(rootPath)} has no \"$heading\" section, so this guard cannot " +
                    "tell a registry row from an example in the prose and every verdict it could give " +
                    "would be meaningless (#1871). If the section was renamed, rename it here too.",
            )
        }
        val relativeEnd = lines.subList(start + 1, lines.size).indexOfFirst { it.startsWith("## ") }
        val end = if (relativeEnd < 0) lines.size else start + 1 + relativeEnd
        // Fenced blocks are illustration, not registry — the same false green `verifyModuleTable`
        // closes: a ```markdown block showing the row format would otherwise satisfy the guard.
        var fenced = false
        val rows = mutableListOf<List<String>>() // type, path, harnessCell, reason
        lines.subList(start, end).forEach { line ->
            when {
                line.trimStart().startsWith("```") -> fenced = !fenced
                fenced -> Unit
                else -> row.find(line)?.let { rows += it.groupValues.drop(1) }
            }
        }
        val listed = rows.associateBy { "${it[1]}#${it[0]}" }
        val duplicated = rows.groupBy { "${it[1]}#${it[0]}" }.filterValues { it.size > 1 }.keys.sorted()
        if (duplicated.isNotEmpty()) {
            failures += "Duplicate registry row(s) — one seam, one row:\n    " + duplicated.joinToString("\n    ")
        }

        val missing = scanned.filterNot { it in listed }
        if (missing.isNotEmpty()) {
            failures += "Production `Seam` implementation(s) with NO row in " +
                "${registryFile.relativeTo(rootPath)} (#1871). Nothing else in this build would ever " +
                "report that they are untested — that silence is the defect this guard exists to end:" +
                missing.joinToString("") { key ->
                    "\n    ${key.substringBefore('#')}:${sites.getValue(key).first()}  " +
                        key.substringAfter('#')
                } +
                "\n  THE FIX is one row apiece under \"$heading\", naming EITHER the " +
                "`SeamConformanceSuite` subclass that drives it — via the `Loom` its `newLoomPair` " +
                "returns — or the `SingleSeamConformanceSuite` subclass that wraps a seam in it, OR `none` plus a written reason of at least $minReason characters saying " +
                "why no harness reaches it. A reason is mandatory: a bare allowlist re-hides the very " +
                "thing this list exists to show."
        }
        val dangling = listed.keys.filterNot { it in scanned }.sorted()
        if (dangling.isNotEmpty()) {
            failures += "Registry row(s) naming a seam this build does not have — a row describing " +
                "code that no longer exists is worse than no row, because a reader trusts it. Delete " +
                "it, or fix the path/name if it moved:\n    " + dangling.joinToString("\n    ")
        }

        rows.forEach { (type, path, cell, reason) ->
            val named = harnessCell.findAll(cell).map { it.groupValues[1] }.toList()
            // Required on EVERY row, not just an opt-out. On an opt-out it is the deliverable —
            // the untested set is only useful if each entry says why. On a mapped row it is the
            // only thing a reviewer can falsify: this guard cannot tell whether the named harness
            // really weaves that seam, so the written path is what makes the claim checkable at all.
            if (reason.length < minReason) {
                failures += "`$path#$type` has no usable reason (\"$reason\"). Write at least " +
                    "$minReason characters saying how the named harness reaches this seam — or, for " +
                    "`none`, why nothing does. A bare name on a list re-hides what the list is for."
            }
            when {
                cell.trim() == "none" -> Unit
                named.isEmpty() ->
                    failures += "`$path#$type` has an unreadable harness cell (\"$cell\"): write " +
                        "`` `HarnessClassName` `` (comma-separated if several) or the bare word `none`."
                else -> named.filterNot { it in harnesses }.forEach {
                    failures += "`$path#$type` names harness `$it`, which is not a " +
                        "`SeamConformanceSuite` or `SingleSeamConformanceSuite` subclass in this tree. Renamed, deleted, or a typo — " +
                        "either way the row now asserts coverage nothing provides."
                }
            }
        }
        // A harness cited by no row means the mapping has drifted: every named subclass drives SOME
        // seam through the suite, so one attributed nowhere is a row that was never updated. This is
        // the closest thing here to a coverage check, and it is still only about the NAMES.
        val uncited = (harnesses - rows.flatMap { harnessCell.findAll(it[2]).map { m -> m.groupValues[1] } }.toSet())
            .sorted()
        if (uncited.isNotEmpty()) {
            failures += "Conformance suite subclass(es) cited by no registry row. Each one drives " +
                "some seam through the suite, so a harness attributed to nothing means the mapping has " +
                "drifted — find the seam it weaves and put it in that seam's row:\n    " +
                uncited.joinToString("\n    ")
        }

        if (failures.isNotEmpty()) {
            error(
                failures.joinToString("\n\n") + "\n\nNOTE — what a GREEN here does and does not mean: it " +
                    "means every production `Seam` implementation is ENUMERATED, and that no row names " +
                    "a seam or harness that has gone away. It does NOT mean the harness each row names " +
                    "actually exercises that seam; that mapping is a human assertion and is not checked.",
            )
        }
        val optedOut = rows.count { it[2].trim() == "none" }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${scanned.size} production Seam implementation(s) enumerated; " +
                "${scanned.size - optedOut} mapped to a harness, $optedOut opted out with a reason; " +
                "${harnesses.size} named conformance suite subclass(es)\n",
        )
    }
}

/**
 * Every `commonTest` class that produced results on one target must have produced results on every
 * other target that ran (#2185).
 *
 * ## The failure it exists for
 *
 * A `:kuilt-otel` class drove enough log volume to push one teamcity service message past the wasm
 * harness's 1 MB ceiling. Past that, the harness reports `testFailed name='overflow-message'` and
 * **the task exits 0** — the class's results are simply gone, the suite reads green on every target,
 * and nothing anywhere says one target's verdict was dropped. The tests it silently stopped running
 * were the refusal guards on the path that DELETES a user's persisted telemetry. Its loud twin
 * (#2183) fails the task with a misleading "did not discover any tests"; this is the quiet form, and
 * only the quiet form needs a guard.
 *
 * The ceiling was never per message. Kotlin's Karma reporter wrote a whole run as one stdout line,
 * so it was per **run**, and `:kuilt-session` hit it at 26 of 543 results just by growing (#3605).
 * The `kuilt.kmp-library` convention plugin now ends each message with a newline and makes every
 * Karma test task fail when the results Gradle recorded differ from those Karma reported
 * (`GenerateKarmaLineReporter`, `VerifyKarmaResultCount`). That per-task check reds locally with no
 * stand-down, so this task is now the second line on wasm. It is still the only line for a target
 * that drops a class some other way, and for every non-wasm pairing.
 *
 * ## Why the expected set comes from the XML rather than from the sources
 *
 * The obvious design — scan `src/commonTest` for `class …Test` and require each one everywhere —
 * has a large false-red surface: a class with no `@Test`, an `@Ignore`d one, an abstract suite, a
 * helper that merely ends in `Test`. Taking the expected set as the **union of what actually ran**
 * removes all of it: a class is only ever demanded from a target because a sibling target already
 * produced it. That is exactly #2185's shape, and it cannot invent an expectation of its own.
 *
 * The source scan survives only as the *classifier*: a class missing from one target fails only if
 * `src/commonTest` declares it. Anything else is a legitimately target-specific test — the four
 * `src/jvmTest` concurrency harnesses in `:kuilt-otel`, an `appleTest`-only fabric test.
 *
 * ## It compares whatever ONE invocation produced, which is why CI needs a job of its own
 *
 * `ci.yml` splits the matrix across two runners: `build-jvm` is `./gradlew build` with every
 * wasm/native test execution excluded, and `build-native` runs only those and never invokes
 * `check`. So `check`-wiring alone leaves this comparing JVM against Android in one job and
 * nothing at all in the other — **structurally vacuous on the very pairing #2185 is about**, and
 * green by construction. The `test-result-parity` job exists to fix that: both jobs already
 * upload every module's `build/test-results/` with paths preserved, so it downloads both artifacts
 * over a fresh checkout and runs this task against the reconstituted tree. The `check` wiring stays, and
 * earns its keep locally (a full `CI=1 ./gradlew build` sees every target at once) and in
 * `build-jvm` (JVM against both Android variants).
 *
 * ## Why it only runs under `CI` (or when invoked by name)
 *
 * A `--tests`-filtered local run prunes one target's results directory to the filtered class, which
 * is indistinguishable here from a silent drop — and `AGENTS.md` recommends `--tests` for exactly
 * the single-test loop. Rather than guess, it stands down unless `CI` is set or somebody asked for
 * it by name. A full local `CI=1 ./gradlew build` reproduces what CI checks.
 *
 * ## What a green here does NOT mean
 *
 * It does not mean every target ran. A target whose task never ran leaves no results directory and
 * is skipped, so this cannot catch "the whole target silently produced nothing" — that shape fails
 * loudly today (#2183) and is a different guard if it ever stops doing so. It also says nothing
 * about a class that lost *some* of its cases on one target while keeping others; the unit here is
 * the class, because that is the unit the harness drops.
 */
val verifyTestResultParity by tasks.registering {
    group = "verification"
    description = "Fails if a commonTest class produced results on one target and silently none on another (#2185)."

    // Configuration-time capture of plain serializable values only — module path, commonTest root,
    // results root. The source READ happens in `doLast`: it is ~800 files, and a guard has no
    // business doing that much I/O while the build is being configured. (A `data class` declared
    // here would also capture the script object, which the configuration cache refuses to
    // serialize — hence the Triple.)
    val classDeclaration = Regex(
        """(?m)^(?:@\w+(?:\([^)]*\))?\s*)*(?:public\s+|internal\s+|private\s+|open\s+|final\s+|data\s+)*class\s+(\w+)""",
    )
    val surfaces = subprojects.mapNotNull { module ->
        val commonTest = module.projectDir.resolve("src/commonTest/kotlin")
        if (!commonTest.isDirectory) return@mapNotNull null
        Triple(module.path, commonTest, module.layout.buildDirectory.get().asFile.resolve("test-results"))
    }

    // Ordering only, never a dependency: this task must not drag the whole multi-target test matrix
    // into a build that did not ask for it. `check` already pulls `allTests`; when it does, this
    // runs after them, and when it does not, it reads whatever the last run left and skips the rest.
    mustRunAfter(allprojects.map { it.tasks.withType(AbstractTestTask::class.java) })

    // Test results are build outputs, not sources, so a content fingerprint would be a fingerprint
    // of the very thing under inspection. The scan is a few hundred XML headers — cheaper than
    // deciding whether it can be skipped.
    outputs.upToDateWhen { false }

    val suiteName = Regex("""<testsuite\s+name="([^"]+)"""")
    // Bytes of each results XML scanned for its `<testsuite name=…>` header. It is the second line.
    // Only these bytes are READ (#3686): a stress probe's captured output once made one results XML
    // 1.3 GB, and reading the whole file to keep its first 2 KiB failed on the JVM's array-size
    // limit. A file is never loaded whole, whatever its size.
    val suiteHeaderScan = 2048
    // Test tasks that run ONE suite by design and are not a target, so they are never compared: a
    // run built to hold one class would otherwise owe every commonTest class the targets ran.
    // `:kuilt-identity`'s real-Keychain run (#3310) is one iosTest suite in a booted simulator, which
    // checks its own row count. Its `sixRulesModelCheck` (#4097) runs one jvmTest class under its own
    // timeout, and the class is in jvmTest's source set, not commonTest's. So is
    // `deviceProofGateConstruction`'s (#4132), the one task that takes every module's ABI dumps.
    // `:kuilt-heddle-coroutines`' `fairSharePoolLincheck` (#3995) and `:kuilt-core`'s
    // `peerWriterLincheck` (#4572) also run one jvmTest class each.
    val singleSuiteRuns = setOf(
        "iosSimulatorArm64RealKeychainTest",
        "sixRulesModelCheck",
        "deviceProofGateConstruction",
        "fairSharePoolLincheck",
        "peerWriterLincheck",
    )
    val ci = providers.environmentVariable("CI")
    val askedForByName = gradle.startParameter.taskNames.any { it.substringAfterLast(':') == name }
    doLast {
        if (ci.orNull.isNullOrBlank() && !askedForByName) {
            logger.lifecycle(
                "verifyTestResultParity: stood down — a --tests-filtered run prunes one target's " +
                    "results and reads as a silent drop. Set CI=1, or run the task by name.",
            )
            return@doLast
        }
        val failures = mutableListOf<String>()
        var comparedModules = 0
        var comparedClasses = 0
        // Which targets actually took part. Reported on SUCCESS, because a guard against silence
        // whose green does not say what it compared is one absent artifact away from being
        // vacuous and unfalsifiable — and it would read exactly the same either way.
        val comparedTargets = sortedSetOf<String>()
        val skippedForOneTarget = sortedMapOf<String, String>()

        surfaces.forEach { (modulePath, commonTestRoot, resultsRoot) ->
            val taskDirs = (resultsRoot.listFiles() ?: emptyArray())
                .filter { it.isDirectory && it.name !in singleSuiteRuns }
                .associateWith { dir -> dir.listFiles { f -> f.name.startsWith("TEST-") && f.extension == "xml" }.orEmpty() }
                .filterValues { it.isNotEmpty() }
            if (taskDirs.size < 2) {
                taskDirs.keys.singleOrNull()?.let { skippedForOneTarget[modulePath] = it.name }
                return@forEach
            }
            comparedModules++
            comparedTargets += taskDirs.keys.map { it.name }

            // The identifier is spelled differently on every target — `FooTest[jvm]` on the JVM,
            // `macosArm64Test.us.tractat.kuilt.otel.FooTest` on Kotlin/Native and wasm — so it is
            // normalised to the SIMPLE class name: drop a leading task-name segment, drop a
            // trailing `[variant]`, keep what is after the last dot. Two same-named classes in
            // different packages of one module would merge; that makes this weaker, never louder.
            val ran = taskDirs.mapValues { (dir, files) ->
                files.mapNotNull { file ->
                    val head = file.inputStream().use { it.readNBytes(suiteHeaderScan) }.toString(Charsets.UTF_8)
                    val suite = suiteName.find(head)?.groupValues?.get(1)
                    // Dropping a file whose header cannot be found would drop its class from this
                    // target without a word, which is the silence this guard exists to catch.
                    if (suite == null) {
                        failures += "$modulePath: no <testsuite name=…> in the first $suiteHeaderScan " +
                            "bytes of ${file.path} (${file.length()} bytes) — not a results file " +
                            "this task can read"
                    }
                    suite
                }.map { it.removePrefix("${dir.name}.").substringBefore('[').substringAfterLast('.') }.toSet()
            }
            val union = ran.values.flatten().toSet()
            comparedClasses += union.size

            // Read only once a module has something to compare — most of the repo's ~800 commonTest
            // files never reach this line in a build that ran one module's tests.
            val commonTestClasses = commonTestRoot.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file -> classDeclaration.findAll(file.readText()).map { it.groupValues[1] } }
                .toSet()

            ran.forEach { (dir, present) ->
                val missing = (union - present).filter { it in commonTestClasses }.sorted()
                if (missing.isNotEmpty()) {
                    val sawItRun = missing.associateWith { cls ->
                        ran.filterValues { cls in it }.keys.map { it.name }.sorted()
                    }
                    failures += "$modulePath: ${dir.name} produced NO results for " +
                        "${missing.size} commonTest class(es) that other targets ran:" +
                        missing.joinToString("") { "\n    $it  (ran on ${sawItRun.getValue(it).joinToString(", ")})" }
                }
            }
        }

        if (failures.isNotEmpty()) {
            error(
                failures.joinToString("\n\n") + "\n\nA target that drops a class's results and still " +
                    "exits 0 is the silent form of #2183's message-size ceiling (#2185): the suite " +
                    "reads green everywhere while one target's verdict has been thrown away. On " +
                    "wasm, the per-task result count (VerifyKarmaResultCount, #3605) should have " +
                    "failed wasmJsBrowserTest first; if it did not, find out why before anything " +
                    "else. If a class is deliberately absent from one target, it does not belong " +
                    "in src/commonTest.",
            )
        }
        // Reporting what it compared is not the same as proving it compared anything. With no
        // `test-results` under any module — an artifact that failed to download, a job whose
        // upload step was skipped, a rename of the results directory — every module takes the
        // `< 2` branch above, `comparedModules` stays 0, and this task greens while printing
        // "0 class(es) across 0 module(s)". That is the guard being one level above the silence it
        // exists to catch, and it reads identically to a clean repo. Scoped to `askedForByName`
        // because that is exactly the CI job whose whole purpose is this comparison; a `check`-
        // driven run legitimately compares nothing when only one target's tests ran.
        if (askedForByName && comparedModules == 0) {
            error(
                "verifyTestResultParity: compared NOTHING — no module had results from two or more " +
                    "targets. Invoked by name, that is a broken invocation, not a clean repo: the " +
                    "results artifacts did not reach this checkout. Check that both test-results " +
                    "artifacts downloaded into the repo root before this ran.",
            )
        }
        logger.lifecycle(
            "verifyTestResultParity: $comparedClasses class(es) across $comparedModules module(s), " +
                "over ${comparedTargets.size} target(s): ${comparedTargets.joinToString(", ")}",
        )
        // A module reduced to ONE target is invisible to this check. Named rather than counted, so
        // "wasm results never reached this job" cannot hide behind a green — it is the difference
        // between the guard passing and the guard not running.
        if (skippedForOneTarget.isNotEmpty()) {
            logger.lifecycle(
                "verifyTestResultParity: ${skippedForOneTarget.size} module(s) had only one target's " +
                    "results and were NOT compared: " +
                    skippedForOneTarget.entries.joinToString(", ") { "${it.key} (${it.value})" },
            )
        }
    }
}

// Guard: a production `MutableStateFlow<SeamState>` must be a `SeamStateGate` (#2627, part of #1803).
//
// A seam's lifecycle is published through one flow, and the close decision is a write to it. Keep
// those as two steps — read a `closed` flag, then write — and a derived write already in flight
// lands *after* the terminal `Torn` and erases it. `SeamStateGate`'s own KDoc says it outright:
// **check-a-flag-then-write IS the race**, so the `if (!closed)` that looks like the fix is the
// defect. It is not theoretical: with the hand-rolled latch restored, `BridgePeerLink` clobbered
// `Torn` in 7 of 20,000 closes and `MCSessionLink` in 17 of 3,000 (#1803's receipts).
//
// #1803 records why a *general* Shape A detector is not viable — "assign a local from a locked
// block" matches 145 production sites and is the repo's mandated idiom, so the blessed remedy is
// textually identical to the defect. What it also records is the shape that IS viable, and it is
// this one: enforce the **type**, not the shape. A `SeamStateGate` and a bare
// `MutableStateFlow<SeamState>` are lexically distinct, and adopting the gate *removes the token* —
// so the fix cannot be mistaken for the defect in either direction.
//
// ── Two spellings, and why the second one is not optional ────────────────────────────────────────
// The population divides evenly between them, so a guard seeing only the obvious one would have
// reported a clean two-thirds of the repo:
//
//   private val _state = MutableStateFlow<SeamState>(SeamState.Weaving)          // type on the ctor
//   override val state: StateFlow<SeamState> = MutableStateFlow(SeamState.Woven) // type on the property
//
// `ManagedSeam` and `ServerCluster`'s `PeerlessSeam` are both written the second way. Deliberately
// NOT matched is `MutableStateFlow<Map<PlyId, SeamState>>` (`CompositeSeam`'s per-ply rollup): that
// is a map of its *plies'* states, not this seam's own lifecycle, and it has no `Torn` to lose. The
// type argument is therefore anchored — `<SeamState>` exactly, optionally qualified — rather than
// "mentions SeamState somewhere".
//
// ── The population was TEN, and is SEVEN ─────────────────────────────────────────────────────────
// Derived by running this guard with no markers in the tree — which is the only way to derive it,
// since a scanner that matches nothing produces a baseline identical to one that works. #2627
// predicted six and all six are real; the four it missed were `DelayedWovenSeam`, `FakeRoom`,
// `ControllableLoom` and `FlakyLifecycleSeam`, in `:kuilt-conformance`, `:kuilt-session-test` and
// `:kuilt-test`. Those modules' `commonMain` is production source by every mechanical definition —
// published, `explicitApi`, compiled to every target — and carving them out by module name would be
// exactly the free knob the "Guard plumbing" note warns about, so they are in scope and marked like
// everything else.
//
// Nine of the ten had a genuine argument. `FlakyLifecycleSeam` was the tenth: its marker said in as
// many words that its exemption was the weakest in the repo — "cannot lose a write HERE", resting on
// the confined single-threaded test dispatcher it happens to be driven from rather than on any local
// property of the field. #2633 swept it to a `SeamStateGate` and deleted the marker, so the
// population was NINE. `FakeRoom` went next (#3129): its "one writer" stopped being true when
// `leave` began tearing the seam too, so it became a gate and the population was EIGHT. `NwSeam` left
// differently (#4395), and the difference is the guard's own blind spot, so it is stated: its lifecycle
// now lives inside one `MutableStateFlow<NwMembership>` beside the roster, so no `<SeamState>` token
// remains for this scan to see. It is not a gate either, and its argument did not change: every writer
// takes the seam's own lock. That argument now sits on `NwSeam._membership`'s KDoc, unchecked by this
// guard. The population this scan sees is SEVEN. Every remaining member's argument is one of the five
// below. **Do not read that as a floor to defend.**
// The exemptions are individually reviewable claims, not a quota; if another one stops being true,
// sweep it and drop this number by one.
//
// ── The exemption is a marker in the source, and that is load-bearing ────────────────────────────
// `forbidProductionDispatcherInTests`' mechanism, for its reason plus one this guard cares about
// more. The reason is that a reasonless exemption is worthless: the ten flows it marks are each
// legitimately not a gate, and it is the *argument* — not the entry — that a reviewer needs. The
// extra reason is COUPLING. A baseline held in this file is a claim about source in files this PR
// does not touch, so a sibling PR adding a site lands green against its own base and reds `main`
// after the merge — the #2630 shape, which cost a red `main` the morning this was written. A marker
// lives in the same file as the site it excuses, so the offending line and its exemption can never
// be split across two PRs.
//
// WHAT IT CANNOT SEE, stated rather than left to be discovered: a flow reached through a typealias
// or built by a helper, and any owner that is not spelled with the `MutableStateFlow` token at all.
// It buys the obvious case. The out-of-tree fabric — the actor that hand-rolled this latch four
// times — is not reachable from here at all; that is what the `kuilt-primitives` route and
// `SeamConformanceSuite.stateStaysTornAfterClose` are for (#2628).
//
// The stale direction is checked too, for `verifyModuleTable`'s reason: a marker whose site has
// been swept to a `SeamStateGate` is a claim about code that is no longer there, and it would
// silently excuse whatever next lands on that line.
val forbidBareSeamStateFlow by tasks.registering {
    group = "verification"
    description =
        "Fails if a production class owns a bare MutableStateFlow<SeamState> instead of a SeamStateGate (#2627)."
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") }, "*Main/**/*.kt")
    inputs.files(sources).withPropertyName("kotlinProductionSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a pure function of file contents — there is no allowlist, the markers live in the sources
    // themselves — so a RELATIVE fingerprint hit genuinely means "this exact source was verified".
    val stamp = layout.buildDirectory.file("verification/forbid-bare-seam-state-flow.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    doLast {
        val constructedForm = Regex("""MutableStateFlow\s*<\s*(?:[A-Za-z0-9_]+\.)*SeamState\s*>""")
        val declaredForm = Regex(
            """:\s*(?:Mutable)?StateFlow\s*<\s*(?:[A-Za-z0-9_]+\.)*SeamState\s*>\s*=\s*MutableStateFlow\s*\(""",
        )
        // Group 1 is everything after the colon; blank ⇒ a reasonless marker, itself a violation.
        val marker = Regex("""//\s*ALLOW-bareSeamState:(.*)""")
        val unmarked = mutableListOf<String>()
        val reasonless = mutableListOf<String>()
        val stale = mutableListOf<String>()
        var exempt = 0
        var scanned = 0
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            if ("SeamState" !in raw && "ALLOW-bareSeamState" !in raw) return@forEach
            scanned++
            val code = KotlinCodeScanner.stripNonCode(raw)
            val rawLines = raw.lines()
            fun linesOf(hits: Sequence<MatchResult>): Set<Int> =
                hits.map { code.take(it.range.first).count { c -> c == '\n' } + 1 }.toSet()
            // Deduped: `: StateFlow<SeamState> = MutableStateFlow<SeamState>(…)` is one site, not two.
            val hits = linesOf(constructedForm.findAll(code)) + linesOf(declaredForm.findAll(code))
            // The lines a marker for THIS site may live on: the declaration itself (a trailing
            // marker) plus the contiguous run of `//` lines directly above it. Not a fixed-size
            // lookback — these reasons are paragraphs, and a one-line window would force the
            // argument out of the marker and into a neighbouring comment, where nothing checks it.
            // Contiguity is what keeps it tight: the run stops at the first line that is not a `//`
            // comment, so a marker attached to some other declaration cannot reach this one.
            fun blockOf(line: Int): List<Int> {
                val block = mutableListOf(line)
                var above = line - 1
                while (above >= 1 && rawLines.getOrElse(above - 1) { "" }.trim().startsWith("//")) {
                    block += above
                    above--
                }
                return block
            }
            val attached = mutableSetOf<Int>()
            hits.sorted().forEach { line ->
                val block = blockOf(line).also { attached += it }
                val reasons = block.mapNotNull {
                    marker.find(rawLines.getOrElse(it - 1) { "" })?.groupValues?.get(1)?.trim()
                }
                val where = "${file.relativeTo(rootPath)}:$line  " + rawLines.getOrElse(line - 1) { "" }.trim()
                when {
                    reasons.any { it.isNotEmpty() } -> exempt++
                    reasons.isNotEmpty() -> reasonless += where
                    else -> unmarked += where
                }
            }
            // Any marker NOT in one of those blocks has nothing under it.
            rawLines.forEachIndexed { index, text ->
                if (!marker.containsMatchIn(text)) return@forEachIndexed
                val at = index + 1
                if (at !in attached) stale += "${file.relativeTo(rootPath)}:$at  ${text.trim()}"
            }
        }
        if (unmarked.isNotEmpty() || reasonless.isNotEmpty() || stale.isNotEmpty()) {
            val detail = buildString {
                if (unmarked.isNotEmpty()) {
                    append("\n  ").append(unmarked.joinToString("\n  "))
                }
                if (reasonless.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-bareSeamState:` marker with an EMPTY reason is itself a ")
                    append("violation — the reason IS the exemption. Seven flows in this repo are ")
                    append("legitimately not gates and each says which of the five arguments it is ")
                    append("relying on; a blank one says only that somebody wanted the build green:\n  ")
                    append(reasonless.joinToString("\n  "))
                }
                if (stale.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-bareSeamState:` marker with no bare flow under it. The ")
                    append("site has been swept to a `SeamStateGate` (or moved), so the marker is now ")
                    append("a claim about code that is not there — and it would silently excuse ")
                    append("whatever next lands on that line. THE FIX is to delete the marker:\n  ")
                    append(stale.joinToString("\n  "))
                }
            }
            error(
                "A production class owns a bare `MutableStateFlow<SeamState>` (#2627, part of #1803).\n" +
                    "  Publishing a seam's lifecycle through a raw flow leaves the close decision and " +
                    "the flow write as two steps, so a derived write already in flight lands after the " +
                    "terminal `Torn` and erases it. Guarding the write with `if (!closed)` does NOT fix " +
                    "that — check-a-flag-then-write is the race. Measured with the hand-rolled latch " +
                    "restored: 7 of 20,000 closes clobbered in `BridgePeerLink`, 17 of 3,000 in " +
                    "`MCSessionLink`.\n" +
                    "  THE FIX is `SeamStateGate` — " +
                    "`kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/SeamStateGate.kt`, `public` " +
                    "since #2620 so a fabric in any module can reach it:\n" +
                    "      private val stateGate = SeamStateGate(SeamState.Weaving)\n" +
                    "      override val state: StateFlow<SeamState> = stateGate.state\n" +
                    "      stateGate.update(rolled)   // a derived/rollup publish; never `Torn`\n" +
                    "      stateGate.tear(reason)     // the close decision, latched single-shot\n" +
                    "  Worked examples in tree: `LinkSeam`, `MeshSeam`, `RoomHubSeam`, `TieredSeam`, " +
                    "`CompositeSeam`, `MCSessionLink`, `BridgePeerLink`.\n" +
                    "  If this flow genuinely cannot lose a write — every write under one shared lock, " +
                    "an atomic `update {}` CAS, a single-threaded target, a single writer behind a " +
                    "close-once latch, or a constant nothing retains a handle to — keep it and say " +
                    "WHICH, trailing on this line or in the comment block directly above it:\n" +
                    "      // ALLOW-bareSeamState: <why this flow cannot lose a write>" +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${sources.files.size} production source(s) scanned, $scanned read, " +
                "$exempt marked bare flow(s)\n",
        )
    }
}

// Guard: no bare `.launchIn(` in production — a pump is launched through `pumpIn` (#1803 Shape B).
//
// Shape B is "an unguarded foreign or fallible call on a long-lived pump": one throw ends the
// *pump*, permanently, rather than the operation. On Kotlin/Native it is worse than permanent — an
// unhandled coroutine exception reaches the runtime default and **aborts the process** (measured on
// #1788). `:kuilt-core`'s `pumpIn` is the remedy and it shipped; what was still missing, and is what
// this adds, is the rule that makes it unavoidable.
//
// WHY THE HELPER ALONE WAS NOT ENOUGH is recorded one level up, in `SeamStateGate`'s history: that
// remedy was correct, documented, and reachable, and four fabrics hand-rolled it anyway — three of
// them writing the exact race its own KDoc bans. `PumpIn.kt`'s KDoc says the same thing about
// itself: *"It cannot make a pump exist. Nothing stops a new site being written as a bare
// `onEach { … }.launchIn(scope)`."* This is that sentence, executable.
//
// ── Why a `.launchIn(` is the thing to look for ──────────────────────────────────────────────────
// A pump dies two ways and a hand-written `try` covers one. `flow.onEach { … }.launchIn(scope)`
// desugars to `scope.launch { flow.onEach { … }.collect() }`, so a `try` inside the `onEach` sees
// what the BODY throws and structurally cannot see a throw raised by the FLOW, which ends the flow
// and escapes the `launch`. `pumpIn` owns both halves in one call and puts the distinction in the
// signature (`PumpFailure.ITEM` / `UPSTREAM`) — plus a required `name`, without which a wedged pump
// cannot even be attributed: `launchIn` keeps the lambda out of the continuation chain, so every
// pump of this shape parks at the same frame with no kuilt frame in its stack at all (#1811).
//
// ── TWO mechanisms, because there are two different populations ──────────────────────────────────
// This is NOT the belt-and-braces it looks like; each covers a case the other gets wrong.
//
//   * A `// ALLOW-bareLaunchIn: <reason>` marker, for a site that is genuinely NOT a pump — a
//     bounded collection over a flow that completes, where "the pump dies" is not a failure mode.
//     Unlike `!!` (which `forbidNotNullAssertionInUnresolvedSource` gives no hatch at all, because it
//     is never right), a bare `launchIn` sometimes IS right, so a hatch has to exist or the next
//     correct site has nowhere to go but the baseline.
//   * A per-file COUNT ratchet, for the migration debt below. These are not exempt, they are
//     unswept — and writing "reason: not migrated yet" into a marker would permanently bless them,
//     which is the opposite of what a debt record should do. A count only ever moves down.
//
// Ratchet semantics are `forbidNotNullAssertionInUnresolvedSource`'s, and so are its reasons: a file
// ALLOWLIST would exempt the file with the MOST pumps — the one whose local convention is teaching
// the next contributor. Sweep a file all-or-none and delete its entry. A DECREASE is tolerated (a
// half-swept file must not red-light the branch doing the sweeping); a DANGLING key — one naming a
// file no longer in scope — is not, because it would grandfather whatever next lands on that path.
//
// THE HOLE IN ANY COUNT RATCHET, stated rather than left to be found: the two mechanisms interact.
// A marker subtracts its site from the file's count, so markering one baselined site frees a slot
// for a new unmarked one and the file stays at its number. `forbidNotNullAssertionInUnresolvedSource`
// has the same hole in its own shape (sweep one `!!`, add one), and for the same reason: failing on a
// DECREASE would red-light the branch doing the sweeping. It is not closed here on purpose — the
// machinery to close it would have to distinguish "swept" from "traded", which needs the baseline to
// carry line identities rather than a count, and a baseline that specific goes stale on every
// reformat. What DOES close it is the thing already required: a marker's reason has to be "this flow
// completes", so a marker over a real pump is a false statement a reviewer can see, not a silent
// exemption.
//
// ⚠ THE RATCHET IS A CLAIM ABOUT FILES THIS PR DOES NOT TOUCH, which is the #2630 coupling: a
// sibling PR adding a `.launchIn(` to a baselined file is green against its own base, has zero file
// overlap with this one, and reds `main` on merge. `forbidBareSeamStateFlow` above avoids this
// entirely by keeping its exemptions in the source; this guard cannot, for the reason in the second
// bullet. So the baseline is the coupled half, deliberately, and the remedy is sequencing rather
// than machinery — rebase a long-lived branch onto this before merging it.
//
// WHAT IT CANNOT SEE: a pump launched as a bare `scope.launch { flow.collect { … } }`, which is the
// same defect spelled without the token. #1803 sizes the missing rule as "no bare `launchIn` outside
// a pump helper" and that is what this is; the `launch { collect }` spelling stays uncovered, and is
// worth saying out loud rather than leaving for someone to discover as a hole.
val forbidBareLaunchIn by tasks.registering {
    group = "verification"
    description = "Fails on a bare .launchIn( in production source — a long-lived pump goes through pumpIn (#1803)."
    val sources = kotlinSourcesIn(subprojects.map { it.projectDir.resolve("src") }, "*Main/**/*.kt")
    inputs.files(sources).withPropertyName("kotlinProductionSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // See "Guard plumbing" above: the stamp is what makes UP-TO-DATE possible (#1827). The verdict
    // is a function of file PATHS (the baseline keys) and CONTENTS, both captured by a RELATIVE
    // fingerprint.
    val stamp = layout.buildDirectory.file("verification/forbid-bare-launch-in.ok")
    outputs.file(stamp)
    outputs.cacheIf { true }
    val rootPath = rootDir
    // The baseline MUST stay a literal here. Per "Guard plumbing" above it is covered by the cache
    // key only because it is folded into the task-action implementation hash; moving it to
    // `gradle.properties` or a resource would silently drop it out and reintroduce the stale-green
    // class the stamps were made safe against. Entries are paths relative to the root; counts are
    // what the scanner reported when this guard landed. Regenerate with the scanner, never by hand.
    //
    // TWENTY sites across eleven files — measured by running this guard with the map emptied, not
    // taken from #1803, whose body says 26 and whose STATUS block says 24. Both of those count raw
    // `.launchIn(` occurrences including the four in PROSE: `PumpIn.kt`'s own KDoc names the token
    // three times (it is the rule's subject) and `CompositeSeam` once. This scanner reads
    // `KotlinCodeScanner.stripNonCode` output, so a token in a comment is not a site — which is why
    // the number is lower than both, and why re-deriving it was the right move rather than trusting
    // either figure.
    val baseline = mapOf(
        "demo/shared/src/commonMain/kotlin/us/tractat/kuilt/demo/PatchworkSession.kt" to 1,
        "kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/TieredSeam.kt" to 4,
        "kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/composite/CompositeSeam.kt" to 1,
        "kuilt-quilter/src/commonMain/kotlin/us/tractat/kuilt/quilter/FugueGcCoordinator.kt" to 1,
        "kuilt-quilter/src/commonMain/kotlin/us/tractat/kuilt/quilter/MovableTreeGcCoordinator.kt" to 1,
        "kuilt-quilter/src/commonMain/kotlin/us/tractat/kuilt/quilter/Quilter.kt" to 2,
        "kuilt-quilter/src/commonMain/kotlin/us/tractat/kuilt/quilter/RgaGcCoordinator.kt" to 1,
        "kuilt-warp/src/commonMain/kotlin/us/tractat/kuilt/warp/BobbinExchange.kt" to 1,
        "kuilt-warp/src/commonMain/kotlin/us/tractat/kuilt/warp/WarpNode.kt" to 5,
    )
    doLast {
        val bareLaunchIn = Regex("""\.\s*launchIn\s*\(""")
        // Group 1 is everything after the colon; blank ⇒ a reasonless marker, itself a violation.
        val marker = Regex("""//\s*ALLOW-bareLaunchIn:(.*)""")
        val found = sortedMapOf<String, List<Int>>()
        val reasonless = mutableListOf<String>()
        val stale = mutableListOf<String>()
        var exempt = 0
        sources.files.sortedBy { it.invariantSeparatorsPath }.forEach { file ->
            val raw = file.readText()
            if ("launchIn" !in raw && "ALLOW-bareLaunchIn" !in raw) return@forEach
            val path = file.relativeTo(rootPath).invariantSeparatorsPath
            val code = KotlinCodeScanner.stripNonCode(raw)
            val rawLines = raw.lines()
            val hits = bareLaunchIn.findAll(code)
                .map { code.take(it.range.first).count { c -> c == '\n' } + 1 }
                .toSet()
            // Same attachment rule as `forbidBareSeamStateFlow`: the call's own line plus the
            // contiguous `//` run directly above it. Contiguity is what keeps a marker from
            // reaching past its own declaration.
            fun blockOf(line: Int): List<Int> {
                val block = mutableListOf(line)
                var above = line - 1
                while (above >= 1 && rawLines.getOrElse(above - 1) { "" }.trim().startsWith("//")) {
                    block += above
                    above--
                }
                return block
            }
            val attached = mutableSetOf<Int>()
            val unexcused = hits.sorted().filter { line ->
                val block = blockOf(line).also { attached += it }
                val reasons = block.mapNotNull {
                    marker.find(rawLines.getOrElse(it - 1) { "" })?.groupValues?.get(1)?.trim()
                }
                when {
                    reasons.any { it.isNotEmpty() } -> { exempt++; false }
                    reasons.isNotEmpty() -> {
                        reasonless += "$path:$line  " + rawLines.getOrElse(line - 1) { "" }.trim()
                        false
                    }
                    else -> true
                }
            }
            if (unexcused.isNotEmpty()) found[path] = unexcused
            rawLines.forEachIndexed { index, text ->
                if (!marker.containsMatchIn(text)) return@forEachIndexed
                val at = index + 1
                if (at !in attached) stale += "$path:$at  ${text.trim()}"
            }
        }
        val scannedPaths = sources.files.map { it.relativeTo(rootPath).invariantSeparatorsPath }.toSet()
        val dangling = baseline.keys.filterNot { it in scannedPaths }
        if (dangling.isNotEmpty()) {
            error(
                "The `.launchIn(` baseline grandfathers file(s) this guard no longer scans:\n    " +
                    dangling.sorted().joinToString("\n    ") +
                    "\n  Deleted, renamed, or moved out of a `*Main/` source set — either way the entry " +
                    "is a claim about a file that is not there, and it would silently grandfather a NEW " +
                    "file that later lands on the same path.\n" +
                    "  THE FIX is to delete the entry (or re-key it to the new path with the count this " +
                    "scanner reports).",
            )
        }
        val regressions = found.filter { (path, hits) -> hits.size > (baseline[path] ?: 0) }
        if (regressions.isNotEmpty() || reasonless.isNotEmpty() || stale.isNotEmpty()) {
            val detail = buildString {
                regressions.forEach { (path, hits) ->
                    val was = baseline[path]
                    val from = if (was == null) "no baseline (this file is new to the ratchet)" else "baseline $was"
                    append("\n  $path — $from, now ${hits.size}\n    line(s): ${hits.joinToString(", ")}")
                }
                if (reasonless.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-bareLaunchIn:` marker with an EMPTY reason is itself a ")
                    append("violation — the reason IS the exemption, and the only reason that works is ")
                    append("\"this flow completes, so there is no pump to lose\". \"Not migrated yet\" is ")
                    append("not an exemption; that is what the ratchet is for:\n  ")
                    append(reasonless.joinToString("\n  "))
                }
                if (stale.isNotEmpty()) {
                    append("\n\n  An `// ALLOW-bareLaunchIn:` marker with no `.launchIn(` under it. The ")
                    append("site has been migrated to `pumpIn` (or moved), so the marker is now a claim ")
                    append("about code that is not there — and it would silently excuse whatever next ")
                    append("lands on that line. THE FIX is to delete the marker:\n  ")
                    append(stale.joinToString("\n  "))
                }
            }
            error(
                "A bare `.launchIn(` was written in production source (#1803 Shape B).\n" +
                    "  `flow.onEach { … }.launchIn(scope)` desugars to " +
                    "`scope.launch { flow.onEach { … }.collect() }`, so a `try` in the body sees what the " +
                    "BODY throws and structurally cannot see a throw raised by the FLOW — that one ends " +
                    "the flow and escapes the launch. A pump has no restart and no backstop, so either " +
                    "throw kills it PERMANENTLY, and on Kotlin/Native an unhandled coroutine exception " +
                    "reaches the runtime default and aborts the PROCESS (#1788).\n" +
                    "  THE FIX is `pumpIn` — " +
                    "`kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/PumpIn.kt`, `public` in " +
                    "`:kuilt-core`, which owns both halves in one call:\n" +
                    "      flow.pumpIn(\n" +
                    "          scope = scope,\n" +
                    "          onFailure = { phase, failure ->\n" +
                    "              logger.warn(failure) { \"pump failed: \$phase\" }\n" +
                    "              PumpVerdict.CONTINUE   // or STOP, if items build on each other\n" +
                    "          },\n" +
                    "          name = \"composite-ply-peers[\$plyId]\",   // distinct PER INSTANCE, not per site\n" +
                    "      ) { item -> … }\n" +
                    "  `onFailure` and `name` are required, not defaulted: a pump that absorbs in silence " +
                    "is what this defect class is made of, and an anonymous pump is one whose death " +
                    "cannot be attributed in a coroutine dump (#1811). `onFailure`'s `PumpVerdict` is how " +
                    "a pump stops itself — never by cancelling the Job `pumpIn` returns (#2829).\n" +
                    "  If this flow COMPLETES — a bounded collection, where there is no long-lived pump " +
                    "to lose — say so, trailing on this line or in the comment block directly above it:\n" +
                    "      // ALLOW-bareLaunchIn: <why this flow terminates>\n" +
                    "  Do NOT raise the baseline in `build.gradle.kts`: it is a per-file COUNT ratchet " +
                    "over the sites that predate this guard, and a file already over baseline is not an " +
                    "excuse to add one more. Sweep the file all-or-none and delete its entry." +
                    detail,
            )
        }
        val out = stamp.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            "ok — ${sources.files.size} production source(s) scanned, ${found.size} file(s) at or " +
                "below baseline (${found.values.sumOf { it.size }} unswept sites), $exempt marked\n",
        )
    }
}

// #2639: exact probe membership plus a bounded lexical timing backstop. Types cannot
// prove absence of timing inside arbitrary test lambdas/callees; the script records
// that limit and runs positive controls before checking the tree. No cached stamp:
// source membership and the fixtures are checked on every invocation.
tasks.register<Exec>("verifyCapabilityProbeManifest") {
    group = "verification"
    description = "Check gating probe membership, visible budgets, and policy fixtures."
    workingDir(rootDir)
    commandLine("python3", ".github/scripts/capability-probes.py", "--self-test")
}

// The marks in every committed `api/wire/<module>.wire`, the golden vectors, and the comparison of both with every
// release from the floor on (#4572). A kuilt from the floor on shares rooms with every later one, so after that release
// a fixed type may not change, a growing one may only gain optional fields, and an open one may also gain kinds.
// `checkWireFormats` keeps the files true to the code, one module at a time; this reads the files alone. The rules and
// their positive controls are in `:kuilt-wire-dump`'s tests.
//
// Until somebody tags the floor there is nothing to compare with, and the task says so. ci.yml fetches the releases, so
// the comparison starts by itself. A `kuiltFloor` without a tag fails once a release has had a floor. To raise the
// floor, release it and then change `kuiltFloor`. That this task and `checkWireFormats` run in the PR build at all is
// arm 4 of .github/scripts/abi-gate-control.sh.
val wireDump = configurations.create("wireDump") {
    isCanBeConsumed = false
    attributes { attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME)) }
}
dependencies { wireDump(project(":kuilt-wire-dump")) }
val verifyWireFormats by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Check the marks of every wire format, and what has changed since each release from the floor on."
    classpath(wireDump)
    mainClass.set("us.tractat.kuilt.wiredump.WireFormatsKt")
    args("verify", rootDir.path, "v" + providers.gradleProperty("kuiltFloor").get())
}

// Every root source-scan guard, in one task, so a run can ask for them without `check`'s compile and
// test graph. They take seconds, and the local gate in AGENTS.md runs them beside
// `jvmTest macosArm64Test`; before this, a bare `runCatching` passed that gate and went red in CI.
// `check` depends on this task rather than on the list, so a guard added here reaches both.
tasks.register("rootGuards") {
    group = "verification"
    description = "Run every root source-scan guard that `check` runs."
    dependsOn("verifyCapabilityProbeManifest")
    dependsOn("verifyTimeoutShapeHostSleep")
    dependsOn("forbidBareSeamStateFlow")
    dependsOn("forbidBareLaunchIn")
    dependsOn("verifyTestResultParity")
    dependsOn("forbidUnboundedSwatchDelivery")
    dependsOn("forbidBoltRejoiningTheLattice")
    dependsOn("forbidNotNullAssertionInUnresolvedSource")
    dependsOn("forbidLintFrontendSkew")
    dependsOn("forbidCleanGateMeasurementSkew")
    dependsOn("forbidSourcelessKmpTarget")
    dependsOn("forbidImplementationTypeInPublicApi")
    dependsOn("forbidPortProbeRebind")
    dependsOn("forbidWildcardBoundTestServer")
    dependsOn("verifyDocCitations")
    dependsOn("forbidUncitedDocCodeBlock")
    dependsOn("verifyModuleDocLinks")
    dependsOn("verifySampleLinks")
    dependsOn("verifySamplesAreRun")
    dependsOn("verifyModuleTable")
    dependsOn("verifyFamilyRules")
    dependsOn("verifySkillDescriptionBudget")
    dependsOn("verifySkillBodyBudget")
    dependsOn("verifySkillReferences")
    dependsOn("verifySeamHarnessCoverage")
    dependsOn("forbidRunCatchingCancellableUnderNonCancellable")
    dependsOn("forbidCancellationRethrowAroundBound")
    dependsOn("forbidBareRunCatching")
    dependsOn("forbidKotlinAssert")
    dependsOn("forbidProductionDispatcherInTests")
    dependsOn("forbidHashOrderedSeededDraw")
    dependsOn("forbidRuntimeSelfSkippingProbe")
    dependsOn("forbidCancellationSwallowingCatch")
    dependsOn("forbidTightRunTestTimeout")
    dependsOn("forbidUnreturnedRunTest")
    dependsOn("forbidCoroutineLaunchDuringConstruction")
    dependsOn("forbidSuspendCallUnderLock")
    dependsOn("forbidDemotedFieldTrail")
    dependsOn("verifyWireFormats")
}

// Run the guards as part of `check` (hence `build`, hence CI) in every module.
allprojects {
    tasks.matching { it.name == "check" }.configureEach {
        dependsOn(rootProject.tasks.named("rootGuards"))
    }
}

// ── Stamp invariance: changing the version stamp re-runs only what reads it (#3464) ──────────────
//
// Every snapshot publishes at `-Pversion=<line>.0-dev.<run>`, so the version is the one input that
// differs between any two publish runs. When it reached the compile tasks of every module through
// `:kuilt-base` (an `api` edge from five roots, and a `const` the JVM classpath snapshot records),
// the publish job lost its build cache and grew from 2 to 30+ minutes, and nothing said why. The
// commit SHA is the second such input: `kuilt.publish` writes it into jar manifests as
// `SCM-Revision` (#3576), and it changes on every commit.
//
// This measures the property itself rather than any one route to breaking it, so it is not a source
// scan: after a normal build, `.github/scripts/stamp-invariance.sh` runs `stampProbeTargets` again
// at a different `-Pversion` and a different `-Pkuilt.sourceRevision` (#3583), records every task
// outcome with Gradle's own reasons, and fails
// unless every selected task that actually executed is allowlisted in
// `.github/stamp-invariance-allowlist.txt` (`.github/scripts/stamp-invariance.py` has the rules). A new `api`/`implementation`
// edge, a `const`, a test runtime classpath, a generated resource, or a build-logic change that puts
// the version into a task input all show up the same way: a task that re-ran.
//
// What it selects (`kuilt.stampProbe.family`): `linux` takes every JVM/Android compilation (main
// and test), every metadata compilation, every wasm/js MAIN compilation and every JVM `Test` task;
// `apple` takes every `macosArm64` and `iosSimulatorArm64` compilation, main and test. Each is meant to be a subset of what
// the job's first pass already ran, because a task the first pass never ran has no history to be
// up to date against. The script fails on such a task too ("unmeasured"), so the selection cannot
// silently grow into a second build.
//
// What it does not see: anything outside the selection. The archive tasks legitimately carry the
// stamps and are not selected: POMs and Gradle module metadata carry the version, and every JVM
// class jar (`jvmJar`, `jar`), sources jar and release AAR carries both the version and the commit
// in its manifest. No compile, test or lint task reads the release AAR; only its publication tasks
// and `assembleRelease` do (#3584). A class jar still reaches selected tasks, as the runtime
// classpath of a JVM `Test`, so the stamps in its manifest are caught there unless the
// normalization block below ignores them; the checker also requires that a jar this pass wrote
// carries the probe's commit, so the commit arm cannot pass by never changing. The native/wasm test LINK tasks are not selected either, because a
// link re-runs only when a klib it reads changed, and that klib's compile task is selected.
//
// Positive control: `-Pkuilt.stampProbe.plantBaseEdge=true` gives `:kuilt-store` an
// `api(project(":kuilt-base"))` edge (see its build script). Both passes must carry the flag; the
// check must then red naming `:kuilt-store`'s tasks and the tasks of every module above it.
abstract class StampProbeRecorder :
    BuildService<StampProbeRecorder.Params>,
    org.gradle.tooling.events.OperationCompletionListener,
    AutoCloseable {
    interface Params : BuildServiceParameters {
        val report: RegularFileProperty
    }

    private val rows = java.util.concurrent.ConcurrentLinkedQueue<String>()

    override fun onFinish(event: org.gradle.tooling.events.FinishEvent) {
        if (event !is org.gradle.tooling.events.task.TaskFinishEvent) return
        val result = event.result
        val outcome = when (result) {
            is org.gradle.tooling.events.task.TaskSkippedResult -> "SKIPPED"
            is org.gradle.tooling.events.task.TaskFailureResult -> "FAILED"
            is org.gradle.tooling.events.task.TaskSuccessResult -> when {
                result.isFromCache -> "FROM-CACHE"
                result.isUpToDate -> "UP-TO-DATE"
                else -> "EXECUTED"
            }
            else -> "UNKNOWN"
        }
        val reasons = (result as? org.gradle.tooling.events.task.TaskExecutionResult)
            ?.executionReasons.orEmpty()
            .joinToString(" | ") { it.replace(Regex("""\s+"""), " ").trim() }
        rows += "${event.descriptor.taskPath}\t$outcome\t$reasons"
    }

    override fun close() {
        parameters.report.get().asFile.apply { parentFile.mkdirs() }
            .writeText(rows.sorted().joinToString("\n", postfix = "\n"))
    }
}

abstract class StampProbeHook @Inject constructor(val registry: BuildEventsListenerRegistry)

providers.gradleProperty("kuilt.stampProbe.report").orNull?.let { report ->
    val recorder = gradle.sharedServices.registerIfAbsent("stampProbeRecorder", StampProbeRecorder::class.java) {
        parameters.report.set(layout.projectDirectory.file(report))
    }
    objects.newInstance(StampProbeHook::class.java).registry.onTaskCompletion(recorder)
}

val stampProbeFamily: String = providers.gradleProperty("kuilt.stampProbe.family").getOrElse("linux")
check(stampProbeFamily in setOf("linux", "apple")) {
    "-Pkuilt.stampProbe.family=$stampProbeFamily: expected `linux` or `apple`."
}

fun stampProbeSelection(p: Project, family: String): List<Task> {
    val kmp = p.extensions.findByType(org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension::class.java)
    val targets = kmp?.targets?.toList()
        ?: listOfNotNull(p.extensions.findByType(org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension::class.java)?.target)
    val selected = mutableListOf<Task>()
    for (target in targets) {
        for (compilation in target.compilations) {
            val keep = when (family) {
                // The two targets apple-nightly's first pass runs tests on; their compile
                // classpaths are the same klibs iosArm64's would be, so a leak shows on both.
                "apple" -> target.name == "macosArm64" || target.name == "iosSimulatorArm64"
                else -> when (target.platformType) {
                    org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.jvm, org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.androidJvm ->
                        !compilation.name.contains("AndroidTest", ignoreCase = true)
                    org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.common -> true
                    org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.wasm, org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType.js -> compilation.name == "main"
                    else -> false
                }
            }
            if (keep) selected += compilation.compileTaskProvider.get()
        }
    }
    if (family == "linux") selected += p.tasks.withType(Test::class.java).toList()
    return selected
}

// Each project's `stampProbeTargets` writes the paths it selected, so the checker judges exactly the
// selection: compile and test tasks. A helper that re-runs only because a file NAME carries the
// version, or because its manifest carries a stamp (every jar, KGP's metadata transforms), is an
// input to a selected task; if its content
// changed, the selected task re-runs and is caught there, and if only its name changed, nothing
// downstream notices, which is the correct verdict.
allprojects {
    val owner = this
    val selection = provider { stampProbeSelection(owner, stampProbeFamily) }
    val selectedPaths = selection.map { tasks -> tasks.map { it.path }.sorted() }
    val record = rootProject.layout.buildDirectory.file("stamp-probe/selected/${path.replace(':', '_')}.txt")
    tasks.register("stampProbeTargets") {
        group = "verification"
        description = "The tasks .github/scripts/stamp-invariance.sh re-runs at a changed version (#3464)."
        dependsOn(selection)
        doLast {
            record.get().asFile.apply { parentFile.mkdirs() }
                .writeText(selectedPaths.get().joinToString("\n", postfix = "\n"))
        }
    }
}

// A jar's manifest carries the version and the commit it was built from (`kuilt.publish`, #3576),
// and a test task reads every jar on its runtime classpath, manifest included. Left alone, each
// commit would re-run every JVM test task whose classpath holds another kuilt module's jar, and each
// snapshot would too. Measured with a changed `-Pkuilt.sourceRevision` alone: `:kuilt-math:jvmTest`
// and `:kuilt-crdt:jvmTest` re-ran on "`stableClasspath` … has changed" before this block and stay
// UP-TO-DATE after it. The compile tasks never noticed: they read classes, not the manifest.
// Normalization is per consuming project, hence every project rather than only the published ones.
allprojects {
    normalization {
        runtimeClasspath {
            metaInf {
                ignoreAttribute("Implementation-Version")
                ignoreAttribute("SCM-Revision")
            }
        }
    }
}
