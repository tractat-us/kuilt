@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val CLOCK_QUILTER_CONFIG = QuilterConfig(
    antiEntropyInterval = 100.milliseconds,
    fullStateRetryInterval = 150.milliseconds,
    expectVirtualTime = true,
)

private const val ROUNDS = 5

private const val CHANNEL = "clock-forwarding"

/** A virtual-time [MonotonicMillis] that counts its reads. */
private class CountingClock(private val scope: TestScope) : MonotonicMillis {
    private val count = atomic(0)
    val reads: Int get() = count.value

    override fun now(): Long {
        count.incrementAndGet()
        return scope.testScheduler.currentTime
    }
}

/** A seeded [Random] that counts its draws. Every draw of a [Random] goes through [nextBits]. */
private class CountingRandom(seed: Long) : Random() {
    private val delegate = Random(seed)
    private val count = atomic(0)
    val draws: Int get() = count.value

    override fun nextBits(bitCount: Int): Int {
        count.incrementAndGet()
        return delegate.nextBits(bitCount)
    }
}

/**
 * Runs [ROUNDS] anti-entropy rounds and returns how many times [clock] was read during them.
 * The reads made while starting up are excluded, so only the per-round reads are counted.
 */
private fun TestScope.readsOverRounds(clock: CountingClock): Int {
    testScheduler.runCurrent()
    val before = clock.reads
    testScheduler.advanceTimeBy(CLOCK_QUILTER_CONFIG.antiEntropyInterval * ROUNDS + 1.milliseconds)
    return clock.reads - before
}

/**
 * Reads of the clock by one bare, lone [Quilter] over [ROUNDS] rounds on [CLOCK_QUILTER_CONFIG]:
 * the count a lone [RoomReplicator] must match. Asserted positive, since with no reads to count
 * the clock arm below would pass on zero.
 */
private suspend fun TestScope.loneQuilterReads(): Int {
    val clock = CountingClock(this)
    Quilter(
        seam = InMemoryLoom().host(Pattern("lone-quilter-calibration")),
        initial = GCounter.ZERO,
        valueSerializer = GCounter.serializer(),
        scope = backgroundScope,
        config = CLOCK_QUILTER_CONFIG,
        clock = clock,
        random = Random(1L),
    )
    val reads = readsOverRounds(clock)
    assertTrue(
        reads > 0,
        "a lone Quilter read its clock 0 times over $ROUNDS anti-entropy rounds; this rig counts " +
            "per-round reads, so it now needs traffic (a peer or a write) to make the clock read",
    )
    return reads
}

/**
 * The [Quilter] a [RoomReplicator] builds reads the monotonic clock and draws from the random it
 * was handed, never [MonotonicMillis.System] or [Random.Default] (#3623).
 */
class RoomReplicatorClockForwardingTest {

    private val wallClock: () -> Instant = { Instant.fromEpochMilliseconds(0L) }

    private fun TestScope.factory(loom: InMemoryLoom, index: Int): SeamRoomFactory =
        SeamRoomFactory(loom, backgroundScope, wallClock, fakeKeyStore(index), actAs = { ActAs.Device }, deviceId = { "device-$index" })

    private fun TestScope.replicator(room: Room, clock: MonotonicMillis, random: Random): Quilter<GCounter> =
        RoomReplicator(
            room = room,
            id = CHANNEL,
            initial = GCounter.ZERO,
            stateSerializer = GCounter.serializer(),
            scope = backgroundScope,
            config = CLOCK_QUILTER_CONFIG,
            clock = clock,
            random = random,
        )

    @Test
    fun aLoneReplicatorReadsTheInjectedClockAsOftenAsABareQuilter() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val perReplicator = loneQuilterReads()
            val room = factory(InMemoryLoom(), 0)
                .host(Pattern("Alice"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))
            val clock = CountingClock(this)
            replicator(room, clock, Random(1L))

            assertEquals(perReplicator, readsOverRounds(clock))
            room.leave()
        }

    @Test
    fun eachReplicatorDrawsItsAntiEntropyPeerFromTheInjectedRandom() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val hostRoom = factory(loom, 0)
                .host(Pattern("Alice"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))
            val joinerRoom = factory(loom, 1).join(InMemoryTag("Bob"))
            hostRoom.roster.first { it.size == 1 }
            joinerRoom.roster.first { it.isNotEmpty() }

            val hostRandom = CountingRandom(seed = 1L)
            val joinerRandom = CountingRandom(seed = 2L)
            replicator(hostRoom, CountingClock(this), hostRandom)
            replicator(joinerRoom, CountingClock(this), joinerRandom)
            testScheduler.advanceTimeBy(CLOCK_QUILTER_CONFIG.antiEntropyInterval * ROUNDS + 1.milliseconds)

            assertAll(
                { assertTrue(hostRandom.draws > 0, "the host's replicator never drew from the injected random") },
                { assertTrue(joinerRandom.draws > 0, "the joiner's replicator never drew from the injected random") },
            )
            joinerRoom.leave()
            hostRoom.leave()
        }
}
