@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.cluster

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * A server that cannot be reached is what a [ClusterClient]'s endpoint list is for, so a join that
 * throws must move the client to the next endpoint, not end the scope its caller launched it on (#3110).
 *
 * One learner with no voter reachable, so there is no cluster to simulate: these read the fabric under
 * it, off [RefusingLoom].
 */
class ClusterClientFailedJoinTest {

    /** Such a client could not tell its leader from any other client that says it leads. */
    @Test
    fun `a client that knows no voters is refused at once`(): TestResult = clientTest { rig ->
        assertFailsWith<IllegalArgumentException> { rig.client(voters = emptySet()) }
        settle()
        assertEquals(emptyList(), rig.loom.dialled)
    }

    @Test
    fun `a first join that throws moves to the next endpoint`(): TestResult = clientTest { rig ->
        rig.loom.refuse(A) { IllegalStateException("connection refused") }

        rig.client()
        settle()

        assertAll(
            { assertEquals(listOf(A, B), rig.loom.dialled, "the client must move on from the dead endpoint") },
            { assertEquals(1, rig.loom.seams.size, "and join the live one") },
            { rig.assertOwnerAlive() },
        )
    }

    /** The case a running app meets: its server dies, and the next one on the list is down as well. */
    @Test
    fun `a failover join that throws moves to the next endpoint`(): TestResult = clientTest { rig ->
        rig.client()
        settle()
        assertEquals(listOf(A), rig.loom.dialled, "rig: joined the first endpoint")
        rig.loom.refuse(B) { IllegalStateException("connection refused") }

        rig.loom.seams.single().close(CloseReason.Unreachable)
        settle()

        assertAll(
            { assertEquals(listOf(A, B, A), rig.loom.dialled) },
            { assertTrue(rig.loom.seams.last().state.value is SeamState.Woven, "the client must be joined again") },
            { rig.assertOwnerAlive() },
        )
    }

    /** The loom's own expired `withTimeout`: it would end the loop with no handler called and no trace. */
    @Test
    fun `a join that mints a cancellation is retried`(): TestResult = clientTest { rig ->
        rig.loom.refuse(A) { CancellationException("the dial timed out inside the fabric") }

        rig.client()
        settle()

        assertAll(
            { assertEquals(listOf(A, B), rig.loom.dialled) },
            { rig.assertOwnerAlive() },
        )
    }

    /** With every endpoint down the client keeps trying, at a bounded rate, until one comes back. */
    @Test
    fun `with every endpoint down the client backs off and joins once one returns`(): TestResult = clientTest { rig ->
        rig.loom.refuse(A) { IllegalStateException("connection refused") }
        rig.loom.refuse(B) { IllegalStateException("connection refused") }

        rig.client()
        settle()
        val whileDown = rig.loom.dialled.size
        val instants = rig.loom.dialTimes.distinct().size
        rig.loom.accept(B)
        settle()

        assertAll(
            { assertTrue(whileDown > 2, "the client must go round the list again, dialled $whileDown") },
            { assertEquals(whileDown, instants, "every retry must wait first") },
            { assertTrue(whileDown < 60, "ten minutes of a dead cluster must not be a dial storm, dialled $whileDown") },
            { assertEquals(1, rig.loom.seams.size, "the client must join the endpoint that came back") },
            { rig.assertOwnerAlive() },
        )
    }

    @Test
    fun `close during the back-off stops the dialling`(): TestResult = clientTest { rig ->
        rig.loom.refuse(A) { IllegalStateException("connection refused") }
        rig.loom.refuse(B) { IllegalStateException("connection refused") }
        val client = rig.client()
        runCurrent()
        assertEquals(1, rig.loom.dialled.size, "rig: the first join has failed and the loop is waiting")

        client.close()
        settle()

        assertEquals(1, rig.loom.dialled.size, "a closed client must not dial again")
    }

    /** An [Error] is not a server that is down. It must reach the caller's scope, not be retried. */
    @Test
    fun `an Error from a join still reaches the caller's scope`(): TestResult = clientTest { rig ->
        rig.loom.refuse(A) { NotImplementedError("a bug, not a dead server") }

        rig.client()
        settle()

        assertAll(
            { assertEquals(listOf(A), rig.loom.dialled, "an Error must not be retried") },
            { assertTrue(rig.escaped.single() is NotImplementedError, "escaped: ${rig.escaped}") },
        )
    }

    // ── Harness ───────────────────────────────────────────────────────────────

    /** Longer than every wait the first few retries can draw. */
    private fun TestScope.settle() {
        advanceTimeBy(10.minutes)
        runCurrent()
    }

    private fun clientTest(body: suspend TestScope.(Rig) -> Unit): TestResult =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = Rig(this)
            rig.loom.startServers(backgroundScope, rig.clock)
            try {
                body(rig)
            } finally {
                rig.owner.cancelAndJoin()
            }
        }

    /** The client runs in a scope of its own, so what a failed join does to that scope can be read. */
    private class Rig(test: TestScope) {
        val escaped = mutableListOf<Throwable>()
        val owner = Job()
        val clock = { Instant.fromEpochMilliseconds(test.testScheduler.currentTime) }
        private val scope = CoroutineScope(
            StandardTestDispatcher(test.testScheduler) + owner + CoroutineExceptionHandler { _, t -> escaped += t },
        )
        val loom = RefusingLoom { test.testScheduler.currentTime }

        fun client(voters: Set<NodeId> = setOf(NodeId("voter"))): ClusterClient = scope.clusterClient(
            loom = loom,
            clusterEndpoints = ClusterEndpoints(listOf(InMemoryTag(A), InMemoryTag(B))),
            clientNodeId = CLIENT,
            clusterConfig = ClusterConfig(voters = voters, learners = setOf(CLIENT)),
            raftConfig = RaftConfig(random = Random(0)),
            deviceKeyStore = fakeKeyStore(1),
            actAs = ActAs.Device,
            deviceId = { "device-1" },
            clock = clock,
        )

        fun assertOwnerAlive() {
            assertEquals(emptyList(), escaped, "nothing may reach the caller's handler")
            assertTrue(owner.isActive, "the caller's scope must outlive a failed join")
        }
    }

    /**
     * One in-memory mesh per server, each of which can be taken down by name. Records each dial before
     * it fails.
     */
    private class RefusingLoom(private val now: () -> Long) : Loom {
        private val servers = mapOf(A to InMemoryLoom(), B to InMemoryLoom())
        private val refusals = mutableMapOf<String, () -> Throwable>()
        val dialled = mutableListOf<String>()
        val dialTimes = mutableListOf<Long>()
        val seams = mutableListOf<Seam>()

        fun refuse(endpoint: String, failure: () -> Throwable) {
            refusals[endpoint] = failure
        }

        fun accept(endpoint: String) {
            refusals -= endpoint
        }

        suspend fun startServers(scope: CoroutineScope, clock: () -> Instant) {
            servers.forEach { (name, loom) ->
                SeamRoomFactory(loom, scope, clock, fakeKeyStore(0), actAs = { ActAs.Device }, deviceId = { "device-0" })
                    .host(Pattern(name), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            }
        }

        override fun capability(): TransportCapability = servers.getValue(A).capability()

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            val endpoint = (rendezvous as Rendezvous.Existing).tag.sessionName
            dialled += endpoint
            dialTimes += now()
            refusals[endpoint]?.let { throw it() }
            return servers.getValue(endpoint).weave(rendezvous).also { seams += it }
        }
    }

    private companion object {
        const val A = "server-a"
        const val B = "server-b"
        val CLIENT = NodeId("client")
    }
}
