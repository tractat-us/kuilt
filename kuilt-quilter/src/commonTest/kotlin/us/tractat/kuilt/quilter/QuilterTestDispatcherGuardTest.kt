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

    private val ser = QuiltCodec(GCounter.serializer())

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
                    stateSerializer = ser.stateSerializer,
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
     * Default strictTestGuard=false still only warns for the dispatcher guard — even under a
     * TestDispatcher. The clock and random are injected, since the real-time check would throw on
     * its own otherwise; it is the dispatcher guard alone this arm is about.
     */
    @Test
    fun seamReplicatorUnderTestDispatcher_doesNotThrow_whenStrictGuardDisabled() =
        runTest(UnconfinedTestDispatcher()) {
            val loom = InMemoryLoom()
            val seam = loom.host(Pattern("guard-default"))
            val config = QuilterConfig() // strictTestGuard defaults to false

            // Must not throw — just emits a warning log
            val replicator = Quilter(
                replica = ReplicaId(seam.selfId.value),
                seam = seam,
                initial = GCounter.ZERO,
                stateSerializer = ser.stateSerializer,
                scope = backgroundScope,
                config = config,
                clock = MonotonicMillis { testScheduler.currentTime },
                random = Random(seed = 7),
            )

            assertNotNull(replicator)
        }

    /**
     * What a consumer test hits when it builds a Quilter under `runTest` with every default: a throw
     * at construction naming both sources and what to inject for each, though nothing in its config
     * asked for strictness.
     */
    @Test
    fun allDefaultsUnderTestDispatcher_throwsNamingBothFixes() =
        runTest(UnconfinedTestDispatcher()) {
            val seam = InMemoryLoom().host(Pattern("guard-all-defaults"))

            val ex = assertFailsWith<IllegalStateException> {
                Quilter(seam, GCounter.ZERO, GCounter.serializer(), backgroundScope)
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
                { assertTrue("Random(seed)" in message, "names the random fix: $message") },
                {
                    assertFalse(
                        "real-clock delay()" in message,
                        "the dispatcher guard only warns by default, so this is the real-time check: $message",
                    )
                },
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
                stateSerializer = ser.stateSerializer,
                scope = backgroundScope,
                config = config,
                clock = MonotonicMillis { testScheduler.currentTime },
                random = Random(seed = 7),
            )

            assertNotNull(replicator)
        }

    /**
     * The contradiction #3623 is about: a Quilter under a TestDispatcher that still reads the real
     * clock. It throws under every config the dispatcher guard lets through — `strictTestGuard`
     * neither enables nor suppresses it, and `expectVirtualTime` does not silence it. The one
     * config left out, strict without the opt-out, throws from the dispatcher guard first.
     */
    @Test
    fun realClockThrows_whateverTheGuardConfig() =
        runTest(UnconfinedTestDispatcher()) {
            val messages = realTimeConfigs.mapIndexed { i, config ->
                val seam = InMemoryLoom().host(Pattern("guard-real-clock-$i"))
                assertFailsWith<IllegalStateException>("must throw under $config") {
                    Quilter(
                        replica = ReplicaId(seam.selfId.value),
                        seam = seam,
                        initial = GCounter.ZERO,
                        stateSerializer = ser.stateSerializer,
                        scope = backgroundScope,
                        config = config,
                        clock = MonotonicMillis.System,
                        random = Random(seed = 7),
                    )
                }.message.orEmpty()
            }
            assertAll(
                *realTimeConfigs.zip(messages).flatMap { (config, message) ->
                    listOf<() -> Unit>(
                        { assertTrue("Quilter" in message, "names the type under $config: $message") },
                        {
                            assertTrue(
                                "MonotonicMillis { testScheduler.currentTime }" in message,
                                "names the clock fix under $config: $message",
                            )
                        },
                        {
                            assertFalse(
                                "Random.Default" in message,
                                "the random is seeded, so not named under $config: $message",
                            )
                        },
                    )
                }.toTypedArray(),
            )
        }

    /** The unseeded peer draw throws on the same terms as the real clock. */
    @Test
    fun defaultRandomThrows_whateverTheGuardConfig() =
        runTest(UnconfinedTestDispatcher()) {
            val messages = realTimeConfigs.mapIndexed { i, config ->
                val seam = InMemoryLoom().host(Pattern("guard-default-random-$i"))
                assertFailsWith<IllegalStateException>("must throw under $config") {
                    Quilter(
                        replica = ReplicaId(seam.selfId.value),
                        seam = seam,
                        initial = GCounter.ZERO,
                        stateSerializer = ser.stateSerializer,
                        scope = backgroundScope,
                        config = config,
                        clock = MonotonicMillis { testScheduler.currentTime },
                        random = Random.Default,
                    )
                }.message.orEmpty()
            }
            assertAll(
                *realTimeConfigs.zip(messages).flatMap { (config, message) ->
                    listOf<() -> Unit>(
                        { assertTrue("Random(seed)" in message, "names the random fix under $config: $message") },
                        {
                            assertFalse(
                                "MonotonicMillis.System" in message,
                                "the clock is virtual, so not named under $config: $message",
                            )
                        },
                    )
                }.toTypedArray(),
            )
        }

    /**
     * The negative half: with both injected, the real-time check has nothing to throw on. A check that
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
                stateSerializer = ser.stateSerializer,
                scope = backgroundScope,
                config = QuilterConfig(strictTestGuard = true, expectVirtualTime = true),
                clock = MonotonicMillis { reads++; testScheduler.currentTime },
                random = Random(seed = 7),
            )
            replicator.apply(replicator.state.value.inc(replicator.replica, 1L))

            // The rig: the injected clock is the one the replicator actually reads.
            assertTrue(reads > 0, "the replicator never read the injected clock: reads=$reads")
        }

    private companion object {
        /**
         * Every guard config under which the dispatcher guard does not throw, so a throw from the
         * real-time arms can only be the real-time check's. The first is the default, which the
         * old warn-only real-time check let through.
         */
        val realTimeConfigs = listOf(
            QuilterConfig(),
            QuilterConfig(expectVirtualTime = true),
            QuilterConfig(strictTestGuard = true, expectVirtualTime = true),
        )
    }
}
