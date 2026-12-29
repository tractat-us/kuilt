package us.tractat.kuilt.nw

import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.conformance.DeadLink
import us.tractat.kuilt.conformance.DeadLinkPair
import us.tractat.kuilt.conformance.DeadLinkRig
import us.tractat.kuilt.conformance.Favours
import us.tractat.kuilt.conformance.LateLoser
import us.tractat.kuilt.conformance.LateLoserSeen
import us.tractat.kuilt.conformance.MeshConformanceSuite
import us.tractat.kuilt.conformance.MeshReturn
import us.tractat.kuilt.conformance.RedialInDoubt
import us.tractat.kuilt.conformance.StallRig
import us.tractat.kuilt.conformance.StalledMember
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam

/**
 * Verifies that a full mesh of [NwLoom]s satisfies every invariant in [MeshConformanceSuite] —
 * the REAL N-peer evidence that earns `reach = DIRECT` (not a vacuous
 * 2-peer claim). Absorbs the old "3-loom smoke" into the shared TCK.
 *
 * ## How the mesh forms
 * [newMeshOfSize] stands up `n` distinct [NwLoom]s (one [FakeNwApi] per simulated device) on ONE
 * [FakeNwRadio], all sharing the same [SERVICE_TYPE]. It weaves them **concurrently** (peer 0 hosts,
 * the rest join — the roles are symmetric anyway: every peer advertises + browses + auto-dials). As
 * each device comes up its advertise notifies existing browsers and its browse finds existing
 * listeners, so every pair discovers each other and dials; the double-dial is deduped by [NwSeam].
 * After all weaves return (each already has ≥1 peer), it waits for every seam's roster to converge
 * to all `n` identities before returning — satisfying the suite's "all connections established" precondition.
 */
