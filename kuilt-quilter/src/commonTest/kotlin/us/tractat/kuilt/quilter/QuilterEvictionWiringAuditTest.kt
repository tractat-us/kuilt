/**
 * ADVERSARIAL AUDIT (#262 / #269) of the RGA-GC stable-cut / retained-frontier /
 * eviction LIVE wiring in [Quilter]. The §4 model predicate was already
 * adversarially verified; these probes attack the *live wiring* — `recomputeCut`,
 * `evictStalePeers`, `onDelivered`, `onPeersChanged`, the atomic `cutFrontier`
 * publish — to find an interleaving that violates the safety the model proved.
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

private val AUDIT_MSG_SER = QuiltMessage.serializer(Rga.wireSerializer(serializer<String>()))

private class AuditFakeClock(private var t: Long = 0L) : MonotonicMillis {
    override fun now(): Long = t
    fun advanceBy(ms: Long) { t += ms }
}

/** Wraps a real seam but lets the test override [Seam.peers] (drop a peer without closing). */
private class AuditControllableSeam(
    private val delegate: Seam,
    override val peers: MutableStateFlow<Set<PeerId>>,
) : Seam by delegate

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
        messageSerializer = AUDIT_MSG_SER,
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
    val msg = QuiltMessage.Delivered<Rga<String>>(sender = ReplicaId(from.selfId.value), vector = vector)
    from.broadcast(Cbor.encodeToByteArray(AUDIT_MSG_SER, msg))
}

/** Asks [target] for its full state, as a peer does after a mismatched [QuiltMessage.RootDigest]. */
private suspend fun craftFullStateRequest(from: Seam, target: ReplicaId) {
    val msg = QuiltMessage.FullStateRequest<Rga<String>>(requester = ReplicaId(from.selfId.value), sender = target)
    from.broadcast(Cbor.encodeToByteArray(AUDIT_MSG_SER, msg))
}

/** A digest of [root], as a peer's own anti-entropy tick emits — the #2006 capability proof. */
private suspend fun craftRootDigest(from: Seam, root: Long) {
    val msg = QuiltMessage.RootDigest<Rga<String>>(sender = ReplicaId(from.selfId.value), root = root, upThrough = 3L)
    from.broadcast(Cbor.encodeToByteArray(AUDIT_MSG_SER, msg))
}

class QuilterEvictionWiringAuditTest {

    // ---- Hypothesis 1: W1 under the REAL eviction path (anti-entropy tick) ----

