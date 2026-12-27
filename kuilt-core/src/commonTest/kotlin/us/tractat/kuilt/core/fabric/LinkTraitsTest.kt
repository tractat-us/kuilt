package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class LinkTraitsTest {
    @Test
    fun aNoCannotBeMadeWithoutAReason() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { FrameLimit.Unknown("") } },
            { assertFailsWith<IllegalArgumentException> { Claim.No(" ") } },
            { assertFailsWith<IllegalArgumentException> { Flush.No("") } },
            { assertFailsWith<IllegalArgumentException> { Path.No("") } },
        )
    }

    @Test
    fun anUnknownLimitIsNotANumber() {
        assertAll(
            { assertEquals(5, FrameLimit.AtMost(5).bytesOrNull) },
            { assertNull(FrameLimit.Unknown("nobody said").bytesOrNull) },
            { assertFailsWith<IllegalArgumentException> { FrameLimit.AtMost(-1) } },
        )
    }

    /** A link that cannot tell says so, and one that can is asked with the caller's own time limit. */
    @Test
    fun aFlushIsAnsweredByWhatTheLinkDeclares(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val asked = mutableListOf<Duration>()
        val confirms = linkWith(Flush.Confirms { asked += it; FlushOutcome.Drained })
        val outcomes = listOf(confirms, linkWith(Flush.No("it drops frames without a word"))).map { it.flush(3.seconds) }
        assertAll(
            { assertEquals(listOf(FlushOutcome.Drained, FlushOutcome.Unsupported), outcomes) },
            { assertEquals(listOf(3.seconds), asked) },
        )
    }

    @Test
    fun aCopyChangesOnlyWhatItNames() {
        val before = testLinkTraits(encrypted = Claim.Yes)
        val after = before.copy(sends = FrameLimit.AtMost(7))
        assertAll(
            { assertEquals(FrameLimit.AtMost(7), after.sends) },
            { assertSame(before.receives, after.receives) },
            { assertSame(before.encrypted, after.encrypted) },
            { assertSame(before.flush, after.flush) },
            { assertSame(before.path, after.path) },
        )
    }

    /** The decorator every seam puts on a cold link is one a hand-written list of members could fall behind on. */
    @Test
    fun theSingleCollectionWrapperSaysWhatItsLinkSays(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (raw, _) = connectionPair(maxFrameBytes = 512)
        val wrapped = raw.singleCollection(backgroundScope.coroutineContext)
        assertSame(raw.traits, wrapped.traits)
        wrapped.close()
    }

    private fun linkWith(flush: Flush): Connection = object : Connection by connectionPair().first {
        override val traits: LinkTraits = testLinkTraits(flush = flush)
    }
}
