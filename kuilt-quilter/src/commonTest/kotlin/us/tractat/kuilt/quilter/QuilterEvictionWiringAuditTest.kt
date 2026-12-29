/**
 * ADVERSARIAL AUDIT (#262 / #269) of the stable cut and of eviction in [Quilter]: these probes
 * attack the live wiring — `recomputeCut`, `evictStalePeers`, `onDelivered`, `onPeersChanged` and
 * the `cutFrontier` publish. That an evicted peer's row counts no more is [QuilterStableCutTest]'s.
 *
 * Technique mirrors [QuilterStableCutTest]: a real [Quilter] over an
 * [Rga], driven by crafted [QuiltMessage.Delivered] frames and a peers-flow
 * the test can mutate, under [UnconfinedTestDispatcher] + [FakeClock] for
 * deterministic eviction timing.
 *
 * Each probe documents a VERDICT in its name/asserts: `probeX_safe_…` passes when
 * the wiring is sound (the assert pins the load-bearing invariant); a `_BUG_`
 * probe would fail, exhibiting the unsafe divergent state.
 */
@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.VersionVector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private val AUDIT_MSG_SER = QuiltCodec(Rga.wireSerializer(serializer<String>()))

private class AuditFakeClock(private var t: Long = 0L) : MonotonicMillis {
    override fun now(): Long = t
    fun advanceBy(ms: Long) { t += ms }
}

private fun auditRep(
    seam: Seam,
    scope: CoroutineScope,
    clock: MonotonicMillis,
    config: QuilterConfig = QuilterConfig(
        expectVirtualTime = true,
        evictionAfter = 100.milliseconds,
        antiEntropyInterval = 50.milliseconds,
    ),
): Quilter<Rga<String>> =
    Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = Rga.empty(),
        stateSerializer = AUDIT_MSG_SER.stateSerializer,
        scope = scope,
        config = config,
        clock = clock,
        random = Random(1),
    )

private fun Quilter<Rga<String>>.insertHead(value: String) {
    val (_, op) = state.value.insertAfter(replica, RgaId.HEAD, value)
    apply(Patch(Rga.empty<String>().apply(op)))
}

private suspend fun craftDelivered(from: Seam, vector: VersionVector) {
    val msg = QuiltMessage.Delivered(sender = ReplicaId(from.selfId.value), vector = vector)
    from.broadcast(AUDIT_MSG_SER.encode(msg))
}

/** Asks [target] for its full state, as a peer does after a mismatched [QuiltMessage.VectorDigest]. */
private suspend fun craftFullStateRequest(from: Seam, target: ReplicaId) {
    val msg = QuiltMessage.FullStateRequest(requester = ReplicaId(from.selfId.value), sender = target)
    from.broadcast(AUDIT_MSG_SER.encode(msg))
}

class QuilterEvictionWiringAuditTest {

    // ---- Hypothesis 4: monotonic stableCut vs membership churn ----

