package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [dropBothEnds] refuses a pair that is already dead, and says so when it has no link to drop (#2640). */
class MidSessionDeathRigTest {

    @Test
    fun aLivePairLosesBothEnds(): TestResult = runTest {
        val link = CountingLink()
        val dropped = dropBothEnds(link.ends, live(), live())
        assertAll(
            { assertTrue(dropped, "a captured link under a live pair must be dropped") },
            { assertEquals(2, link.closes, "both ends must be closed, since one close ends only one direction") },
        )
    }

    @Test
    fun aTornHostIsRefusedBeforeAnythingIsDropped(): TestResult = runTest { assertRefuses(torn(), live()) }

    @Test
    fun aTornJoinerIsRefusedBeforeAnythingIsDropped(): TestResult = runTest { assertRefuses(live(), torn()) }

    @Test
    fun withNoLinkCapturedNothingIsClaimed(): TestResult = runTest {
        assertFalse(dropBothEnds(link = null, host = live(), joiner = live()), "there was nothing to drop")
    }

    private suspend fun assertRefuses(host: Seam, joiner: Seam) {
        val link = CountingLink()
        val failure = assertFailsWith<IllegalStateException> { dropBothEnds(link.ends, host, joiner) }
        assertAll(
            { assertTrue("precondition" in failure.message.orEmpty(), "got: ${failure.message}") },
            { assertEquals(0, link.closes, "a refused rig must leave the link alone") },
        )
    }

    private fun live(): Seam = FakeSeam()

    private fun torn(): Seam = FakeSeam().also { it.tear() }.also { check(it.state.value is SeamState.Torn) }

    private class CountingLink {
        var closes = 0
            private set

        val ends: Pair<Connection, Connection> = connectionPair().let { (h, j) -> counting(h) to counting(j) }

        private fun counting(end: Connection): Connection = object : Connection by end {
            override suspend fun close() {
                closes++
                end.close()
            }
        }
    }
}
