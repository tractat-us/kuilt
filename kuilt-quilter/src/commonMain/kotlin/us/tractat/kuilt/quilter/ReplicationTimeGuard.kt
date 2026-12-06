package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.core.checkNoRealTimeUnderTestDispatcher
import kotlin.random.Random

/**
 * Throws [IllegalStateException] when [scope] is under a `kotlinx.coroutines.test.TestDispatcher`
 * and the [clock] or [random] an entry point is about to hand the [Quilter] it builds is still that
 * Quilter's real-time default. The message names [entryPoint] and the entry point's own parameter
 * names, [clockParameter] and [randomParameter].
 *
 * The Quilter makes the same check itself, but it can only name its own parameters, `clock` and
 * `random`, which a consumer who called `serverCluster` has never seen (#3890). So a public entry
 * point that builds a Quilter calls this first, on the scope that Quilter will run on, with the
 * clock and random it will forward. The decision is the Quilter's to the letter, the same
 * dispatcher test and the same identity test against [MonotonicMillis.System] and
 * [Random.Default], so this throws exactly when the Quilter would, only sooner and in the
 * consumer's words. The Quilter's own check stays as the backstop for one built directly.
 *
 * @param entryPoint the public function or class the consumer called, spelled as they spell it.
 * @param clockParameter the entry point's parameter that carries [clock] to the Quilter.
 * @param randomParameter the entry point's parameter that carries [random] to the Quilter, or the
 *   property it rides in when it is part of another argument (`HeddleConfig.random`).
 */
@QuilterInternalApi
public fun checkReplicationTimeUnderTestDispatcher(
    scope: CoroutineScope,
    entryPoint: String,
    clockParameter: String,
    clock: MonotonicMillis,
    randomParameter: String,
    random: Random,
) {
    checkNoRealTimeUnderTestDispatcher(
        scope = scope,
        typeName = entryPoint,
        realTimeSources = realTimeSources(clockParameter, clock, randomParameter, random),
    )
}

/**
 * The same check for an entry point whose Quilter draws from a random it seeds itself, so only
 * [clock] can be at fault, and the message never tells the consumer to pass a random it cannot.
 */
@QuilterInternalApi
public fun checkReplicationTimeUnderTestDispatcher(
    scope: CoroutineScope,
    entryPoint: String,
    clockParameter: String,
    clock: MonotonicMillis,
) {
    checkNoRealTimeUnderTestDispatcher(
        scope = scope,
        typeName = entryPoint,
        realTimeSources = listOfNotNull(clockSource(clockParameter, clock)),
    )
}

/**
 * The real-time sources a [Quilter] built with [clock] and [random] still reads, one sentence each,
 * naming what a test injects instead. Both are recognised by identity with [Quilter]'s own
 * defaults, so a wrapper that forwards those defaults is seen through, and one that builds its own
 * copy is not (#3623).
 */
internal fun realTimeSources(clock: MonotonicMillis, random: Random): List<String> =
    realTimeSources(clockParameter = "clock", clock = clock, randomParameter = "random", random = random)

private fun realTimeSources(
    clockParameter: String,
    clock: MonotonicMillis,
    randomParameter: String,
    random: Random,
): List<String> = listOfNotNull(clockSource(clockParameter, clock), randomSource(randomParameter, random))

private fun clockSource(parameter: String, clock: MonotonicMillis): String? =
    if (clock === MonotonicMillis.System) {
        "`$parameter` is MonotonicMillis.System, which reads real time, so peer eviction and the " +
            "stale-digest skip follow the machine's speed: pass " +
            "`MonotonicMillis { testScheduler.currentTime }` as `$parameter`."
    } else {
        null
    }

private fun randomSource(parameter: String, random: Random): String? =
    if (random === Random.Default) {
        "`$parameter` is Random.Default, so the anti-entropy peer draw differs on every run: " +
            "pass a seeded `Random(seed)` as `$parameter`."
    } else {
        null
    }
