package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestCoroutineScheduler

/**
 * The virtual time of the test scheduler driving [scope], as a [MonotonicMillis] (#3623).
 *
 * The same clock as `MonotonicMillis { testScheduler.currentTime }`, for a test helper that is
 * handed only the scope a [Quilter] runs in. Without it such a helper falls back to
 * [MonotonicMillis.System], and peer eviction and the stale-digest skip follow the machine's
 * speed while everything else in the test runs on virtual time.
 *
 * [scope] must descend from a `runTest` scope (its `backgroundScope` does); a scope with no
 * [TestCoroutineScheduler] has no virtual time to read, so this refuses it.
 */
internal fun virtualClock(scope: CoroutineScope): MonotonicMillis {
    val scheduler = requireNotNull(scope.coroutineContext[TestCoroutineScheduler]) {
        "virtualClock needs a scope that descends from runTest, so it carries a TestCoroutineScheduler"
    }
    return MonotonicMillis { scheduler.currentTime }
}