class NwMeshConformanceTest : MeshConformanceSuite() {

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
    }

    override suspend fun newMeshOfSize(n: Int): List<Seam> = coroutineScope {
        val radio = FakeNwRadio()
        val looms = (0 until n).map { i ->
            NwLoom(
                FakeNwApi(radio, deviceId = "dev-$i", serviceName = "dev-$i"),
                serviceType = SERVICE_TYPE,
                random = Random(i.toLong()),
            )
        }
        // Weave concurrently so the peers can discover and dial each other while each awaits its
        // first connection (a sequential weave would deadlock: the first peer has no one to connect to yet).
        val seams = looms.mapIndexed { i, loom ->
            async {
                if (i == 0) loom.host(Pattern("mesh"))
                else loom.join(InMemoryTag(sessionName = "mesh", peerKey = "dev-$i"))
            }
        }.awaitAll()
        // Await full-mesh convergence: every peer's roster reaches all n identities.
        seams.forEach { seam -> seam.peers.first { it.size == n } }
        seams
    }

    /** A queue and a stall timer for each link (#4368), so [NwLoom.DEFAULT_STALL_BOUND] is all it can cost. */
    override fun stalledMember(): StalledMember = StalledMember.IsLetGo(StallRig(patience = NwLoom.DEFAULT_STALL_BOUND * 2))

    /** The count in each hello decides before the nonce does (#4372). */
    override fun deadLink(): DeadLink = DeadLink.LetsThePeerBack(
        DeadLinkRig(
            setOf(MeshReturn.ON_THE_SAME_SEAM), step = NwSeam.DEFAULT_DRAIN_BOUND * 2, patience = 60.seconds,
            inDoubt = RedialInDoubt.LeftToTheDraw("a seam cannot be told that a link is in doubt. It can on the shared mesh (#4572, step 5)"),
            lateLoser = LateLoser.ComesLate("a seam waits for no link that is still opening. The shared mesh does (#4572, step 5)"),
            strangers = { favours -> NwPair(favours).also { it.start() } },
        ) { favours, _ -> NwPair(favours).also { it.dialAgain() } },
    )

    /** Two seams on one radio. `NwLoom` would dial again by itself, so this has the seams alone. */
    private class NwPair(favours: Favours) : DeadLinkPair {
        private val radio = FakeNwRadio()
        private val awakeApi = FakeNwApi(radio, deviceId = "awake", serviceName = "awake")
        private val asleepApi = FakeNwApi(radio, deviceId = "asleep", serviceName = "asleep")
        private val awakesAir = OnTheAir(awakeApi)
        private val asleepsAir = OnTheAir(asleepApi)
        private lateinit var link: Link
        private val dead = mutableSetOf<NwConnectionId>()

        /** What is sent on these waits. The hello is the first of it, so the far end has the link later. */
        private val held = mutableMapOf<NwConnectionId, CompletableDeferred<Unit>>()

        /** The fake refuses a send on a dead link, so an end that sends would find out. A real one takes it for a while. */
        private inner class OnTheAir(private val api: NwApi) : NwApi by api {
            private val late = mutableMapOf<NwConnectionId, MutableList<NwBytesReceived>>()
            private val here = Channel<NwBytesReceived>(Channel.UNLIMITED)

            /** How many chunks have come on each link. */
            val chunksIn = mutableMapOf<NwConnectionId, Int>()

            override val bytesReceived: Flow<NwBytesReceived> = channelFlow {
                launch { for (chunk in here) send(chunk) }
                api.bytesReceived.collect { chunk ->
                    chunksIn[chunk.connectionId] = (chunksIn[chunk.connectionId] ?: 0) + 1
                    late[chunk.connectionId]?.add(chunk) ?: here.send(chunk)
                }
            }

            /** What comes on this link stays outside until [letIn]. */
            fun holdBack(connectionId: NwConnectionId) {
                late[connectionId] = mutableListOf()
            }

            fun letIn(connectionId: NwConnectionId) {
                late.remove(connectionId)?.forEach { here.trySend(it) }
            }

            override suspend fun send(connectionId: NwConnectionId, bytes: ByteArray) {
                held[connectionId]?.await()
                if (connectionId !in dead) api.send(connectionId, bytes)
            }
        }
        private val scope = CoroutineScope(SupervisorJob())
        override lateinit var awake: Seam
        override lateinit var asleep: Seam
        private val draws = List(2) { favours.nonces() }

        suspend fun start() {
            val own = CoroutineScope(currentCoroutineContext().minusKey(Job) + scope.coroutineContext[Job]!!)
            awake = NwSeam(PeerId("awake"), awakesAir, own, draws[0])
            asleep = NwSeam(PeerId("asleep"), asleepsAir, own, draws[1])
            yield() // so that both hear the radio
        }

        /** Also how the pair first meets. */
        override suspend fun dialAgain() {
            if (!::awake.isInitialized) start()
            link = radio.connect("awake", NwEndpoint(id = "ep-asleep", serviceName = "asleep"))
        }

        override suspend fun redialInDoubt() = dialAgain()

        override suspend fun redialFromBothEnds() {
            val gate = CompletableDeferred<Unit>()
            for ((from, to) in listOf("awake" to "asleep", "asleep" to "awake")) {
                // Before the seams have heard of it.
                held[checkNotNull(radio.connect(from, NwEndpoint(id = "ep-$to", serviceName = to)).endOn(from))] = gate
            }
            delay(NwSeam.DEFAULT_DRAIN_BOUND / 10)
            gate.complete(Unit)
        }

        override suspend fun crossWithALateLoser(reader: PeerId): LateLoserSeen {
            val (writes, reads) = if (reader.value == "asleep") "awake" to "asleep" else "asleep" to "awake"
            val (writers, readers) = if (reader.value == "asleep") awakesAir to asleepsAir else asleepsAir to awakesAir
            val writersLink = radio.connect(writes, NwEndpoint(id = "ep-$reads", serviceName = reads))
            val readersLink = radio.connect(reads, NwEndpoint(id = "ep-$writes", serviceName = writes))
            // Before the seams have heard of them.
            val loserHere = checkNotNull(writersLink.endOn(reads)).also { readers.holdBack(it) }
            val winnerThere = checkNotNull(readersLink.endOn(writes)).also { writers.holdBack(it) }
            // A hello, and a frame behind it.
            while ((readers.chunksIn[loserHere] ?: 0) < 2) delay(1.milliseconds)
            writers.letIn(winnerThere)
            // A hello, and more than a goodbye.
            val moved = withTimeoutOrNull(NwSeam.DEFAULT_DRAIN_BOUND / 2) {
                while ((readers.chunksIn[checkNotNull(readersLink.endOn(reads))] ?: 0) < 4) delay(1.milliseconds)
            }
            readers.letIn(loserHere)
            return if (moved != null) LateLoserSeen.YES else LateLoserSeen.NO
        }

        override suspend fun die() = dieUnseenBy("asleep" to asleepApi)

        override suspend fun dieUnnoticed() = dieUnseenBy("awake" to awakeApi, "asleep" to asleepApi)

        private suspend fun dieUnseenBy(vararg ends: Pair<String, FakeNwApi>) {
            for ((name, api) in ends) {
                dead += checkNotNull(link.endOn(name))
                api.dropCloseEvents = true
                api.reportsCloseStates = false
            }
            radio.disconnect("awake", checkNotNull(link.endOn("awake")))
            for ((_, api) in ends) {
                api.dropCloseEvents = false
                api.reportsCloseStates = true
            }
        }

        override suspend fun release() {
            awake.close()
            asleep.close()
            scope.cancel()
        }
    }
}
