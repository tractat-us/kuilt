@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QuilterTestDispatcherGuardTest {

    private val ser = QuiltMessage.serializer(GCounter.serializer())

    /**
     * When strictTestGuard=true, constructing Quilter under a TestDispatcher
     * must throw with an actionable message mentioning TestDispatcher and Quilter.
     */
    @Test
    fun seamReplicatorUnderTestDispatcher_throwsWithActionableMessage_whenStrictGuardEnabled() =
        runTest(UnconfinedTestDispatcher()) {
            val loom = InMemoryLoom()
            val seam = loom.host(Pattern("guard-strict"))
            val config = QuilterConfig(strictTestGuard = true)

            // The clock and random are injected so only the dispatcher guard can throw here: the
            // real-time check's message also names TestDispatcher and Quilter, and would otherwise
            // keep this test green with the dispatcher guard deleted.
            val ex = assertFailsWith<IllegalStateException> {
                Quilter(
                    replica = ReplicaId(seam.selfId.value),
                    seam = seam,
                    initial = GCounter.ZERO,
                    messageSerializer = ser,
                    scope = backgroundScope,
                    config = config,
                    clock = MonotonicMillis { testScheduler.currentTime },
                    random = Random(seed = 7),
                )
            }

            val message = ex.message.orEmpty()
            assertAll(
                {
                    assertTrue(
                        "TestDispatcher" in message || "virtual time" in message,
                        "Expected diagnostic to mention TestDispatcher or virtual time, got: $message",
                    )
                },
                { assertTrue("Quilter" in message, "Expected diagnostic to mention Quilter, got: $message") },
                {
                    assertTrue(
                        "real-clock delay()" in message,
                        "Expected the dispatcher guard's own diagnostic, got: $message",
                    )
                },
            )
        }

    /**
     * Default strictTestGuard=false must not throw — even under a TestDispatcher.
     * Existing tests remain unaffected.
     */
    @Test
    fun seamReplicatorUnderTestDispatcher_doesNotThrow_whenStrictGuardDisabled() =
        runTest(UnconfinedTestDispatcher()) {
            val loom = InMemoryLoom()
            val seam = loom.host(Pattern("guard-default"))
            val config = QuilterConfig() // strictTestGuard defaults to false

            // Must not throw — just emits a warning log
            Quilter(
                replica = ReplicaId(seam.selfId.value),
                seam = seam,
                initial = GCounter.ZERO,
                messageSerializer = ser,
                scope = backgroundScope,
                config = config,
            )
        }

    /**
     * `expectVirtualTime = true` must suppress the guard — no throw even when
     * `strictTestGuard = true`. The opt-out takes precedence.
     */
    @Test
    fun seamReplicatorUnderTestDispatcher_doesNotWarnOrThrow_whenExpectVirtualTimeIsTrue() =
        runTest(UnconfinedTestDispatcher()) {
            val loom = InMemoryLoom()
            val seam = loom.host(Pattern("guard-suppress"))
            val config = QuilterConfig(
                strictTestGuard = true,    // would normally throw
                expectVirtualTime = true,  // opt-out must take precedence
            )

            // Must not throw — expectVirtualTime = true short-circuits before the dispatcher check.
            // The clock and random are injected so the real-time check, which the opt-out does not
            // silence, has nothing to report.
            val replicator = Quilter(
                replica = ReplicaId(seam.selfId.value),
                seam = seam,
                initial = GCounter.ZERO,
                messageSerializer = ser,
                scope = backgroundScope,
                config = config,
                clock = MonotonicMillis { testScheduler.currentTime },
                random = Random(seed = 7),
            )

            assertNotNull(replicator)
        }

    /**
     * The contradiction #3623 is about: a Quilter that says it expects virtual time but still reads
     * the real clock. `expectVirtualTime = true` must not silence it. Observed through
     * `strictTestGuard = true`, which turns the same diagnostic into a throw.
     */
    @Test
    fun realClockIsReported_evenWhenExpectingVirtualTime() =
        runTest(UnconfinedTestDispatcher()) {
            val seam = InMemoryLoom().host(Pattern("guard-real-clock"))

            val ex = assertFailsWith<IllegalStateException> {
                Quilter(
                    replica = ReplicaId(seam.selfId.value),
                    seam = seam,
                    initial = GCounter.ZERO,
                    messageSerializer = ser,
                    scope = backgroundScope,
                    config = QuilterConfig(strictTestGuard = true, expectVirtualTime = true),
                    clock = MonotonicMillis.System,
                    random = Random(seed = 7),
                )
            }
            val message = ex.message.orEmpty()
            assertAll(
                { assertTrue("Quilter" in message, "names the type: $message") },
                {
                    assertTrue(
                        "MonotonicMillis { testScheduler.currentTime }" in message,
                        "names the clock fix: $message",
                    )
                },
                { assertFalse("Random.Default" in message, "the random is seeded, so not named: $message") },
            )
        }

    /** The unseeded peer draw is reported on the same terms as the real clock. */
    @Test
    fun defaultRandomIsReported_evenWhenExpectingVirtualTime() =
        runTest(UnconfinedTestDispatcher()) {
            val seam = InMemoryLoom().host(Pattern("guard-default-random"))

            val ex = assertFailsWith<IllegalStateException> {
                Quilter(
                    replica = ReplicaId(seam.selfId.value),
                    seam = seam,
                    initial = GCounter.ZERO,
                    messageSerializer = ser,
                    scope = backgroundScope,
                    config = QuilterConfig(strictTestGuard = true, expectVirtualTime = true),
                    clock = MonotonicMillis { testScheduler.currentTime },
                    random = Random.Default,
                )
            }
            val message = ex.message.orEmpty()
            assertAll(
                { assertTrue("Random(seed)" in message, "names the random fix: $message") },
                { assertFalse("MonotonicMillis.System" in message, "the clock is virtual, so not named: $message") },
            )
        }

    /**
     * The negative half: with both injected, the strict guard has nothing to throw on. A check that
     * fired on every Quilter under a TestDispatcher would pass the two tests above and fail here.
     */
    @Test
    fun injectedClockAndRandomAreNotReported() =
        runTest(UnconfinedTestDispatcher()) {
            val seam = InMemoryLoom().host(Pattern("guard-injected"))
            var reads = 0

            val replicator = Quilter(
                replica = ReplicaId(seam.selfId.value),
                seam = seam,
                initial = GCounter.ZERO,
                messageSerializer = ser,
                scope = backgroundScope,
                config = QuilterConfig(strictTestGuard = true, expectVirtualTime = true),
                clock = MonotonicMillis { reads++; testScheduler.currentTime },
                random = Random(seed = 7),
            )
            replicator.apply(replicator.state.value.inc(replicator.replica, 1L))

            // The rig: the injected clock is the one the replicator actually reads.
            assertTrue(reads > 0, "the replicator never read the injected clock: reads=$reads")
        }
}
