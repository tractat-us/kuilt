package us.tractat.kuilt.nw

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a missing `withLock` in NwSeam shows only on real threads. A test dispatcher runs its collectors one at a time.
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.runConcurrencyStress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [NwSeam] on real threads (#2481). Six coroutines and every caller share its table of connections behind one lock, and no test on a
 * test dispatcher would notice if that lock were missing somewhere. The mesh below has a test of its own, `MeshSeamConcurrencyTest`.
 *
 * What fails in a collector is thrown on a coroutine that nobody awaits. The seam goes on looking healthy with that collector dead. So each
 * [Node] keeps what escaped from its scope, and each test asks for it.
 *
 * The name `*ConcurrencyTest` keeps it out of the normal build. The `nw-concurrency-probes` job in CI runs it alone.
 */
class NwSeamConcurrencyTest {

    private class Node(val api: FakeNwApi, val seam: NwSeam, val scope: CoroutineScope, val escaped: List<Throwable>)

    private fun node(radio: FakeNwRadio, index: Int, seed: Int): Node {
        val api = FakeNwApi(radio, deviceId = "dev-$index", serviceName = "svc-$index")
        val escaped = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob() + CoroutineExceptionHandler { _, failure -> escaped += failure })
        return Node(api, NwSeam(PeerId("peer-$index"), api, scope, Random(seed + index)), scope, escaped)
    }

    private fun endpointFor(index: Int) = NwEndpoint(id = "ep-dev-$index", serviceName = "svc-$index")

    private fun dump(round: Int, radio: FakeNwRadio, nodes: List<Node>): String =
        nodes.joinToString("\n", prefix = "round=$round liveLinks=${radio.liveLinkCount} openedLinks=${radio.openedLinkCount}\n") {
            "  ${it.seam.selfId.value}: ${it.seam.formationSnapshot()}"
        }

    /**
     * A hub dials its peers again and again while it sends to them and its state is dumped. So connections come, lose to another and go, on every one of the
     * hub's collectors at once.
     */
    @Test
    fun nothingEscapesWhileConnectionsComeAndGo() = runConcurrencyStress { stage ->
        var linksOpened = 0
        var leftToTheBinding = 0
        val changesSeen = AtomicInteger()
        repeat(CHURN_ROUNDS) { round ->
            val radio = FakeNwRadio()
            val nodes = (0..PEERS).map { node(radio, it, round * 100) }
            val hub = nodes.first()
            val apps = RealThreadTestScope(Dispatchers.Default)
            for (node in nodes) apps.launch { node.seam.incoming.collect {} }

            stage.at("round=$round the peers meet the hub") { dump(round, radio, nodes) }
            for (peer in 1..PEERS) hub.api.connect(endpointFor(peer))
            hub.seam.peers.first { it.size == nodes.size }

            stage.at("round=$round the hub dials them again") { dump(round, radio, nodes) }
            coroutineScope {
                val sender = launch(Dispatchers.Default) {
                    while (isActive) {
                        hub.seam.broadcast(byteArrayOf(1))
                        delay(1.milliseconds)
                    }
                }
                val watcher = launch(Dispatchers.Default) {
                    var last = emptyList<String>()
                    while (isActive) {
                        val now = hub.seam.formationSnapshot().connections.map { it.connId }
                        if (now != last) changesSeen.incrementAndGet()
                        last = now
                        delay(1.milliseconds)
                    }
                }
                (1..PEERS).map { peer ->
                    async(Dispatchers.Default) {
                        repeat(REDIALS) {
                            hub.api.connect(endpointFor(peer))
                            delay(DIAL_SPACING)
                        }
                    }
                }.awaitAll()
                sender.cancel()
                watcher.cancel()
            }
            val everyone = nodes.map { it.seam.selfId }.toSet()
            for (node in nodes.drop(1)) node.seam.peers.first { it.size == 2 }
            assertEquals(everyone, hub.seam.peers.value, dump(round, radio, nodes))

            stage.at("round=$round everybody closes") { dump(round, radio, nodes) }
            coroutineScope { for (node in nodes) launch(Dispatchers.Default) { node.seam.close() } }
            for (node in nodes) node.seam.tornDown.await()

            linksOpened += radio.openedLinkCount
            // A dial of the last moment, whose opening a seam had not read when it closed. The binding hangs those up, and most rounds have none.
            leftToTheBinding += radio.leftToTheBinding.size
            assertAll(
                { assertNothingEscaped(nodes, round, radio) },
                { assertEquals(0, radio.liveLinkCount, "a connection was left open: ${dump(round, radio, nodes)}") },
                { apps.assertNoneEscaped() },
            )
            apps.cancel()
        }
        println("nw-probe.rig-receipt test=churn rounds=$CHURN_ROUNDS linksOpened=$linksOpened leftToTheBinding=$leftToTheBinding changesSeen=$changesSeen")
        assertAll(
            { assertEquals(CHURN_ROUNDS * PEERS * (REDIALS + 1), linksOpened, "a dial opened no link") },
            { assertTrue(changesSeen.get() >= CHURN_ROUNDS, "the table of connections hardly changed under load: $changesSeen times") },
        )
    }

    /** The peers of a hub leave while several callers send to them. A send may be refused by a seam that is closed, and fail in no other way. */
    @Test
    fun aBroadcastWhilePeersLeaveIsSentOrRefusedCleanly() = runConcurrencyStress { stage ->
        repeat(BROADCAST_ROUNDS) { round ->
            val radio = FakeNwRadio()
            val nodes = (0..PEERS).map { node(radio, it, round * 100) }
            val hub = nodes.first()
            for (peer in 1..PEERS) hub.api.connect(endpointFor(peer))
            hub.seam.peers.first { it.size == nodes.size }

            stage.at("round=$round they send and leave") { dump(round, radio, nodes) }
            coroutineScope {
                repeat(SENDERS) { launch(Dispatchers.Default) { repeat(SENDS) { hub.seam.broadcast(byteArrayOf(1)) } } }
                nodes.drop(1).forEachIndexed { turn, peer ->
                    launch(Dispatchers.Default) {
                        delay(turn.milliseconds)
                        peer.seam.close()
                    }
                }
            }
            hub.seam.peers.first { it.size == 1 }

            stage.at("round=$round the hub closes under its senders") { dump(round, radio, nodes) }
            coroutineScope {
                repeat(SENDERS) {
                    launch(Dispatchers.Default) {
                        try {
                            while (true) hub.seam.broadcast(byteArrayOf(1))
                        } catch (_: SeamTorn) {
                            // The one refusal that a closed seam gives.
                        }
                    }
                }
                launch(Dispatchers.Default) { hub.seam.close() }
            }
            hub.seam.tornDown.await()
            assertAll(
                { assertEquals(setOf(hub.seam.selfId), hub.seam.peers.value) },
                { assertNothingEscaped(nodes, round, radio) },
            )
            nodes.forEach { it.scope.cancel() }
        }
    }

    /** Peers dial a hub as it closes. None of them may be listed, or left with an open connection, once it has (#2648). */
    @Test
    fun aHubThatClosesUnderADialKeepsNothing() = runConcurrencyStress { stage ->
        var openingAsItClosed = 0
        repeat(CLOSE_ROUNDS) { round ->
            val radio = FakeNwRadio()
            val nodes = (0..PEERS).map { node(radio, it, round * 1000) }
            val hub = nodes.first()

            stage.at("round=$round they dial and it closes") { dump(round, radio, nodes) }
            coroutineScope {
                for (peer in nodes.drop(1)) {
                    launch(Dispatchers.Default) {
                        try {
                            peer.api.connect(endpointFor(0))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // The hub was gone first.
                        }
                    }
                }
                launch(Dispatchers.Default) {
                    withTimeoutOrNull(2.seconds) { hub.seam.peers.first { it.size > 1 } }
                    if (hub.seam.formationSnapshot().connections.any { it.answer == "OPENING" }) openingAsItClosed++
                    hub.seam.close()
                }
            }
            hub.seam.tornDown.await()
            assertAll(
                { assertTrue(hub.seam.state.value is SeamState.Torn) },
                { assertEquals(setOf(hub.seam.selfId), hub.seam.peers.value, dump(round, radio, nodes)) },
                { assertNothingEscaped(nodes, round, radio) },
            )
            nodes.forEach { it.scope.cancel() }
        }
        println("nw-probe.rig-receipt test=close rounds=$CLOSE_ROUNDS openingAsItClosed=$openingAsItClosed")
        assertTrue(openingAsItClosed >= CLOSE_ROUNDS / 30, "the hub had a link still opening in only $openingAsItClosed of $CLOSE_ROUNDS rounds")
    }

    private fun assertNothingEscaped(nodes: List<Node>, round: Int, radio: FakeNwRadio) {
        val escaped = nodes.flatMap { node -> node.escaped.map { "${node.seam.selfId.value}: $it" } }
        if (escaped.isEmpty()) return
        throw AssertionError("a collector of a seam died of $escaped. ${dump(round, radio, nodes)}", nodes.first { it.escaped.isNotEmpty() }.escaped.first())
    }

    private companion object {
        const val PEERS = 5
        const val CHURN_ROUNDS = 40
        const val REDIALS = 8

        /** The fake radio holds up a sender whose far end is behind, so dials with no gap between them would measure that. */
        val DIAL_SPACING = 3.milliseconds

        const val BROADCAST_ROUNDS = 60
        const val SENDERS = 4
        const val SENDS = 100

        const val CLOSE_ROUNDS = 150
    }
}
