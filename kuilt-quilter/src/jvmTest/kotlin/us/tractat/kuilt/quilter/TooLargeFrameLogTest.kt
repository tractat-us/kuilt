package us.tractat.kuilt.quilter

import ch.qos.logback.classic.Level
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** What a connection does not carry because of its size is a warning with both numbers, since no peer hears of it (#3144). */
class TooLargeFrameLogTest {

    @Test
    fun `a write over the limit is a warning that names its size and the limit`() = runTest {
        val loom = InMemoryLoom()
        val ann = quilterOn(NarrowSeam(loom.host(Pattern("notes")), LIMIT), 1)
        val bob = quilterOn(NarrowSeam(loom.join(InMemoryTag("bob")), LIMIT), 2)
        testScheduler.advanceTimeBy(1.minutes)

        val warnings = warnings {
            ann.mutate { it.add("small") }
            ann.mutate { it.add("x".repeat(LIMIT)) }
            ann.mutate { it.add("later") }
            testScheduler.advanceTimeBy(1.minutes)
        }

        assertEquals(setOf("small"), bob.state.value.elements, "rig: the later write waits behind the large one")
        assertAll(
            { assertEquals(1, warnings.count { "write 2 is " in it }, "$warnings") },
            { assertTrue(warnings.any { Regex("write 2 is (\\d+) bytes.* $LIMIT at most").find(it)?.groupValues?.get(1)?.toInt() in LIMIT..LIMIT + 200 }, "$warnings") },
            { assertEquals(emptyList(), warnings.filter { "write 1 is" in it || "write 3 is" in it }, "the others fit") },
        )
    }

    @Test
    fun `a whole state over the limit is one warning for each peer`() = runTest {
        val loom = InMemoryLoom()
        val ann = quilterOn(NarrowSeam(loom.host(Pattern("notes")), LIMIT), 1)
        repeat(20) { n -> ann.mutate { it.add("note-$n-".padEnd(100, 'x')) } }
        testScheduler.advanceTimeBy(1.minutes)

        val warnings = warnings {
            quilterOn(NarrowSeam(loom.join(InMemoryTag("bob")), LIMIT), 2)
            quilterOn(NarrowSeam(loom.join(InMemoryTag("cy")), LIMIT), 3)
            testScheduler.advanceTimeBy(20.minutes)
        }.filter { "whole state" in it }

        assertAll(
            { assertEquals(2, warnings.size, "$warnings") },
            { assertEquals(2, warnings.toSet().size, "one for each: $warnings") },
            { assertTrue(warnings.all { "$LIMIT at most" in it }, "$warnings") },
        )
    }

    @Test
    fun `nothing is said while all fits`() = runTest {
        val loom = InMemoryLoom()
        val ann = quilterOn(NarrowSeam(loom.host(Pattern("notes")), LIMIT), 1)
        val warnings = warnings {
            val bob = quilterOn(NarrowSeam(loom.join(InMemoryTag("bob")), LIMIT), 2)
            repeat(5) { n -> ann.mutate { it.add("note-$n") } }
            testScheduler.advanceTimeBy(1.minutes)
            assertEquals(5, bob.state.value.elements.size, "rig: all arrived")
        }
        assertEquals(emptyList(), warnings)
    }

    private inline fun warnings(block: () -> Unit): List<String> =
        linesOf("us.tractat.kuilt.crdt.Quilter", block).filter { it.level == Level.WARN }.map { it.formattedMessage }

    private fun TestScope.quilterOn(seam: Seam, seed: Int): Quilter<GSet<String>> = Quilter(
        seam = seam,
        initial = GSet.empty(),
        valueSerializer = GSet.serializer(String.serializer()),
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed),
    )

    /** Carries no payload over [maxPayloadBytes], as [Seam.maxPayloadBytes] asks of a seam. */
    private class NarrowSeam(private val delegate: Seam, override val maxPayloadBytes: Int) : Seam by delegate {
        override suspend fun broadcast(payload: ByteArray) {
            if (payload.size <= maxPayloadBytes) delegate.broadcast(payload)
        }

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            if (payload.size > maxPayloadBytes) throw PayloadTooLarge(payload.size, maxPayloadBytes, reservedBytes = 0)
            delegate.sendTo(peer, payload)
        }
    }

    private companion object {
        const val LIMIT = 1_000
    }
}