    /**
     * H1 VERDICT: SOUND. Drives a real 3-replica eviction entirely through the
     * anti-entropy tick (`runAntiEntropy` → `evictStalePeers`), not a hand-crafted
     * frame. C witnesses (c,1) which self never delivered; B is the live witness
     * that gets evicted. After the real eviction path runs, `frontierMax` must STILL
     * floor (c,1) and there must be no observable `cutFrontier` value with F dropped.
     *
     * Load-bearing invariant: W1 retain-capture-before-drop — `evictStalePeers` folds
     * `frontiers[B]` into `retainedFrontier` and republishes `cutFrontier` exactly once.
     */
    @Test
    fun probe1_w1HoldsThroughRealAntiEntropyEviction() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("h1-real-evict"))
        val rawB = loom.join(InMemoryTag("b"))
        val c = ReplicaId("c")
        val cDot = Dot(c, 1L)

        val controlledPeers = MutableStateFlow(loom.peers.value)
        val clock = AuditFakeClock()
        val repA = auditRep(AuditControllableSeam(seamA, controlledPeers), backgroundScope, clock)
        controlledPeers.value = loom.peers.value

        // B gossips it witnessed (c,1). A relay-knows the dot but never delivered it.
        craftDelivered(rawB, VersionVector.of(mapOf(c to 1L)))
        testScheduler.advanceUntilIdle()

        // Record every cutFrontier the compactor could observe across the eviction.
        val observed = mutableListOf<CutFrontier>()
        observed += repA.cutFrontier.value
        assertTrue(observed.last().frontierMax.contains(cDot), "pre-evict: F_live floors (c,1)")

        // B vanishes from peers; let the REAL anti-entropy tick evict it.
        controlledPeers.value = controlledPeers.value - PeerId(rawB.selfId.value)
        clock.advanceBy(150L)
        testScheduler.advanceTimeBy(60L)
        testScheduler.advanceUntilIdle()
        observed += repA.cutFrontier.value

        assertFalse(rawB.selfId in repA.knownPeersForTest, "B evicted via the real tick")
        assertTrue(repA.retainedFrontierForTest.contains(cDot), "W1: real eviction retained (c,1)")
        assertTrue(
            observed.all { it.frontierMax.contains(cDot) },
            "every observable cutFrontier across the real eviction floors (c,1) — no F-dropped intermediate",
        )
        assertFalse(
            repA.deliveredLocal.value.dominates(repA.cutFrontier.value.frontierMax),
            "condition 3 still fails after real eviction → compactor refuses GC",
        )
    }

    // ---- Hypothesis 2: R2 + transitive eviction, live gossip path ----

    /**
     * H2 VERDICT: SOUND. C's dot is discharged by live witness B (R2). Then B is
     * evicted before self delivers (c,1). The model said B's eviction must RE-CAPTURE
     * the dot (W1 retain). Driven through real gossip + two real eviction ticks.
     *
     * Load-bearing invariant: R2 release is *conditional on the witness staying live*;
     * when the witness leaves, W1 re-captures via `ceilWith(frontiers[B])`.
     */
    @Test
    fun probe2_r2ThenWitnessEvictionReCaptures() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("h2-transitive"))
        val rawB = loom.join(InMemoryTag("b"))
        val rawD = loom.join(InMemoryTag("d"))
        val c = ReplicaId("c")
        val cDot = Dot(c, 1L)

        val controlledPeers = MutableStateFlow(loom.peers.value)
        val clock = AuditFakeClock()
        val repA = auditRep(AuditControllableSeam(seamA, controlledPeers), backgroundScope, clock)
        controlledPeers.value = loom.peers.value

        // D and B both witness (c,1). Evict D → retained captures, then R2 (B live) discharges.
        craftDelivered(rawD, VersionVector.of(mapOf(c to 1L)))
        craftDelivered(rawB, VersionVector.of(mapOf(c to 1L)))
        testScheduler.advanceUntilIdle()

        controlledPeers.value = controlledPeers.value - PeerId(rawD.selfId.value)
        clock.advanceBy(150L)
        testScheduler.advanceTimeBy(60L)
        testScheduler.advanceUntilIdle()
        assertFalse(repA.retainedFrontierForTest.contains(cDot), "R2: live B discharged the retained (c,1)")
        assertTrue(repA.cutFrontier.value.frontierMax.contains(cDot), "F still floors (c,1) via live B")

        // Now evict B too. Its eviction must re-capture (c,1) into retained (W1).
        controlledPeers.value = controlledPeers.value - PeerId(rawB.selfId.value)
        clock.advanceBy(150L)
        testScheduler.advanceTimeBy(60L)
        testScheduler.advanceUntilIdle()

        assertFalse(rawB.selfId in repA.knownPeersForTest, "B evicted")
        assertTrue(
            repA.retainedFrontierForTest.contains(cDot),
            "W1: transitive eviction of the last witness re-captured (c,1)",
        )
        assertTrue(
            repA.cutFrontier.value.frontierMax.contains(cDot),
            "frontierMax STILL floors (c,1) after the last witness left — no orphaning of J",
        )
    }

    // ---- Hypothesis 3: rejoin — brand-new peer must NOT clear a retained entry ----

    /**
     * H3 VERDICT (§4.5): a BRAND-NEW peer (VV [c]=0) must NOT clear a retained entry
     * for author c. After B (the witness of (c,1)) is evicted and (c,1) is retained,
     * a genuinely new peer E joins contributing EMPTY. The release rule R2 keys off
     * `self.ceilWith(F_live)` — E's EMPTY row adds nothing — so the retained (c,1)
     * must survive E's join.
     */
    @Test
    fun probe3_brandNewPeerDoesNotClearRetained() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("h3-newpeer"))
        val rawB = loom.join(InMemoryTag("b"))
        val c = ReplicaId("c")
        val cDot = Dot(c, 1L)

        val controlledPeers = MutableStateFlow(loom.peers.value)
        val clock = AuditFakeClock()
        val repA = auditRep(AuditControllableSeam(seamA, controlledPeers), backgroundScope, clock)
        controlledPeers.value = loom.peers.value

        craftDelivered(rawB, VersionVector.of(mapOf(c to 1L)))
        testScheduler.advanceUntilIdle()
        controlledPeers.value = controlledPeers.value - PeerId(rawB.selfId.value)
        clock.advanceBy(150L)
        testScheduler.advanceTimeBy(60L)
        testScheduler.advanceUntilIdle()
        assertTrue(repA.retainedFrontierForTest.contains(cDot), "precondition: (c,1) retained after B eviction")

        // A brand-new peer E joins. It has delivered nothing (EMPTY).
        val rawE = loom.join(InMemoryTag("e"))
        controlledPeers.value = controlledPeers.value + PeerId(rawE.selfId.value)
        clock.advanceBy(10L)
        testScheduler.advanceUntilIdle()

        assertTrue(rawE.selfId in repA.knownPeersForTest, "E is now known")
        assertTrue(
            repA.retainedFrontierForTest.contains(cDot),
            "§4.5: a brand-new peer (c=0) must NOT clear the retained (c,1) — its EMPTY row witnesses nothing",
        )
        assertTrue(
            repA.cutFrontier.value.frontierMax.contains(cDot),
            "frontierMax still floors (c,1) after a brand-new peer joins",
        )
    }

    /**
     * H3b VERDICT (rejoin subsumes, R2): an evicted witness RE-joins and re-gossips
     * its full VV {c:1}. Its fresh live row now dominates the retained obligation, so
     * R2 fires and the retained entry is dropped — but F still floors (c,1) via the
     * re-joined live row. This is the §4 "eviction-then-rejoin unpins on delivery" path.
     */
    @Test
    fun probe3b_rejoinedWitnessSubsumesRetainedR2() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("h3b-rejoin"))
        val rawB = loom.join(InMemoryTag("b"))
        val c = ReplicaId("c")
        val cDot = Dot(c, 1L)

        val controlledPeers = MutableStateFlow(loom.peers.value)
        val clock = AuditFakeClock()
        val repA = auditRep(AuditControllableSeam(seamA, controlledPeers), backgroundScope, clock)
        controlledPeers.value = loom.peers.value

        craftDelivered(rawB, VersionVector.of(mapOf(c to 1L)))
        testScheduler.advanceUntilIdle()
        controlledPeers.value = controlledPeers.value - PeerId(rawB.selfId.value)
        clock.advanceBy(150L)
        testScheduler.advanceTimeBy(60L)
        testScheduler.advanceUntilIdle()
        assertTrue(repA.retainedFrontierForTest.contains(cDot), "precondition: (c,1) retained")

        // B reconnects and re-gossips {c:1}.
        controlledPeers.value = controlledPeers.value + PeerId(rawB.selfId.value)
        clock.advanceBy(10L)
        testScheduler.advanceUntilIdle()
        craftDelivered(rawB, VersionVector.of(mapOf(c to 1L)))
        testScheduler.advanceUntilIdle()

        assertFalse(
            repA.retainedFrontierForTest.contains(cDot),
            "R2: re-joined live witness B dominates → retained (c,1) released",
        )
        assertTrue(
            repA.cutFrontier.value.frontierMax.contains(cDot),
            "F still floors (c,1) via the re-joined live row",
        )
    }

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
        val repA = auditRep(AuditControllableSeam(seamA, controlledPeers), backgroundScope, AuditFakeClock())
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
        // The safety hinges on E being FullState-synced. Self has delivered everything,
        // so delivered.dominates(F) and condition 3 is satisfiable: GC IS authorized here.
        // That is sound ONLY because E receives the (post-GC) FullState. This probe
        // documents the dependency rather than asserting unsafety.
        assertTrue(
            repA.deliveredLocal.value.dominates(repA.cutFrontier.value.frontierMax),
            "self delivered everything known → condition 3 satisfied; GC authorized, relying on FullState-on-join",
        )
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
        val repA = auditRep(AuditControllableSeam(seamA, controlledPeers), backgroundScope, AuditFakeClock())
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
        val (_, compactOp) = repA.state.value.compact(
            stableCut = cutBefore.stableCut,
            frontierMax = cutBefore.frontierMax,
            delivered = deliveredBefore,
        ) ?: error("expected a GC-able tombstone")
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
     * of `frontiers` / `retainedFrontier` / `knownPeers` / the cut to be confined to
     * ONE coroutine context, and warns `scope` must not be multithreaded. The three
     * `launchIn(scope)` collectors satisfy that — but [Quilter.apply] is a
     * PUBLIC method invoked by the consumer from an arbitrary context, and it mutates
     * the matrix SYNCHRONOUSLY on the caller's thread (apply → recomputeDeliveredLocal
     * → recomputeCut writes `monotonicStableCut`, `retainedFrontier`, `_cutFrontier`).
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
        val repA = auditRep(AuditControllableSeam(seamA, controlledPeers), backgroundScope, AuditFakeClock())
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

    // ---- Hypothesis 7: eviction must also drop the outstanding RootDigest grant (#1955) ----

    /**
     * H7 VERDICT: SOUND. `evictStalePeers` clears `digestOutstanding` alongside the other per-peer
     * rows, so an evicted peer carries no redeemable full-state grant across its absence.
     *
     * A [QuiltMessage.RootDigest] arms a one-shot grant: it licenses exactly one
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
        val repA = auditRep(AuditControllableSeam(seamA, controlledPeers), backgroundScope, clock)
        controlledPeers.value = loom.peers.value

        val seenByB = mutableListOf<QuiltMessage<Rga<String>>>()
        rawB.incoming
            .onEach { swatch -> seenByB += swatch.decode(Cbor, AUDIT_MSG_SER) }
            .launchIn(backgroundScope)
        testScheduler.runCurrent()

        // A sends B a digest — B now holds a grant for exactly one full state. Asserted, not
        // assumed: if this call ever silently no-op'd, the negative assertion below would pass
        // vacuously and the probe would stop guarding anything.
        repA.sendRootDigestForTest(bPeer)
        testScheduler.runCurrent()
        assertTrue(
            seenByB.any { it is QuiltMessage.RootDigest },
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

    // ---- Hypothesis 8: eviction must also drop the digest-capability latch (#2006) ----

    /**
     * H8 VERDICT: SOUND. `evictStalePeers` clears `everSentUsDigest` alongside the other per-peer
     * rows, so an evicted peer id carries no capability proof across its absence.
     *
     * The #2006 latch records that a peer has *sent* us a [QuiltMessage.RootDigest], which proves it
     * runs a build that can read one; the tick then trusts it with a digest alone instead of falling
     * back to the whole state. That proof is about the software behind a [PeerId], and eviction is
     * the point where the id may come back attached to different software — a downgraded rejoin. A
     * latch that survived eviction would silently keep the fallback off for a peer that can no
     * longer read a digest, which is the one way this mechanism goes wrong.
     *
     * Load-bearing invariant: `everSentUsDigest.remove(peer)` inside `evictStalePeers`. Deleting
     * that one line leaves the post-rejoin tick shipping a bare digest, and this probe red.
     *
     * Bounded virtual time only (`advanceTimeBy` + `runCurrent`) — the anti-entropy timer re-arms
     * forever, so `advanceUntilIdle` is not available to this probe.
     */
    @Test
    fun probe8_evictionDropsTheDigestCapabilityLatch() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("h8-digest-latch"))
        val rawB = loom.join(InMemoryTag("b"))
        val bPeer = PeerId(rawB.selfId.value)

        val controlledPeers = MutableStateFlow(loom.peers.value)
        val clock = AuditFakeClock()
        val repA = auditRep(
            AuditControllableSeam(seamA, controlledPeers),
            backgroundScope,
            clock,
            // fullStateRetryLimit = 0 isolates the tick: a first-contact retry would otherwise put
            // FullStates on the wire that say nothing about the latch.
            config = QuilterConfig(
                expectVirtualTime = true,
                evictionAfter = 100.milliseconds,
                antiEntropyInterval = 50.milliseconds,
                fullStateRetryLimit = 0,
            ),
        )
        controlledPeers.value = loom.peers.value

        val seenByB = mutableListOf<QuiltMessage<Rga<String>>>()
        rawB.incoming
            .onEach { swatch -> seenByB += swatch.decode(Cbor, AUDIT_MSG_SER) }
            .launchIn(backgroundScope)
        testScheduler.runCurrent()

        // B proves it speaks the digest exchange, with a root that matches A's — the converged
        // case, where a reply would have told A nothing at all.
        craftRootDigest(rawB, repA.stateRootForTest())
        testScheduler.runCurrent()

        var before = seenByB.size
        testScheduler.advanceTimeBy(60L)
        testScheduler.runCurrent()
        assertFalse(
            seenByB.drop(before).any { it is QuiltMessage.FullState },
            "precondition: a proven peer's round ships a digest, not the state — otherwise the " +
                "assertion below could not tell a cleared latch from one that was never set",
        )

        // B goes silent long enough for the real tick to evict it.
        controlledPeers.value = controlledPeers.value - bPeer
        clock.advanceBy(150L)
        testScheduler.advanceTimeBy(60L)
        testScheduler.runCurrent()
        assertFalse(bPeer in repA.knownPeersForTest, "precondition: B was evicted by the real tick")

        // B rejoins — possibly, as far as A can tell, on a build that predates #1955.
        controlledPeers.value = controlledPeers.value + bPeer
        clock.advanceBy(10L)
        testScheduler.runCurrent()

        before = seenByB.size // the rejoin's own first-contact FullState is not what this probe reads
        testScheduler.advanceTimeBy(60L)
        testScheduler.runCurrent()

        assertTrue(
            seenByB.drop(before).any { it is QuiltMessage.FullState },
            "eviction must drop the capability latch — otherwise a rejoining peer id inherits the " +
                "departed build's proof and is never sent state again (#2006)",
        )
    }
}
