package us.tractat.kuilt.heddle

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Under a `TestDispatcher`, a heddle entry point left on its real-time defaults throws naming
 * itself and where the consumer controls each source (#3890): the `replicationClock` parameter,
 * and `HeddleConfig.random`, since the ledger's random rides in the config rather than in a
 * parameter of its own.
 *
 * Each test calls one entry point with both at their defaults and pins the message's opening and
 * both names, so renaming either without its hint reds here.
 */
class HeddleRealTimeEntryPointTest {

    private val wallClock: () -> Instant = { Instant.fromEpochMilliseconds(0L) }
    private val unseededConfig = heddleTestConfig(seed = 1).copy(random = Random.Default)

    @Test
    fun heddleStaticNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("heddle-static-real-time"))
            assertNamesItsParameters("heddleStatic", "replicationClock", "HeddleConfig.random") {
                backgroundScope.heddleStatic(
                    seam = seam,
                    self = ReplicaId(seam.selfId.value),
                    root = ACCEPTANCE_ROOT,
                    mint = emptyMap(),
                    clock = wallClock,
                    config = unseededConfig,
                    epoch = 0L,
                )
            }
        }

    @Test
    fun heddleGovernedNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().host(Pattern("heddle-governed-real-time"))
            assertNamesItsParameters("heddleGoverned", "replicationClock", "HeddleConfig.random") {
                backgroundScope.heddleGoverned(
                    seam = seam,
                    self = ReplicaId(seam.selfId.value),
                    raft = FakeRaftNode(initialRole = RaftRole.Leader),
                    root = ACCEPTANCE_ROOT,
                    clock = wallClock,
                    config = unseededConfig,
                    incarnation = "real-time",
                    epoch = 0L,
                )
            }
        }
}

/**
 * Asserts [build] throws the real-time check of [entryPoint] itself: the message opens with the
 * entry point, and tells the caller to pass each of [parameters].
 */
internal inline fun assertNamesItsParameters(entryPoint: String, vararg parameters: String, build: () -> Unit) {
    val message = assertFailsWith<IllegalStateException> { build() }.message.orEmpty()
    assertAll(
        {
            assertTrue(
                message.startsWith("$entryPoint constructed under a TestDispatcher"),
                "names $entryPoint, the entry point the caller called: $message",
            )
        },
        *parameters.map { parameter ->
            { assertTrue("as `$parameter`." in message, "tells the caller to pass `$parameter`: $message") }
        }.toTypedArray(),
    )
}
