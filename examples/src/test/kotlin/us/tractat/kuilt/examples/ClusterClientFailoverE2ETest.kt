package us.tractat.kuilt.examples

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.cluster.ClusterClient
import us.tractat.kuilt.cluster.ClusterEndpoints
import us.tractat.kuilt.cluster.clusterClient
import us.tractat.kuilt.cluster.serverCluster
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.raft.ClientSessionTable
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.closingAll
import us.tractat.kuilt.test.withoutJobOrHandler
import us.tractat.kuilt.websocket.KtorClientLoom
import us.tractat.kuilt.websocket.KtorRoomHost
import us.tractat.kuilt.websocket.WebSocketAdvertisement
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * End-to-end **cross-relay failover** test for [ClusterClient] over **real Ktor WebSocket
 * sockets**, part of epic #485 (closes #544).
 *
 * ## What this proves
 *
 * Two relay endpoints ([KtorRoomHost] A and B, distinct `serverPeerId`s and paths) front
 * **one shared M=3 voter mesh** + one [us.tractat.kuilt.cluster.ServerCluster] /
 * `RaftRelayHub`. A production [clusterClient] with a pinned `selfPeerId`:
 *
 * 1. Connects to a relay → proposes → commits. This is relay A, unless the first admit there fails
 *    and the client rotates to B.
 * 2. The relay it is on is killed (that relay's accept-loop scope is cancelled — its rooms tear; the
 *    **voter mesh and the other relay keep running**).
 * 3. The client's reconnect loop rotates to the other relay and re-admits **keeping the same
 *    `clientNodeId`**.
 * 4. A subsequent propose commits — on the **same Raft log** (the new entry's index is later
 *    than the pre-failover entry's, and both replicate to the voters).
 *
 * [DialRecordingLoom] is the witness for steps 2 and 3 (#3056). [ClusterClient] does not say which
 * relay it is on, so the test reads it from the client's own dials: the last one names the relay, and
 * its seam must be up when that relay is killed, torn afterwards, and followed by a dial to the other.
 * The kill follows the client rather than always hitting A, because one failed first admit is not a
 * defect. A relay that never admits the client still reds, whichever it is: the other is killed, and
 * nothing is left to commit through.
 *
 * The forced test does the same with the kill before leg 1.
 *
 * ## Why this needs the single-relay-peer addressing fix (#544)
 *
 * Leadership is **not** moved on failover: it stays on whichever voter the election picked
 * (a still-alive voter — only a relay's *host* died, not a voter). The client re-admitted on
 * the surviving relay forwards proposals to the leader through it, even though that relay's
 * `serverPeerId` need not align with the leader voter. That works because the client's
 * player relay transport (over its swappable `ManagedSeam`) wraps every send as
 * `RaftRelay(dest = leader)` addressed to its single relay peer, and the shared
 * `RaftRelayHub` dest-routes it on to the named voter. Without that the post-failover
 * propose would address an absent peer and hang.
 *
 * ## Real-socket discipline
 *
 * [KtorRoomHost] and [us.tractat.kuilt.raft.RaftNode] use real wall-clock delays. Every outer
 * [withTimeout] is a backstop against a wedge, not a measure of how long the work takes: the
 * healthy runs measured below finish far inside them, and the 106% and 107% failures this test
 * recorded in CI were a proposal lost at leg 1, which no wider bound could have saved. Measured at
 * ambient load over 12 runs, not under synthetic saturation, and before leg 1 retried or the forced
 * test existed. The numbers sit beside each constant and are the plain scenario's alone.
 */
class ClusterClientFailoverE2ETest {

    private val pathA = "/ws/failover-relay-a"
    private val pathB = "/ws/failover-relay-b"
    private val serverPeerIdA = PeerId("cluster-relay-a")
    private val serverPeerIdB = PeerId("cluster-relay-b")
    private val roomPattern = Pattern("failover-e2e-room")

    // M=3 voters. Two are "aligned" with a relay's serverPeerId; the third is unaligned.
    private val voterA = NodeId(serverPeerIdA.value)
    private val voterB = NodeId(serverPeerIdB.value)
    private val voterC = NodeId("cluster-voter-c")

    /**
     * M=3 real-socket election timing. A leader's quorum check runs on this same window. Whether that
     * explains the CI step-down is not established, which is tracked by #3038.
     */
    private val raftCfg = RaftConfig(
        electionTimeoutMin = 100.milliseconds,
        electionTimeoutMax = 200.milliseconds,
        heartbeatInterval = 20.milliseconds,
        random = Random(544),
    )

    /**
     * How long one try waits before proposing again. A retry period, not a ceiling. In the plain
     * scenario the first leg-2 try was lost in 12 of 12 measured runs, so this sets how long leg 2
     * takes there. In the forced scenario it sets how long leg 1 takes instead.
     */
    private val proposeRetryPeriod = 3.seconds

    /**
     * Backstop for the first election, measured 197–258 ms. The forced scenario reuses it for the
     * client's first committed entry, a different wait with no measurement.
     */
    private val leaderBackstop = 20.seconds

    /**
     * Backstop for leg 1, retries included. A leg that commits on its first try measured 111–232 ms.
     * The forced scenario needed 2 tries in every run, and a first try lost silently costs a whole
     * [proposeRetryPeriod]. No number was recorded for that path.
     */
    private val leg1Backstop = 20.seconds

    /**
     * Backstop for leg 2, retries included. The plain scenario measured 3003–3012 ms, always 2 tries.
     * No number was recorded for the forced scenario, whose first relay is already gone by then.
     */
    private val leg2Backstop = 40.seconds

    /** Backstop for each voter to see its command. Measured 0–1 ms. */
    private val voterBackstop = 10.seconds

    // The order of these two serials is load-bearing. The voter below folds its stream through
    // ClientSessionTable, which refuses any serial at or below the high-water mark, starting from
    // 0. Leg 1 commits first, so its serial must be the lower one and above 0, or the table would
    // skip cmd2 as a duplicate.
    private val preFailoverRequestId = 1L
    private val failoverRequestId = 7777L

    /**
     * Proposes [command] under the pinned [requestId] until a try commits, within [backstop].
     *
     * A proposal sent while the client is between relays is lost, and `propose` can then hang.
     * [ClusterClient.propose] documents a retry with the same `requestId` after a tear throws, not
     * a time-bounded retry on a silent hang. Bounding the call is one of the undecided options
     * tracked by #3037, and this helper follows that reading until it is decided. A try ends when
     * [proposeRetryPeriod] passes or when the leader it reached has stepped down.
     *
     * This repairs no production defect. The leader step-down that starts the leg-1 sequence is
     * tracked by #3038.
     *
     * Prints the try count, which lands in the test-results XML. It is not asserted: how many tries
     * a run needs depends on the reconnect race.
     */
    private suspend fun proposeUntilCommitted(
        client: ClusterClient,
        leg: String,
        command: ByteArray,
        requestId: Long,
        backstop: Duration,
    ): LogEntry = withTimeout(backstop) {
        var tries = 0
        var committed: LogEntry? = null
        while (committed == null) {
            tries++
            committed = try {
                withTimeoutOrNull(proposeRetryPeriod) { client.propose(command, requestId = requestId) }
            } catch (_: LeadershipLostException) {
                null
            }
        }
        println("$leg committed at index ${committed.index} after $tries tries")
        committed
    }

    @Test
    fun `client fails over to a surviving relay and keeps committing on the same log`() =
        failoverScenario(loseFirstProposal = false)

    /**
     * Forces leg 1's first proposal into a reconnect gap, which the scenario above reaches only
     * when its first admit fails. With a bare `propose` at leg 1 this reds at [leg1Backstop] in every
     * run measured, 3 of 3 against the final suite.
     *
     * Killing the relay stands in for the failed admit. It reproduces the lost forward and not the
     * leader step-down that caused it in CI, so it says nothing about the step-down itself.
     */
    @Test
    fun `client whose first proposal falls in a reconnect gap commits it by retrying`() =
        failoverScenario(loseFirstProposal = true)

    private fun failoverScenario(loseFirstProposal: Boolean) =
        testApplication {
            val clientNodeId = NodeId("cluster-client-failover")

            // Two relay front-ends on the same test application, distinct paths + identities.
            val hostA = KtorRoomHost(application, pathA, serverPeerIdA, roomPattern, InMemoryDeviceKeyStore(), actAs = { ActAs.Device }, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))
            val hostB = KtorRoomHost(application, pathB, serverPeerIdB, roomPattern, InMemoryDeviceKeyStore(), actAs = { ActAs.Device }, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))

            // Pin the loom's selfPeerId to clientNodeId so the client keeps a stable wire
            // identity across the failover reconnect (the #544 prerequisite).
            val clientLoom = DialRecordingLoom(
                KtorClientLoom(
                    httpClient = createClient { install(WebSockets) },
                    selfPeerId = PeerId(clientNodeId.value),
                ),
            )
            val advA = WebSocketAdvertisement("ws://localhost$pathA", serverPeerIdA, "client")
            val advB = WebSocketAdvertisement("ws://localhost$pathB", serverPeerIdB, "client")

            // A voter's committed stream, to prove both commands replicate to the shared mesh.
            // A retry can commit a second copy under the same key: the leader only coalesces a
            // retry of a result it committed in its own tenure, so a retry racing the first copy,
            // or landing after a step-down, appends again. The table is what makes the two slots
            // below mean cmd1 and cmd2 rather than the first two copies.
            val voterSessions = ClientSessionTable()
            val voterCmd1 = CompletableDeferred<ByteArray>()
            val voterCmd2 = CompletableDeferred<ByteArray>()

            val serverScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            val relayScopeA = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            val relayScopeB = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            val clientScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            closingAll(serverScope, relayScopeA, relayScopeB, clientScope) { coroutineScope {
                // ── One shared voter mesh + cluster, two relay hosts ──────────────────
                val cluster = serverScope.serverCluster(
                    host = hostA,
                    voterIds = listOf(voterA, voterB, voterC),
                    raftConfig = raftCfg,
                )

                // Observe one voter's committed log (voterC is unaligned with either relay).
                serverScope.launch {
                    var seen = 0
                    cluster.voterNodes.getValue(voterC).committed
                        .collect { committed ->
                            if (committed is Committed.Entry && voterSessions.shouldApply(committed.entry.dedupKey)) {
                                when (seen++) {
                                    0 -> voterCmd1.complete(committed.entry.command)
                                    1 -> voterCmd2.complete(committed.entry.command)
                                }
                            }
                        }
                }

                // Relay A in its own scope (killable independently); relay B in another.
                relayScopeA.launch { cluster.start() }          // mounts hostA
                relayScopeB.launch { cluster.runRelay(hostB) }  // mounts hostB

                // A leader must exist before admission's awaitLeader/changeMembership runs.
                withTimeout(leaderBackstop) { cluster.awaitLeader() }

                // ── Client: production extension over [advA, advB], round-robin from A ──
                val clusterConfig = ClusterConfig(
                    voters = setOf(voterA, voterB, voterC),
                    learners = setOf(clientNodeId),
                )
                val client: ClusterClient = clientScope.clusterClient(
                    loom = clientLoom,
                    clusterEndpoints = ClusterEndpoints(listOf(advA, advB)),
                    clientNodeId = clientNodeId,
                    clusterConfig = clusterConfig,
                    raftConfig = raftCfg,
                    deviceKeyStore = InMemoryDeviceKeyStore(),
                    actAs = ActAs.Device,
                    deviceId = { "test-device" },
                    clock = { Clock.System.now() },
                )

                val relayScopes = mapOf<Tag, CoroutineScope>(advA to relayScopeA, advB to relayScopeB)

                fun killTheRelayTheClientIsOn(): DialRecordingLoom.Dial {
                    val dial = clientLoom.dials.value.last()
                    assertEquals(SeamState.Woven, dial.seam.state.value, "the client is on the relay about to be killed")
                    relayScopes.getValue(dial.tag).cancel()
                    return dial
                }

                fun assertFailedOverFrom(killed: DialRecordingLoom.Dial) = assertAll(
                    { assertIs<SeamState.Torn>(killed.seam.state.value, "the kill tore the client's own link") },
                    { assertNotEquals(killed.tag, clientLoom.dials.value.last().tag, "and the client is on the other relay") },
                )

                var killed: DialRecordingLoom.Dial? = null
                if (loseFirstProposal) {
                    // A committed entry from the leader means the client knows who leads, so the
                    // proposal below is forwarded into the gap rather than queued for want of one.
                    withTimeout(leaderBackstop) { client.committed.first { it is Committed.Internal } }
                    killed = killTheRelayTheClientIsOn()
                }

                // ── Leg 1: propose → commit ───────────────────────────────────────────
                // Through the relay the client was first admitted on. In the forced scenario that one is
                // already dead, so through the other.
                val cmd1 = "action:before-failover".encodeToByteArray()
                val entry1 = proposeUntilCommitted(client, "leg-1", cmd1, preFailoverRequestId, leg1Backstop)
                assertContentEquals(cmd1, entry1.command, "leg-1 commit payload")

                // ── Kill the client's relay: cancel its scope → rooms tear → client seam tears ──
                // The forced scenario has already done this, and leg 1 was its failover.
                val failedOver = killed ?: killTheRelayTheClientIsOn()

                // ── Leg 2: client rotates to the other relay, re-admits, proposes → commit ──
                // A propose issued during the reconnect gap forwards to a torn seam and is
                // lost (the engine does not auto-resend a forward it believed delivered).
                // This test RETRIES with the same requestId until it lands on the surviving
                // relay, a reading #3037 has yet to decide. The pinned requestId makes it
                // exactly-once for a consumer folding ClientSessionTable, which skips any second
                // copy. This is the #532 "fresh-join + dedup intact" failover path.
                val cmd2 = "action:after-failover".encodeToByteArray()
                val entry2 = proposeUntilCommitted(client, "leg-2", cmd2, failoverRequestId, leg2Backstop)
                assertContentEquals(cmd2, entry2.command, "leg-2 commit payload")
                assertFailedOverFrom(failedOver)

                // Same shared log: leg 2 began only after entry1 committed, so a leader appends
                // cmd2 above it whichever copy entry1 names if leg 1 retried. This is later, not
                // next: when the relay dies after leg 1 the re-admit's config entry sits between them. When
                // it died before leg 1 that entry is not between them, and nothing else need be.
                assertTrue(
                    entry2.index > entry1.index,
                    "post-failover commit (${entry2.index}) extends the same log past ${entry1.index}",
                )

                // Both commands replicated to the shared voter mesh.
                assertContentEquals(cmd1, withTimeout(voterBackstop) { voterCmd1.await() }, "voter sees cmd1")
                assertContentEquals(cmd2, withTimeout(voterBackstop) { voterCmd2.await() }, "voter sees cmd2")

                // ── Teardown ──────────────────────────────────────────────────────────
                client.close()
                clientScope.cancel()
                cluster.close()
                serverScope.cancel()
                relayScopeB.cancel()
            } }
        }
}

/** Remembers every link the client dialled and which relay it dialled, in order. */
private class DialRecordingLoom(private val inner: Loom) : Loom by inner {
    class Dial(val tag: Tag, val seam: Seam)

    private val _dials = MutableStateFlow(emptyList<Dial>())
    val dials: StateFlow<List<Dial>> = _dials.asStateFlow()

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val seam = inner.weave(rendezvous)
        if (rendezvous is Rendezvous.Existing) _dials.update { it + Dial(rendezvous.tag, seam) }
        return seam
    }

    // Delegation would forward these to [inner]'s own, past [weave].
    override suspend fun host(pattern: Pattern): Seam = weave(Rendezvous.New(pattern))

    override suspend fun join(tag: Tag): Seam = weave(Rendezvous.Existing(tag))
}
