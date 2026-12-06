package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineScope
import kotlin.coroutines.ContinuationInterceptor

/**
 * Emits a warning (or throws, when [strict] is `true`) if [scope] contains a
 * `kotlinx.coroutines.test.TestDispatcher`.
 *
 * Types that own a real-clock `delay()` loop (e.g. an election timer, an anti-entropy
 * ticker) should call this at construction time. Under virtual time those delays never
 * advance automatically, causing tests to deadlock silently rather than failing with a
 * clear message. Calling this guard surfaces the misuse immediately, at the moment the
 * type is constructed.
 *
 * This module's main source set does not depend on `kotlinx-coroutines-test`, so it cannot name
 * `TestDispatcher` as a type, and detection is class-name-based: "TestDispatcher" in the
 * qualified name, or the package prefix `kotlinx.coroutines.test.`. A test dispatcher wrapped by
 * `limitedParallelism(n)` is not seen, since the wrapper's class is the coroutines library's own
 * limited dispatcher, and a production dispatcher whose class name contains "TestDispatcher"
 * would be taken for one.
 *
 * @param scope The scope to inspect.
 * @param typeName Short name of the calling type, used in the diagnostic message.
 * @param substitute The recommended test substitute (e.g. "FakeRaftNode").
 * @param strict When `true`, throw [IllegalStateException] instead of printing.
 * @param expectVirtualTime When `true`, the caller has explicitly validated that a
 *   `TestDispatcher` is appropriate (e.g. an `UnconfinedTestDispatcher` where real-clock
 *   `delay()` fires normally, or a test that advances virtual time manually). Suppresses
 *   both the warning and the [strict] throw. Has no effect outside a test dispatcher context.
 */
public fun checkNotUnderTestDispatcher(
    scope: CoroutineScope,
    typeName: String,
    substitute: String,
    strict: Boolean,
    expectVirtualTime: Boolean,
) {
    if (expectVirtualTime) return
    val className = testDispatcherName(scope) ?: return
    val msg = "$typeName constructed under a TestDispatcher ($className). " +
        "Real $typeName uses real-clock delay() — under virtual time, delays never advance " +
        "and your test will deadlock silently. Use $substitute for tests; " +
        "reserve real $typeName for integration tests that drive real time."
    if (strict) error(msg) else println("WARNING: $msg")
}

/**
 * Throws [IllegalStateException] if [scope] contains a `kotlinx.coroutines.test.TestDispatcher`
 * while the calling type still reads a real-time source: a real clock, or an unseeded random that
 * makes the run unrepeatable in the same way.
 *
 * [checkNotUnderTestDispatcher] asks whether a type should run under virtual time at all, and a
 * test answers it with `expectVirtualTime = true`. This asks the next question: given that it does,
 * is every source of time and chance it reads under the test's control? A type told to expect
 * virtual time that still reads real time is contradicting itself, so there is no opt-out here and
 * no warn-only mode either: a warning scrolls past in a passing test, and the run it describes is
 * still unrepeatable. The fix is to inject the controlled source, and each entry of
 * [realTimeSources] names one.
 *
 * The dispatcher is detected the same way [checkNotUnderTestDispatcher] detects it. Whether a source
 * is real is the caller's to decide, since only the caller knows its own defaults. Outside a
 * `TestDispatcher` it never fires, so production is unaffected.
 *
 * @param scope The scope to inspect.
 * @param typeName Short name of the calling type, used in the diagnostic message.
 * @param realTimeSources One sentence per real-time source the type still reads, each naming the
 *   source and what to inject instead. Empty means the type reads nothing but virtual time.
 * @throws IllegalStateException when [scope] is under a `TestDispatcher` and [realTimeSources] is
 *   not empty, with a message naming every source.
 */
public fun checkNoRealTimeUnderTestDispatcher(
    scope: CoroutineScope,
    typeName: String,
    realTimeSources: List<String>,
) {
    val msg = realTimeUnderTestDispatcherDiagnostic(scope, typeName, realTimeSources) ?: return
    error(msg)
}

/** The message [checkNoRealTimeUnderTestDispatcher] throws, or `null` when it does not throw. */
internal fun realTimeUnderTestDispatcherDiagnostic(
    scope: CoroutineScope,
    typeName: String,
    realTimeSources: List<String>,
): String? {
    if (realTimeSources.isEmpty()) return null
    val className = testDispatcherName(scope) ?: return null
    return "$typeName constructed under a TestDispatcher ($className) still reads real time or an " +
        "unseeded random, so its behaviour changes from run to run while the rest of the test runs " +
        "on virtual time, and `expectVirtualTime` does not excuse it. " +
        realTimeSources.joinToString(" ") +
        " If a wrapper built this $typeName, inject them through the wrapper."
}

/** The class name of [scope]'s dispatcher when it is a `TestDispatcher`, else `null`. */
private fun testDispatcherName(scope: CoroutineScope): String? {
    val interceptor = scope.coroutineContext[ContinuationInterceptor]
    val className = interceptor?.let { it::class.qualifiedName ?: it::class.simpleName ?: "" } ?: ""
    return className.takeIf(::isTestDispatcherClass)
}

private fun isTestDispatcherClass(className: String): Boolean =
    "TestDispatcher" in className || className.startsWith("kotlinx.coroutines.test.")
