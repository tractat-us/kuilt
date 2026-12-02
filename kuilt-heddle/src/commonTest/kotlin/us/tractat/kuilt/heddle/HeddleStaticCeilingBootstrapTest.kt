package us.tractat.kuilt.heddle

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * `heddleStatic`'s `permits` (#3813, design §11.2): what the bootstrap refuses, and what a peer does
 * with permit frames from a peer started with another split. The `granted` rows join by max, so
 * without the refusal a mismatched peer would raise this one's view of its own allowance silently
 * (#3864's review).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HeddleStaticCeilingBootstrapTest {

    private val root = GroupId("root")
    private val team = GroupId("team")
    private val other = GroupId("other")
    private val a = GroupId("a")
    private val topology = listOf(
        AttachmentRecord(AttachmentId("e-team"), root, team, Weight.ONE),
        AttachmentRecord(AttachmentId("e-a"), team, a, Weight.ONE),
    )

    private fun TestScope.boot(seam: Seam, permits: Map<GroupId, Map<ReplicaId, Long>>, seed: Int = 1): HeddleNode =
        backgroundScope.heddleStatic(
            seam = seam,
            self = ReplicaId(seam.selfId.value),
            root = root,
            mint = mapOf(ReplicaId(seam.selfId.value) to 100L),
            topology = topology,
            clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            config = heddleTestConfig(seed = seed),
            epoch = 0L,
            replicationClock = MonotonicMillis { testScheduler.currentTime },
            permits = permits,
        )

    @Test
    fun aNegativePermitCountIsRefusedAtBootstrap() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = InMemoryLoom().host(Pattern("ceiling-negative"))
        val self = ReplicaId(seam.selfId.value)
        val thrown = assertFailsWith<IllegalArgumentException> { boot(seam, mapOf(team to mapOf(self to -1L))) }
        assertTrue("team" in thrown.message.orEmpty(), "the message names the group: ${thrown.message}")
    }

    @Test
    fun permitsTotallingMoreThanALongAreRefusedAtBootstrap() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = InMemoryLoom().host(Pattern("ceiling-overflow"))
        val split = mapOf(ReplicaId(seam.selfId.value) to Long.MAX_VALUE, ReplicaId("elsewhere") to 1L)
        val thrown = assertFailsWith<IllegalArgumentException> { boot(seam, mapOf(team to split)) }
        assertTrue("team" in thrown.message.orEmpty(), "the message names the group: ${thrown.message}")
    }

    /**
     * Peer 0 gives itself 2 permits at `team`, and peer 1's bootstrap gives peer 0 three. Merged by
     * max, peer 0 would run 3. Refused, each keeps to its own split, and both count the refusal. Peer 1
     * also caps `other`, which peer 0 does not, so a merge would pause `other` on peer 0 at 0.
     */
    @Test
    fun aPeerStartedWithAnotherSplitHasItsPermitFramesRefused() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val seam0 = loom.host(Pattern("ceiling-disagree"))
        val seam1 = loom.join(InMemoryTag("peer-1"))
        val p0 = ReplicaId(seam0.selfId.value)
        val p1 = ReplicaId(seam1.selfId.value)
        val n0 = boot(seam0, mapOf(team to mapOf(p0 to 2L, p1 to 1L)), seed = 1)
        val n1 = boot(seam1, mapOf(team to mapOf(p0 to 3L, p1 to 1L), other to mapOf(p1 to 1L)), seed = 2)
        advanceTimeBy(2_000L)
        runCurrent()
        val teamOn0 = checkNotNull(n0.permitsForTest.value.pools[team])
        assertAll(
            { assertEquals(2L, teamOn0.allowance(p0), "peer 0 keeps the 2 its own bootstrap gave it") },
            { assertEquals(setOf(team), n0.permitsForTest.value.pools.keys, "peer 0 took on no ceiling at other") },
            { assertEquals(3L, checkNotNull(n1.permitsForTest.value.pools[team]).allowance(p0), "peer 1 keeps its own view") },
            { assertTrue(n0.permitFramesRefusedForTest > 0, "peer 0 refused peer 1's frames") },
            { assertTrue(n1.permitFramesRefusedForTest > 0, "peer 1 refused peer 0's frames") },
        )
    }

    /** The control: peers started with one split refuse nothing, so the refusal above is the split's doing. */
    @Test
    fun peersStartedWithOneSplitRefuseNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val seam0 = loom.host(Pattern("ceiling-agree"))
        val seam1 = loom.join(InMemoryTag("peer-1"))
        val split = mapOf(team to mapOf(ReplicaId(seam0.selfId.value) to 2L, ReplicaId(seam1.selfId.value) to 1L))
        val n0 = boot(seam0, split, seed = 1)
        val n1 = boot(seam1, split, seed = 2)
        advanceTimeBy(2_000L)
        runCurrent()
        assertAll(
            { assertEquals(0, n0.permitFramesRefusedForTest + n1.permitFramesRefusedForTest) },
            { assertEquals(n0.permitsForTest.value, n1.permitsForTest.value) },
        )
    }
}