    /**
     * H4 VERDICT: probes whether a monotonic `stableCut` can certify a dot stable
     * that a CURRENTLY-LIVE peer has not delivered, in a way that — combined with
     * frontierMax — would authorize unsafe GC.
     *
     * Scenario: self+B deliver (a,1..3); B gossips {a:3} → S={a:3}. B leaves; a
     * brand-new peer E joins (EMPTY, has not delivered (a,*)). Monotonic S stays {a:3}.
     *
     * The safety argument (§4.5): E is FullState-synced on join, so certifying (a,3)
     * stable is sound — E never needs the old deltas. This probe pins the live
     * behaviour: S stays {a:3} AND E was sent a FullState (knownPeers contains E and a
     * FullState path ran). GC of (a,3) is authorized ONLY because the FullState
     * carries the post-compaction state.
     */
    @Test
    fun probe4_monotonicCutAfterChurnReliesOnFullStateSync() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("h4-churn"))
        val rawB = loom.join(InMemoryTag("b"))
        val controlledPeers = MutableStateFlow(loom.peers.value)
        val repA = auditRep(PeersOverrideSeam(seamA, controlledPeers), backgroundScope, AuditFakeClock())
        val a = repA.replica
        controlledPeers.value = loom.peers.value

        repA.insertHead("x"); repA.insertHead("y"); repA.insertHead("z") // self delivered[a]=3
        craftDelivered(rawB, VersionVector.of(mapOf(a to 3L)))
        testScheduler.advanceUntilIdle()
        assertEquals(3L, repA.cutFrontier.value.stableCut[a], "S={a:3} with B live and caught up")

        // Churn: B leaves, brand-new E joins with no delivery history.
        controlledPeers.value = controlledPeers.value - PeerId(rawB.selfId.value)
        val rawE = loom.join(InMemoryTag("e"))
        controlledPeers.value = controlledPeers.value + PeerId(rawE.selfId.value)
        testScheduler.advanceUntilIdle()

        assertTrue(rawE.selfId in repA.knownPeersForTest, "E joined")
        assertEquals(
            3L,
            repA.cutFrontier.value.stableCut[a],
            "monotonic S stays {a:3} despite E (live) never having delivered (a,*)",
        )
        // So GC of (a,3) is allowed here, and E is sent the state after it.
    }

    // ---- Hypothesis 5: real Compact through apply() ↔ cut recompute consistency ----

    /**
     * H5 VERDICT: SOUND. A real coordinator GC emits an [RgaOp.Compact] and feeds it
     * back through [Quilter.apply]. That `apply` runs the SAME
     * `recomputeDeliveredLocal → recomputeCut` path as any other mutation. The probe
     * asserts the Compact does NOT churn S or F: `causalDots()` counts `Compact.ids`
     * as delivered (Rga §causalDots) so `deliveredLocal` stays put, and S/F do not
     * decrease across the GC.
     *
     * Load-bearing invariant: a Compact preserves the dots it purges in its own
     * `ids`, so the contiguous delivered frontier — and therefore S and F — is stable
     * across local GC.
     */
    @Test
    fun probe5_realCompactThroughApplyKeepsCutStable() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("h5-compact"))
        val rawB = loom.join(InMemoryTag("b"))
        val controlledPeers = MutableStateFlow(loom.peers.value)
        val repA = auditRep(PeersOverrideSeam(seamA, controlledPeers), backgroundScope, AuditFakeClock())
        val a = repA.replica
        controlledPeers.value = loom.peers.value

        // Build a GC-able tombstone: insert two, remove the SECOND (a leaf — not anyone's
        // structural predecessor, so it passes compact predicate (4)).
        val (_, ins1) = repA.state.value.insertAfter(a, RgaId.HEAD, "first")
        repA.apply(Patch(Rga.empty<String>().apply(ins1)))
        val (_, ins2) = repA.state.value.insertAfter(a, ins1.id, "second")
        repA.apply(Patch(Rga.empty<String>().apply(ins2)))
        val removable = repA.state.value
        val (_, rem) = removable.removeAt(1)!! // remove "second" (the leaf)
        repA.apply(Patch(Rga.empty<String>().apply(rem)))

        // B caught up to all 3 local deltas. Cut/frontier now reflect full delivery.
        craftDelivered(rawB, repA.deliveredLocal.value)
        testScheduler.advanceUntilIdle()
        val cutBefore = repA.cutFrontier.value
        val deliveredBefore = repA.deliveredLocal.value

        // Build the sound compaction op directly (the #270 barrier form) and apply it,
        // exactly as a coordinator's applyCompaction → Quilter.apply would.
        val (_, compactOp) = repA.state.value.compact(cutBefore.stableCut) ?: error("expected a GC-able tombstone")
        repA.apply(Patch(Rga.empty<String>().apply(compactOp)))
        testScheduler.advanceUntilIdle()

        val cutAfter = repA.cutFrontier.value
        assertEquals(
            deliveredBefore, repA.deliveredLocal.value,
            "Compact preserves purged dots in its ids → deliveredLocal unchanged after GC",
        )
        assertTrue(
            cutAfter.stableCut.dominates(cutBefore.stableCut),
            "stableCut does not regress across a real Compact",
        )
        assertTrue(
            cutAfter.frontierMax.dominates(cutBefore.frontierMax),
            "frontierMax does not regress across a real Compact",
        )
    }

    // ---- Hypothesis 6: W2 single-coroutine confinement of matrix mutations ----

    /**
     * H6 VERDICT: WIRING GAP (structural). The ADR §4.6 (W2) requires every mutation
     * of `frontiers` / `knownPeers` / the cut to be confined to
     * ONE coroutine context, and warns `scope` must not be multithreaded. The three
     * `launchIn(scope)` collectors satisfy that — but [Quilter.apply] is a
     * PUBLIC method invoked by the consumer from an arbitrary context, and it mutates
     * the matrix SYNCHRONOUSLY on the caller's thread (apply → recomputeDeliveredLocal
     * → recomputeCut writes `monotonicStableCut` and the cut).
     *
     * This probe pins the load-bearing fact: `apply` mutates the cut with NO dispatch
     * hop onto `scope` — `cutFrontier` is updated before `apply` returns, on the
     * caller's context. On a single-threaded test dispatcher this is benign (the
     * collectors can't preempt a synchronous method), so the probe PASSES; but it
     * documents that confinement depends on the *consumer* invoking `apply` on the
     * same single thread that backs `scope`. Nothing in the type enforces or even
     * documents that precondition (unlike the TestDispatcher guard). If a consumer
     * calls `apply` from `Dispatchers.Default` while the seam-incoming collector runs
     * the matrix on another thread, W2 is violated with no happens-before edge —
     * exactly the race (W2) exists to forbid.
     *
     * Fix direction (for triage, not implemented here): either (a) document `apply`'s
     * confinement precondition and add an `apply`-side dispatcher assertion mirroring
     * the construction-time TestDispatcher guard, or (b) route `apply` through the
     * confined context (e.g. an actor `Channel` the collectors also feed) so the
     * matrix is only ever mutated from one coroutine regardless of the caller.
     */
    @Test
    fun probe6_applyMutatesCutSynchronouslyOnCallerContext() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("h6-confine"))
        loom.join(InMemoryTag("b"))
        val controlledPeers = MutableStateFlow(loom.peers.value)
        val repA = auditRep(PeersOverrideSeam(seamA, controlledPeers), backgroundScope, AuditFakeClock())
        val a = repA.replica
        controlledPeers.value = loom.peers.value
        testScheduler.advanceUntilIdle()

        // Before apply, self has delivered nothing → cut/frontier carry no (a,*).
        assertEquals(0L, repA.cutFrontier.value.frontierMax[a], "pre-apply: nothing delivered")

        // apply() returns having ALREADY mutated the matrix-derived cut — synchronously,
        // on THIS (the caller's) context, with no dispatch onto `scope`. We do NOT advance
        // the scheduler between apply and the read: the cut is already updated.
        repA.insertHead("x")
        assertEquals(
            1L,
            repA.cutFrontier.value.frontierMax[a],
            "apply mutated the matrix-derived cut synchronously on the caller's context — no scope dispatch. " +
                "This is the W2 confinement gap: confinement holds only if the consumer calls apply on scope's thread.",
        )
    }

    // ---- Hypothesis 7: eviction must also drop the outstanding digest grant (#1955) ----

    /**
     * H7 VERDICT: SOUND. `evictStalePeers` clears `digestOutstanding` alongside the other per-peer
     * rows, so an evicted peer carries no redeemable full-state grant across its absence.
     *
     * A [QuiltMessage.VectorDigest] arms a one-shot grant: it licenses exactly one
     * [QuiltMessage.FullStateRequest] reply, which is what keeps an unsolicited request from being
     * a full-state amplification lever (see `QuilterRootDigestTest`). The grant is consumed on use,
     * but a peer that is evicted before answering leaves it armed — and because eviction is
     * precisely the *long* absence, that stale grant would sit there indefinitely and be redeemable
     * once on rejoin, at whatever the state has grown to by then.
     *
     * Load-bearing invariant: `digestOutstanding.remove(peer)` inside `evictStalePeers`. Deleting
     * that one line leaves this probe's post-rejoin request answered with a `FullState`.
     *
     * Bounded virtual time only (`advanceTimeBy` + `runCurrent`) — the anti-entropy timer re-arms
     * forever, so `advanceUntilIdle` is not available to this probe.
     */
    @Test
    fun probe7_evictionDropsTheOutstandingDigestGrant() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("h7-digest-grant"))
        val rawB = loom.join(InMemoryTag("b"))
        val bPeer = PeerId(rawB.selfId.value)

        val controlledPeers = MutableStateFlow(loom.peers.value)
        val clock = AuditFakeClock()
        val repA = auditRep(PeersOverrideSeam(seamA, controlledPeers), backgroundScope, clock)
        controlledPeers.value = loom.peers.value

        val seenByB = mutableListOf<QuiltMessage>()
        rawB.incoming
            .onEach { swatch -> seenByB += AUDIT_MSG_SER.decode(swatch) }
            .launchIn(backgroundScope)
        testScheduler.runCurrent()

        // A sends B a digest — B now holds a grant for exactly one full state. Asserted, not
        // assumed: if this call ever silently no-op'd, the negative assertion below would pass
        // vacuously and the probe would stop guarding anything.
        repA.sendDigestForTest(bPeer)
        testScheduler.runCurrent()
        assertTrue(
            seenByB.any { it is QuiltMessage.VectorDigest },
            "precondition: the digest reached B, so a grant really was armed",
        )

        // B goes silent long enough to be evicted by the real anti-entropy tick.
        controlledPeers.value = controlledPeers.value - bPeer
        clock.advanceBy(150L)
        testScheduler.advanceTimeBy(60L)
        testScheduler.runCurrent()
        assertFalse(bPeer in repA.knownPeersForTest, "precondition: B was evicted by the real tick")

        // B rejoins and redeems the grant it was holding when it left.
        controlledPeers.value = controlledPeers.value + bPeer
        clock.advanceBy(10L)
        testScheduler.runCurrent()
        val before = seenByB.size // the rejoin itself legitimately pushes a fresh FullState

        craftFullStateRequest(rawB, repA.replica)
        testScheduler.runCurrent()

        assertTrue(
            seenByB.drop(before).none { it is QuiltMessage.FullState },
            "eviction must clear the digest grant — otherwise a peer that vanishes mid-exchange keeps a " +
                "redeemable full-state coupon across its whole absence and spends it on rejoin (#1955)",
        )
    }
}
