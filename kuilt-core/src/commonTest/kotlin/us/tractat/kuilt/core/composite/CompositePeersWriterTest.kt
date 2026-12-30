package us.tractat.kuilt.core.composite

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import us.tractat.kuilt.test.testCapability

/**
 * A [CompositeSeam]'s [Seam.peers] must converge on the plies' true joint reachability — the third strand of
 * the read-modify-write class this file has now seen three times (`state`/#1135, `capability`/#1712,
 * `peers`/#1784).
 *
 * `recomputePeers` snapshotted the reachable set under the lock and published it **outside** the lock, so
 * snapshots were totally ordered and publishes were not. Two things had to change, and either alone leaves
 * the wedge reachable — hence one test each:
 *
 *  1. **[onlyTheWriterPublishesPeers]** — snapshot and publish must both be the one writer's, or
 *     a caller preempted between its lock release and its write lands an older snapshot **last**. There is no
 *     periodic backstop (the fold fires only on a hello, a ply membership change, or a detach), so that
 *     one inverted publish wedges `peers` for the life of the seam.
 *  2. **[aPlyReturningToItsLastDeliveredPeerSetStillLeavesPeersCorrect]** — the fold must read each ply's
 *     **mirrored** peer set, never a live `seam.peers.value`. A `StateFlow` conflates per collector against
 *     *that collector's* last-emitted value, so a ply whose peer set round-trips `X → Y → X` while its pump
 *     is descheduled delivers nothing and requests nothing. The single writer cannot help: the lost thing is
 *     the *trigger*, not the *update*, and there is no request to serialise.
 *
 * ### The harness
 * [DrivenPeersSeam] splits a ply's peer-set movement into [DrivenPeersSeam.set] (move the value, deliver
 * nothing — a pump that has not been dispatched) and [DrivenPeersSeam.runPump] (one iteration of
 * `StateFlowImpl.collect`: deliver only if the value differs from the one this collector last delivered).
 * That is a faithful model of `StateFlow`, not a weakened one, which is what makes a `runPump()` returning
 * `false` legitimate evidence rather than an invented dropped notification.
 *
 * `runPump` delivers by driving the pump's continuation **inline on the calling thread** (`startCoroutine`
 * with no interceptor in the completion's context). So when it returns, the pump has done all it does itself, and
 * whatever it left to another coroutine is still to come. The driver asserts the body completed rather than
 * suspending, so a change that made a pump suspend cannot turn this into a silent no-op.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositePeersWriterTest {

    /**
     * Whoever asks for a recompute neither takes the snapshot nor publishes it: the writer does both. Otherwise two callers could
     * take their snapshots in one order and have them published in the other, and then an older one stands for good.
     *
     * The ply's pump runs here on this very thread, while the writer waits in its dispatcher's queue. Nothing may have
     * changed when the pump returns.
     *
     * **This catches a caller that publishes, and not one that takes the snapshot and leaves the publish to the writer.** No code
     * of a test's runs between a snapshot and its publish, so nothing here can force that order. Only the stress test
     * `CompositeWovenConcurrencyTest` has caught it, and not in every run. It needs `-Pconcurrency.stress.tests=true`.
     */
    @Test
    fun onlyTheWriterPublishesPeers() = runTest {
        val ply = DrivenPeersSeam(A_LOCAL, setOf(A_LOCAL))
        val composite = CompositeLoom(
            plies = listOf(PlyId(PLY_A) to OnePlyLoom(ply)),
            dispatcher = StandardTestDispatcher(testScheduler),
        ).host(Pattern("host"))
        runCurrent()
        ply.set(setOf(A_REMOTE))
        ply.runPump()
        runCurrent()
        ply.delegate.greet(A_REMOTE, VIA_A)
        val both = setOf(composite.selfId, VIA_A)
        assertEquals(both, await(composite) { it == both }, "precondition: the ply's remote is known")

        ply.set(emptySet())
        val delivered = ply.runPump()
        val whileTheWriterWaits = composite.peers.value
        runCurrent()

        assertAll(
            { assertTrue(delivered, "precondition: the pump must deliver the loss, or nobody asks for a recompute") },
            { assertEquals(both, whileTheWriterWaits, "the ply's pump published peers itself, beside the one writer") },
            { assertEquals(setOf(composite.selfId), composite.peers.value, "the writer must publish the loss once it runs") },
        )
        composite.close(CloseReason.Normal)
    }

    /**
     * A ply whose peer set returns to the value its own pump last delivered emits **nothing** — and the
     * composite must still be right, because no request for that transition exists or is owed.
     *
     * Here the lagging ply gains a remote while its pump is descheduled and loses it again before the pump
     * ever runs, so it delivers zero values (asserted). A fold that re-reads `seam.peers.value` catches the
     * transient on a *different* ply's trigger and publishes a peer that is not reachable; the surviving
     * request set is then empty, so nothing corrects it. Serialising the writer cannot help — there is no
     * request to serialise. Only mirroring each ply's *delivered* peer set onto its handle makes the silence
     * harmless, and it does so structurally: a delivery is suppressed exactly when the mirror already holds
     * the right value.
     */
    @Test
    fun aPlyReturningToItsLastDeliveredPeerSetStillLeavesPeersCorrect() = runTest {
        val lagging = DrivenPeersSeam(A_LOCAL, setOf(A_LOCAL))
        val prompt = DrivenPeersSeam(B_LOCAL, setOf(B_LOCAL))
        val composite = CompositeLoom(
            plies = listOf(PlyId(PLY_A) to OnePlyLoom(lagging), PlyId(PLY_B) to OnePlyLoom(prompt)),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        ).host(Pattern("host"))

        // The lagging ply's remote comes, says who it is, and goes. Neither remote is on its transport now.
        lagging.set(setOf(A_REMOTE))
        lagging.runPump()
        lagging.delegate.greet(A_REMOTE, VIA_A)
        val withA = setOf(composite.selfId, VIA_A)
        assertEquals(withA, await(composite) { it == withA }, "precondition: the lagging ply's remote is known")
        lagging.set(setOf(A_LOCAL))
        lagging.runPump()
        val alone = setOf(composite.selfId)
        assertEquals(alone, await(composite) { it == alone }, "precondition: no remote is on its transport yet")

        // The lagging ply's remote arrives — but its pump has not been dispatched, so nothing is delivered.
        lagging.set(setOf(A_REMOTE))
        // The prompt ply's remote arrives and its pump runs. This edge is the ONLY trigger in flight, and a
        // fold that re-reads the plies still sees the lagging ply's remote here: it has not left yet.
        prompt.set(setOf(B_REMOTE))
        prompt.runPump()
        prompt.delegate.greet(B_REMOTE, VIA_B)

        // Now the lagging ply's remote leaves again. Its value is back to what its pump last delivered, so a
        // real StateFlow collector emits NOTHING — asserted, so this test cannot pass by delivering a trigger
        // the production pump would never have received.
        lagging.set(setOf(A_LOCAL))
        assertFalse(
            lagging.runPump(),
            "the lagging pump must deliver nothing — otherwise this test is not modelling StateFlow's " +
                "per-collector conflation and proves nothing",
        )

        val reachable = setOf(composite.selfId, VIA_B)
        assertEquals(
            reachable,
            await(composite) { it == reachable },
            "peers stranded on a peer whose transport membership round-tripped past a descheduled pump — the " +
                "fold read a live ply value that no surviving request would ever re-read. The fold must read " +
                "the peer set the ply's own pump last DELIVERED, mirrored onto its handle.",
        )
        composite.close(CloseReason.Normal)
    }

    /**
     * A ply whose own hello never returns must not freeze the peers fold's only input.
     *
     * `onEach` is sequential and [us.tractat.kuilt.core.Seam.broadcast] is contractually *"suspends until
     * accepted by the local transport"* — unbounded on a backpressured or black-holing transport, with no
     * timeout at the call site. So if one collector both mirrors the peer set **and** says hello, emission *N*'s parked send queues emission *N+1*'s **mirror write** behind it.
     *
     * That is only a wedge *because* the fold reads the mirror: before the mirror existed the fold live-read
     * `seam.peers.value`, so any sibling trigger corrected the composite immediately. Once the mirror is the
     * fold's sole input, a parked send means **no trigger in the system** can observe that ply's true peer
     * set for the duration — `peers` advertises a departed composite peer while `resolveSendTargets`
     * (live-reading, correctly) finds no candidate, so `sendTo` throws
     * [us.tractat.kuilt.core.PeerNotConnected] for a peer `peers` calls reachable. Exactly the inconsistency
     * [CompositeSeam] guards against on the detach path. It clears when the send completes — but under a
     * black-holing transport that never tears (#1655) it does not, which is the class this strand exists to
     * close.
     *
     * So the hello is only queued, and the link's own writer sends it (#4518).
     */
    @Test
    fun aPlyWhoseHelloNeverReturnsStillLetsTheMirrorAdvance() = runTest {
        val plyA = ParkingSeam(FakeSeam(selfId = A_LOCAL, initialPeers = setOf(A_LOCAL)))
        val plyB = FakeSeam(selfId = B_LOCAL, initialPeers = setOf(B_LOCAL, B_REMOTE))
        val composite = CompositeLoom(
            plies = listOf(PlyId(PLY_A) to OnePlyLoom(plyA), PlyId(PLY_B) to OnePlyLoom(plyB)),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        ).host(Pattern("host"))

        // Ply A's remote joins. Its peers pump mirrors {A_LOCAL, A_REMOTE} and queues our hello on the
        // new link, whose send never returns.
        plyA.delegate.addPeer(A_REMOTE)
        plyA.delegate.greet(A_REMOTE, VIA_A, echo = checkNotNull(plyA.lastHello).name)
        plyB.greet(B_REMOTE, VIA_B)
        val both = setOf(composite.selfId, VIA_A, VIA_B)
        assertEquals(both, await(composite) { it == both }, "precondition: both composite peers are reachable")

        // The remote leaves. If the pump sent it itself, this delivery would queue behind the parked send,
        // and the mirror, the fold's only input, would be frozen holding a peer that is gone.
        plyA.delegate.removePeer(A_REMOTE)
        // A surviving trigger drives a fold.
        plyB.greet(B_REMOTE, VIA_B)
        runCurrent()

        val reachable = setOf(composite.selfId, VIA_B)
        val observed = await(composite) { it == reachable }
        assertAll(
            {
                assertTrue(
                    plyA.parkedSends >= 1,
                    "precondition: ply A's hello must actually be parked, or nothing is being modelled",
                )
            },
            {
                assertEquals(
                    setOf(A_LOCAL),
                    plyA.peers.value,
                    "precondition: the ply's TRUE peer set no longer holds the remote",
                )
            },
            {
                assertEquals(
                    reachable,
                    observed,
                    "the peers mirror froze behind this ply's own parked hello, so no trigger could " +
                        "observe its true peer set and `peers` kept advertising a departed peer. Nothing in the " +
                        "peers pump may suspend: queue the hello for the link's writer.",
                )
            },
        )
        composite.close(CloseReason.Normal)
    }

    /**
     * Await a composite peer set matching [predicate] under virtual time, returning the observed value (or
     * the current one if it never matched, so the caller's `assertEquals` names the strand).
     */
    private suspend fun await(composite: Seam, predicate: (Set<PeerId>) -> Boolean): Set<PeerId> {
        withTimeoutOrNull(AWAIT_MILLIS) { composite.peers.first { predicate(it) } }
        return composite.peers.value
    }

    /**
     * A ply seam whose [sendTo] **never returns**, modelling a backpressured or black-holing transport —
     * the `Seam` contract's "suspends until accepted by the local transport" with no bound and no timeout at
     * the composite's call site. Everything else delegates, so its `peers`/`state`/`incoming` behave normally
     * and only the *send* parks.
     */
    private class ParkingSeam(val delegate: FakeSeam) : Seam by delegate {
        var parkedSends: Int = 0
            private set
        var lastHello: PlyFrame.Hello? = null
            private set

        override suspend fun sendTo(peer: PeerId, payload: ByteArray): Nothing {
            parkedSends++
            lastHello = PlyFrame.decode(payload) as? PlyFrame.Hello
            awaitCancellation()
        }
    }

    /** A [Loom] that hands back the one prebuilt ply [Seam] a test drives. */
    private class OnePlyLoom(private val seam: Seam) : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
        override fun capability(): TransportCapability =
            testCapability(setOf(TransportRole.Data), FabricAvailability.Available)
    }

    /**
     * A permanently-`Woven` ply seam whose `peers` is driven in two separable steps, so a test can reproduce
     * a descheduled collector exactly:
     *
     *  - [set] moves the ply's transport peer set (and therefore `peers.value`) with **no** delivery;
     *  - [runPump] runs one iteration of `StateFlowImpl.collect` — re-read the latest value and deliver it
     *    **only if it differs from the value this collector last delivered** — and does so *inline on the
     *    calling thread*.
     */
    private class DrivenPeersSeam(
        selfId: PeerId,
        initial: Set<PeerId>,
        val delegate: FakeSeam = FakeSeam(selfId = selfId, initialPeers = initial + selfId),
    ) : Seam by delegate {
        private var current = Roster(selfId, initial)
        private var lastDelivered: Roster? = null

        // `peers` is a StateFlow, so the composite may legitimately collect it more than once — it attaches a
        // mirror pump. [runPump] drives every subscriber in lockstep; conflation is still tracked against the last value
        // DELIVERED, which is the property these tests turn on.
        private val pumps = mutableListOf<FlowCollector<Roster>>()

        override val peers: StateFlow<Roster> = object : StateFlow<Roster> {
            override val value: Roster get() = current
            override val replayCache: List<Roster> get() = listOf(current)
            override suspend fun collect(collector: FlowCollector<Roster>): Nothing {
                pumps += collector
                // A real collector always delivers its first value (`oldState == null`).
                lastDelivered = current
                collector.emit(current)
                awaitCancellation()
            }
        }

        /** Move the ply's transport peer set without delivering — models a pump that has not been dispatched. */
        fun set(peers: Set<PeerId>) {
            current = Roster(delegate.selfId, peers)
            // The delegate sends only to a peer it lists.
            (delegate.peers.value.others - current).forEach(delegate::removePeer)
            current.others.forEach(delegate::addPeer)
        }

        /** Run one collect-loop iteration for every subscriber; returns whether a value was delivered. */
        fun runPump(): Boolean {
            check(pumps.isNotEmpty()) { "the composite has not subscribed to this ply's peers yet" }
            val latest = current
            if (latest == lastDelivered) return false
            lastDelivered = latest
            val targets = pumps.toList()
            var outcome: Result<Unit>? = null
            val delivery: suspend () -> Unit = { targets.forEach { it.emit(latest) } }
            // No ContinuationInterceptor in the completion's context, so `intercepted()` is a no-op and the
            // body runs inline on this thread instead of being dispatched.
            delivery.startCoroutine(Continuation(EmptyCoroutineContext) { outcome = it })
            checkNotNull(outcome) { "the peers pump suspended; this driver only models a non-suspending one" }
                .getOrThrow()
            return true
        }
    }

    private companion object {
        const val PLY_A = "ply-a"
        const val PLY_B = "ply-b"
        const val AWAIT_MILLIS = 2_000L
        val A_LOCAL = PeerId("ply-a-local")
        val A_REMOTE = PeerId("ply-a-remote")
        val B_LOCAL = PeerId("ply-b-local")
        val B_REMOTE = PeerId("ply-b-remote")
        val VIA_A = PeerId("composite-reachable-via-a")
        val VIA_B = PeerId("composite-reachable-via-b")
    }
}
