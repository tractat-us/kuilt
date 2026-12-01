package us.tractat.kuilt.demo

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.LWWMap
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private val FORWARDING_CONFIG = QuilterConfig(
    antiEntropyInterval = 100.milliseconds,
    fullStateRetryInterval = 150.milliseconds,
    expectVirtualTime = true,
)

private const val ROUNDS = 5

/** A virtual-time [MonotonicMillis] that counts its reads. */
private class CountingClock(private val scope: TestScope) : MonotonicMillis {
    private val count = atomic(0)
    val reads: Int get() = count.value

    override fun now(): Long {
        count.incrementAndGet()
        return scope.testScheduler.currentTime
    }
}

/** A seeded [Random] that counts its draws. */
private class CountingRandom(seed: Int) : Random() {
    private val inner = Random(seed)
    private val count = atomic(0)
    val draws: Int get() = count.value

    override fun nextBits(bitCount: Int): Int {
        count.incrementAndGet()
        return inner.nextBits(bitCount)
    }
}

/**
 * The [Quilter] a [PatchworkSession] builds on [PatchworkSession.connect] reads the monotonic
 * clock and the random it was given, never `MonotonicMillis.System` or `Random.Default` (#3623).
 *
 * The clock arm counts against a lone bare [Quilter] on the same config, the way
 * `WarpReplicationClockForwardingTest` does, so the expectation stays out of `:kuilt-quilter`'s
 * internals. The random arm needs a peer, because a lone replica has nobody to draw.
 */
class PatchworkReplicationClockForwardingTest {

    private fun TestScope.session(
        loom: Loom,
        name: String,
        clock: MonotonicMillis,
        random: Random,
    ) = PatchworkSession(
        loom = loom,
        stitcher = ReplicaId(name),
        scope = backgroundScope,
        clock = StitchClock { 1_000L },
        quilterConfig = FORWARDING_CONFIG,
        replicationClock = clock,
        replicationRandom = random,
    )

    /** Clock reads over [ROUNDS] anti-entropy rounds, startup reads excluded. */
    private fun TestScope.readsOverRounds(clock: CountingClock): Int {
        testScheduler.runCurrent()
        val before = clock.reads
        testScheduler.advanceTimeBy(FORWARDING_CONFIG.antiEntropyInterval * ROUNDS + 1.milliseconds)
        return clock.reads - before
    }

    /** What one bare, lone [Quilter] of the session's type reads over [ROUNDS] rounds. */
    private suspend fun TestScope.loneQuilterReads(): Int {
        val clock = CountingClock(this)
        Quilter(
            seam = InMemoryLoom().host(Pattern("lone-quilter-calibration")),
            initial = LWWMap.empty<Cell, Colour>(),
            valueSerializer = LWWMap.serializer(Cell.serializer(), Colour.serializer()),
            scope = backgroundScope,
            config = FORWARDING_CONFIG,
            clock = clock,
            random = Random(seed = 0),
        )
        val reads = readsOverRounds(clock)
        assertTrue(reads > 0, "a lone Quilter read its clock 0 times over $ROUNDS rounds; this rig needs traffic now")
        return reads
    }

    @Test
    fun theSessionsReplicatorReadsTheInjectedClock() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val perQuilter = loneQuilterReads()
        val clock = CountingClock(this)
        session(InMemoryLoom(), "alice", clock, Random(seed = 0)).host(Pattern("patchwork"))

        assertEquals(perQuilter, readsOverRounds(clock))
    }

    @Test
    fun theSessionsReplicatorDrawsFromTheInjectedRandom() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val aliceRandom = CountingRandom(seed = 1)
        val bobRandom = CountingRandom(seed = 2)
        val alice = session(loom, "alice", MonotonicMillis { testScheduler.currentTime }, aliceRandom)
        val bob = session(loom, "bob", MonotonicMillis { testScheduler.currentTime }, bobRandom)
        alice.host(Pattern("patchwork"))
        bob.join(InMemoryTag("bob"))
        testScheduler.advanceTimeBy(FORWARDING_CONFIG.antiEntropyInterval * ROUNDS + 1.milliseconds)

        assertAll(
            { assertTrue(aliceRandom.draws > 0, "alice's replicator never drew from replicationRandom") },
            { assertTrue(bobRandom.draws > 0, "bob's replicator never drew from replicationRandom") },
        )
    }
}
