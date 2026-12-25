@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.composite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real OS-thread concurrency stress harness — CompositeSeam's data races on `idMap`/`live`/`_plies`/the inbound gate only manifest under genuine cross-thread access.
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Seam
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import us.tractat.kuilt.test.runConcurrencyStress
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Thread-safety probe for [CompositeSeam] (#411).
 *
 * `CompositeSeam` shares several pieces of mutable state across the caller threads
 * (`broadcast`/`sendTo`/`close`) and the dispatcher threads that drive each ply's
 * pumps (`onPlyFrame`, `reconcile`/`attachPly`/`detachPly`, `recomputePeers`):
 *  - `live` (a `LinkedHashMap<PlyId, PlyHandle>`) — iterated by `broadcast`/`sendTo`
 *    while `attachPly`/`detachPly` mutate it on a reconcile coroutine.
 *  - `idMap` (a `mutableMapOf`) — written by `onPlyFrame` (Announce) on each ply's
 *    inbound pump and purged by `detachPly`, while `sendTo`/`recomputePeers` read it.
 *  - the per-origin inbound gate ([PlyInboundGate], documented "not thread-safe — the
 *    composite calls it from a single inbound coroutine") — `accept`ed from every ply's
 *    inbound pump concurrently.
 *  - `nextSeq` and each link's queue — taken together by concurrent `broadcast`/`sendTo` callers.
 *  - the `_plies` read-modify-write (`_plies.value = _plies.value + (id to s)`).
 *
 * The fabric is a genuinely multi-threaded library. The previous implementation was
 * correct only via `withContext(limitedParallelism(1))` confinement; under a real
 * **multi-threaded** dispatcher that confinement is gone and the unguarded maps/gate race.
 * The hazard the migration must remove is a [ConcurrentModificationException] (or corrupt
 * state) thrown out of `broadcast`/`sendTo` while a ply pump mutates `idMap`/`live`/`_plies`
 * or the gate.
 *
 * **JVM-hosted on purpose.** The fix lives in `commonMain`, but the race only manifests
 * under real OS-thread parallelism. wasmJs is single-threaded; Kotlin/Native's pool is
 * too slow for the iteration count. The JVM gives fast, reliable real-thread coverage.
 */
class CompositeSeamConcurrencyTest {

    /**
     * Build a 2-peer composite over several InMemory plies on a **multi-threaded** dispatcher,
     * then hammer it: both peers broadcast hard (so each side's per-ply inbound pumps fire
     * concurrent `onPlyFrame` → `idMap`/gate mutations) while the local side also broadcasts
     * and churns its ply set (attach/detach mutating `live`/`idMap`/`_plies`). Repeated many
     * times to surface the window.
     *
     * Post-migration invariants (asserted):
     *  - No `broadcast`/`sendTo` ever leaks a [ConcurrentModificationException].
     *  - After close, the final state is a [SeamState.Torn].
     *
     * On the pre-migration confinement code run here against `Dispatchers.Default` (NOT
     * `limitedParallelism(1)`), the unguarded `idMap`/`live`/`_plies` maps race and a
     * `broadcast` iterating `live` while a ply pump mutates it (or `onPlyFrame` mutating
     * `idMap` from two pumps at once) throws `ConcurrentModificationException`.
     */
    @Test
    fun broadcastIsRaceFreeAndTeardownIsCleanOnMultiThreadedDispatcher() = runConcurrencyStress { stage ->
        val iterations = 200
        val broadcasters = 4
        val plyCount = 4
        repeat(iterations) { iter ->
            // Real multi-threaded scheduling: NOT limitedParallelism(1).
            val dispatcher = Dispatchers.Default
            val plies = (0 until plyCount).map { PlyId("ply-$it") to (InMemoryLoom() as Loom) }
            val desired = MutableStateFlow(plies)

            val host = CompositeLoom(desired, dispatcher).host(Pattern("host"))
            val joiner = CompositeLoom(desired, dispatcher).join(InMemoryTag("join"))

            // Wait for the two composite peers to discover each other across the plies.
            stage.at("iter=$iter host.peers==2")
            host.peers.first { it.size == 2 }
            stage.at("iter=$iter joiner.peers==2")
            joiner.peers.first { it.size == 2 }

            stage.at("iter=$iter hammer")
            coroutineScope {
                val ready = CompletableDeferred<Unit>()

                // Local senders pound broadcast: iterate `live`, bump `nextSeq`.
                val senders = (0 until broadcasters).map {
                    async(Dispatchers.Default) {
                        ready.await()
                        repeat(50) { runCatchingBroadcast { host.broadcast(byteArrayOf(1)) } }
                    }
                }
                // The remote peer floods frames: each arrival fires the host's per-ply inbound
                // pump (`onPlyFrame` → gate.accept / idMap), several pumps concurrently.
                val flooder = async(Dispatchers.Default) {
                    ready.await()
                    repeat(100) { runCatchingBroadcast { joiner.broadcast(byteArrayOf(2)) } }
                }
                // Ply churn: detach then re-attach a ply, mutating `live`/`idMap`/`_plies`
                // on the reconcile coroutine while the senders iterate `live`.
                val churner = async(Dispatchers.Default) {
                    ready.await()
                    repeat(20) {
                        desired.value = plies.drop(1)
                        desired.value = plies
                    }
                }
                ready.complete(Unit)
                awaitAll(flooder, churner, *senders.toTypedArray())
            }

            host.close()
            joiner.close()
            stage.at("iter=$iter host awaitTorn")
            awaitTorn(host)
            assertIs<SeamState.Torn>(host.state.value, "teardown did not produce a clean Torn state")
        }
    }

    /**
     * Calls that overlap on real threads, `broadcast` and `sendTo` mixed, take one order, and every link carries it
     * (#4518). If a frame took its number and its places in the queues in two steps, two calls could swap on one link.
     */
    @Test
    fun overlappingCallsGoOutInOneOrderOnEveryLink() = runConcurrencyStress { stage ->
        repeat(200) { iter ->
            val rig = RecordedPair()
            stage.at("iter=$iter meet")
            rig.open()
            val calls = 8 * 25
            coroutineScope {
                val heard = async(Dispatchers.Default) { rig.joiner.incoming.take(calls).toList().map { it.toByteArray().toList() } }
                stage.at("iter=$iter send")
                val sent = (0 until 8).map { sender ->
                    async(Dispatchers.Default) {
                        repeat(25) { n ->
                            val frame = byteArrayOf(sender.toByte(), n.toByte())
                            if (n % 2 == 0) rig.host.broadcast(frame) else rig.host.sendTo(rig.joiner.selfId, frame)
                        }
                    }
                }
                sent.awaitAll()
                stage.at("iter=$iter flush")
                assertEquals(FlushOutcome.Drained, rig.host.flush(Duration.INFINITE))
                stage.at("iter=$iter hear")
                val numbers = rig.plies.map { it.numbers.toList() }
                assertEquals((0L until calls).toList(), numbers[0], "iter=$iter ply 0")
                assertEquals((0L until calls).toList(), numbers[1], "iter=$iter ply 1")
                val frames = heard.await()
                assertEquals(calls, frames.toSet().size, "iter=$iter every frame once")
                // The joiner's two readers can swap frames that both links carried in order (#4533). CI has shown it here.
                for ((sender, own) in frames.groupBy({ it[0] }, { it[1].toInt() })) {
                    assertEquals((0 until 25).toList(), own, "iter=$iter caller $sender, broadcasts and sendTos in one order")
                }
            }
            rig.close()
        }
    }

    /**
     * One caller sends Ann a frame, then broadcasts. Bob waits a while for the frame that was not his, so his readers
     * let go of frames in batches, and neither may cut into the other's batch (#4533).
     */
    @Test
    fun twoReadersHandOverOneSendersFramesInOrder() = runConcurrencyStress { stage ->
        repeat(200) { iter ->
            val plies = List(2) { PlyId("ply-$it") to (InMemoryLoom() as Loom) }
            stage.at("iter=$iter meet")
            val host = CompositeLoom(plies, Dispatchers.Default).host(Pattern("host"))
            val ann = CompositeLoom(plies, Dispatchers.Default).join(InMemoryTag("ann"))
            val bob = CompositeLoom(plies, Dispatchers.Default).join(InMemoryTag("bob"))
            host.peers.first { it.size == 3 }
            while ((host as CompositeSeam).peersStrandOrNull()?.idMap?.size != 2 * plies.size) yield()
            coroutineScope {
                val reading = launch(Dispatchers.Default) { ann.incoming.collect { } }
                val heard = async(Dispatchers.Default) { bob.incoming.take(230).toList().map { it.toByteArray().single().toUByte().toInt() } }
                stage.at("iter=$iter send")
                for (n in 0 until 230) {
                    if (n % 20 == 0) host.sendTo(ann.selfId, byteArrayOf(-1))
                    host.broadcast(byteArrayOf(n.toByte()))
                }
                // Let go of whatever still waits behind the last hole.
                repeat(20) { host.broadcast(byteArrayOf(-1)) }
                stage.at("iter=$iter hear")
                assertEquals((0 until 230).toList(), heard.await(), "iter=$iter")
                reading.cancel()
            }
            host.close()
            ann.close()
            bob.close()
        }
    }

    /** Callers cancelled at every stage of a send leave no frame stuck, no room lost and no link silent. */
    @Test
    fun cancelledCallsLeaveEveryQueueWhole() = runConcurrencyStress { stage ->
        repeat(40) { iter ->
            val rig = RecordedPair()
            stage.at("iter=$iter meet")
            rig.open()
            stage.at("iter=$iter send and cancel")
            coroutineScope {
                val reading = launch(Dispatchers.Default) { rig.joiner.incoming.collect { } }
                val senders = List(8) { sender ->
                    launch(Dispatchers.Default) {
                        repeat(25) { n ->
                            // A quarter of the queue each, so some calls wait for room.
                            val call = launch { rig.host.broadcast(ByteArray(PlyLink.MAX_QUEUED_BYTES / 4)) }
                            repeat((sender + n) % 4) { yield() }
                            call.cancelAndJoin()
                        }
                    }
                }
                senders.joinAll()
                stage.at("iter=$iter last")
                rig.host.broadcast(byteArrayOf(1))
                stage.at("iter=$iter flush")
                assertEquals(FlushOutcome.Drained, rig.host.flush(Duration.INFINITE))
                reading.cancel()
            }
            for (ply in rig.plies) {
                val numbers = ply.numbers.toList()
                assertEquals(numbers.sorted().distinct(), numbers, "iter=$iter in order, and none twice")
                assertEquals(1, ply.lastSize, "iter=$iter the last frame went out")
            }
            rig.close()
        }
    }

    /** Two composites on two plies, and the number of every data frame the host's plies took. */
    private class RecordedPair {
        val plies = List(2) { RecordingPly() }
        lateinit var host: Seam
        lateinit var joiner: Seam

        suspend fun open() {
            host = CompositeLoom(plies.mapIndexed { i, ply -> PlyId("ply-$i") to ply }, Dispatchers.Default).host(Pattern("host"))
            joiner = CompositeLoom(plies.mapIndexed { i, ply -> PlyId("ply-$i") to ply.fabric }, Dispatchers.Default)
                .join(InMemoryTag("join"))
            host.peers.first { it.size == 2 }
            // Both plies must list the joiner before the first frame, or one of them rightly misses it.
            plies.forEach { ply -> ply.woven.peers.first { it.size == 2 } }
            // And the host must have heard on both who the joiner is, or a sendTo rightly goes on one alone.
            while ((host as CompositeSeam).peersStrandOrNull()?.idMap?.size != plies.size) yield()
        }

        suspend fun close() {
            host.close()
            joiner.close()
        }
    }

    private class RecordingPly(val fabric: InMemoryLoom = InMemoryLoom()) : Loom by fabric {
        val numbers = ConcurrentLinkedQueue<Long>()

        @Volatile
        var lastSize = 0
        lateinit var woven: Seam

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            woven = fabric.weave(rendezvous)
            return object : Seam by woven {
                override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                    yield()
                    (PlyFrame.decode(payload) as? PlyFrame.Data)?.let {
                        numbers += it.originSeq
                        lastSize = it.payload.size
                    }
                    woven.sendTo(peer, payload)
                }
            }
        }
    }

    /**
     * Run [op]; fail loudly the instant a race exception escapes. A clean closed-seam /
     * not-connected [IllegalStateException] is acceptable once the seam is torn.
     *
     * `ensureActive()` is load-bearing, and the arm below is NOT the narrow catch it looks like:
     * `TimeoutCancellationException` extends `CancellationException` extends **`IllegalStateException`**
     * (#2535), so without it the arm swallows [runConcurrencyStress]'s own cap firing. The cap's
     * cancellation is then re-raised by the `awaitAll` below and the hang report still survives — but
     * the swallow spins this `repeat` loop to completion on an already-cancelled job, which is exactly
     * what the harness's `dispatcherVerdict()` reads as CPU-BOUND on a quiescent hang. It is also one
     * added assertion away from #2528's measured failure, where an arm that asserted on `e.message`
     * threw an `AssertionError` *instead of* the `TimeoutCancellationException` the harness watches
     * for, destroying the whole report. `ensureActive()` rethrows only when THIS job is cancelled, and
     * it rethrows the original `TimeoutCancellationException` — so the harness's by-type watch still
     * matches.
     */
    private suspend fun runCatchingBroadcast(op: suspend () -> Unit) {
        try {
            op()
        } catch (e: ConcurrentModificationException) {
            throw AssertionError("a send leaked a ConcurrentModificationException; composite state is not thread-safe", e)
        } catch (e: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            // Clean closed-seam signal — acceptable.
        }
    }

    private suspend fun awaitTorn(seam: Seam) {
        seam.state.first { it is SeamState.Torn }
    }
}
