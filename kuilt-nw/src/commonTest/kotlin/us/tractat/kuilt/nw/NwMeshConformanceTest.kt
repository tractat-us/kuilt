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
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_DRAIN_BOUND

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

    override fun deadLink(): DeadLink = DeadLink.LetsThePeerBack(
        DeadLinkRig(
            setOf(MeshReturn.ON_THE_SAME_SEAM), step = DEFAULT_MESH_DRAIN_BOUND * 2, patience = 60.seconds,
            inDoubt = RedialInDoubt.LeftToTheDraw("NwLoom does not tell the mesh that it doubts a link"), lateLoser = LateLoser.KeepsTheOrder,
            strangers = { favours -> NwPair(favours).also { it.start() } },
        ) { favours, _ -> NwPair(favours).also { it.dialAgain() } },
    )

    private class Raised(private val draws: Random) : Random() {
        override fun nextBits(bitCount: Int): Int = draws.nextBits(bitCount)
        override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
            draws.nextBytes(array, fromIndex, toIndex).also { for (i in fromIndex until toIndex) it[i] = (it[i] + 100).toByte() }
    }

    /** Two seams on one radio. `NwLoom` would dial again by itself, so this has the seams alone. */
    private class NwPair(favours: Favours) : DeadLinkPair {
        private val radio = FakeNwRadio()
        private val awakesAir = OnTheAir(FakeNwApi(radio, deviceId = "awake", serviceName = "awake"))
        private val asleepsAir = OnTheAir(FakeNwApi(radio, deviceId = "asleep", serviceName = "asleep"))
        private lateinit var link: Link

        /** The radio takes what is sent on these and it goes nowhere, as on a phone that has not noticed yet. The fake would refuse it. */
        private val dead = mutableSetOf<NwConnectionId>()

        /** What is sent on these waits, from the first byte on. So the far end has the link later. */
        private val held = mutableMapOf<NwConnectionId, CompletableDeferred<Unit>>()

        private inner class OnTheAir(val api: FakeNwApi) : NwApi by api {
            /** All but the greeting's first frame waits here until [letOpen], so this end has the link later than the far one. */
            private val late = mutableMapOf<NwConnectionId, MutableList<NwBytesReceived>>()
            private val here = Channel<NwBytesReceived>(Channel.UNLIMITED)

            override val bytesReceived: Flow<NwBytesReceived> = channelFlow {
                launch { for (chunk in here) send(chunk) }
                api.bytesReceived.collect { chunk ->
                    val waiting = late[chunk.connectionId]
                    waiting?.add(chunk)
                    if (waiting == null || waiting.size == 1) here.send(chunk)
                }
            }

            fun opensLate(connectionId: NwConnectionId) {
                late[connectionId] = mutableListOf()
            }

            fun letOpen(connectionId: NwConnectionId) {
                late.remove(connectionId)?.drop(1)?.forEach { here.trySend(it) }
            }

            override suspend fun send(connectionId: NwConnectionId, bytes: ByteArray) {
                held[connectionId]?.await()
                if (connectionId !in dead) api.send(connectionId, bytes)
            }
        }
        private val scope = CoroutineScope(SupervisorJob())
        override lateinit var awake: NwSeam
        override lateinit var asleep: NwSeam

        /** The two draw different ones. Two links that open at one moment would otherwise tie in full, which no real draw does. */
        private val draws = listOf(favours.nonces(), Raised(favours.nonces()))

        suspend fun start() {
            val own = CoroutineScope(currentCoroutineContext().minusKey(Job) + scope.coroutineContext[Job]!!)
            awake = NwSeam(PeerId("awake"), awakesAir, own, draws[0])
            asleep = NwSeam(PeerId("asleep"), asleepsAir, own, draws[1])
            yield() // so that both hear the radio
        }

        /** Also how the pair first meets. */
        override suspend fun dialAgain() {
            if (!::awake.isInitialized) start()
            link = dial("awake", "asleep")
        }

        private suspend fun dial(from: String, to: String): Link = radio.connect(from, NwEndpoint(id = "ep-$to", serviceName = to))

        override suspend fun redialInDoubt() = dialAgain()

        override suspend fun redialFromBothEnds() {
            val gate = CompletableDeferred<Unit>()
            for ((from, to) in listOf("awake" to "asleep", "asleep" to "awake")) {
                // Before the seams have heard of it.
                held[checkNotNull(dial(from, to).endOn(from))] = gate
            }
            delay(DEFAULT_MESH_DRAIN_BOUND / 10)
            gate.complete(Unit)
        }

        override suspend fun crossWithALateLoser(reader: PeerId): LateLoserSeen {
            val (writer, readers) = if (reader == asleep.selfId) awake to asleep else asleep to awake
            val (writersAir, readersAir) = if (reader == asleep.selfId) awakesAir to asleepsAir else asleepsAir to awakesAir
            // Before the seams have heard of either.
            val loser = checkNotNull(dial(writer.selfId.value, reader.value).endOn(reader.value)).also { readersAir.opensLate(it) }
            val winner = checkNotNull(dial(reader.value, writer.selfId.value).endOn(writer.selfId.value)).also { writersAir.opensLate(it) }
            until { writer.links().any { it.isLive && it.framesOut > 0 } }
            writersAir.letOpen(winner)
            until { writer.formationSnapshot().connections.none { it.answer == "OPENING" } }
            val moves = writer.formationSnapshot().connections.single { it.connId == winner.value }.answer.startsWith("Live")
            if (moves) until { readers.links().any { it.isLive && it.framesIn >= 3 } }
            readersAir.letOpen(loser)
            return if (moves) LateLoserSeen.YES else LateLoserSeen.NO
        }

        private fun NwSeam.links() = formationSnapshot().links

        private suspend fun until(isSo: () -> Boolean) {
            while (!isSo()) delay(1.milliseconds)
        }

        override suspend fun die() = dieUnseenBy("asleep" to asleepsAir.api)

        override suspend fun dieUnnoticed() = dieUnseenBy("awake" to awakesAir.api, "asleep" to asleepsAir.api)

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
