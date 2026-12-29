package us.tractat.kuilt.conformance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Reusable contract test suite for N-peer mesh [Seam] implementations.
 *
 * Subclass and implement [newMeshOfSize] to bind any N-peer mesh under test.
 * Every [Test] encodes a required invariant of the mesh contract.
 *
 * Lives in `commonMain` of `:kuilt-conformance` so every mesh implementation
 * can subclass it from its own test source set.
 *
 * [newMeshOfSize] returns a list of [n] fully-connected [Seam]s — one per
 * peer. The harness must not return until all inter-peer connections are
 * established (i.e. every returned seam has already completed its handshakes
 * with every other peer).
 *
 * ## Why the delivery awaits here are deliberately UNBOUNDED
 *
 * [RoomConformanceSuite] and [RoomFanoutIsolationConformanceSuite] bound every wait in **virtual**
 * time so a fabric that never delivers fails fast and names what it saw (#2284). This suite
 * deliberately does not, and the difference is its harness contract: [newMeshOfSize] is a plain
 * `suspend fun` — it is handed neither the test scope nor the test dispatcher, so nothing here
 * requires the mesh to run on the test scheduler, and a real-socket mesh is a first-class harness.
 * A `withTimeout` in a `runTest` body is measured in *virtual* time, which a real socket does not
 * advance: `runTest` fast-forwards the whole bound while the frame is still on the wire and a
 * working fabric fails. That is exactly what a `withTimeout` added to a [SeamConformanceSuite]
 * obligation did to `TcpConformanceTest` on a 16 MiB loopback frame (#2069 / #2115).
 *
 * So the awaits below match [SeamConformanceSuite]'s: a bare `await()` / `first()`, with `runTest`'s
 * own ceiling as the wedge backstop. Do not "fix" them into bounded ones without first giving this
 * suite a way to know its harness is virtual-time-only — the two Room suites have that in a
 * `awaitBudget` an implementor can null out; this one does not.
 */
public abstract class MeshConformanceSuite {

    /**
     * Build a fully-connected N-peer mesh and return one [Seam] per peer.
     * The returned list must have exactly [n] elements.
     * All inter-peer connections must be established before this returns.
     */
    public abstract suspend fun newMeshOfSize(n: Int): List<Seam>

    /**
     * What this fabric does about a member that stops reading, for the mesh [newMeshOfSize] last built.
     * Abstract, so that no fabric leaves it out by saying nothing. See [StalledMember].
     */
    public abstract fun stalledMember(): StalledMember

    /**
     * What this fabric does when only one end of a link knows that it is dead, and how to stage it.
     *
     * Abstract, so that no fabric leaves it out by saying nothing. See [DeadLink].
     */
    public abstract fun deadLink(): DeadLink

    // ── (1) every peer's `peers` converges to the other n−1 ─────────────────

    @Test
    public fun eachPeerSeesMeshSize(): TestResult = onMeshOf(3) { seams ->
        seams.forEach { seam ->
            val allPeers = seam.peers.value
            assertEquals(3, allPeers.size, "each peer must see all 3 peers (including self); got $allPeers on ${seam.selfId}")
            assertTrue(seam.selfId in allPeers, "selfId must be in peers")
        }
    }

    // ── (2) broadcast from one peer reaches all others ───────────────────────

    @Test
    public fun broadcastReachesAllPeers(): TestResult = onMeshOf(3) { seams ->
        coroutineScope {
            val receivers = seams.drop(1).map { seam ->
                async { seam.incoming.first() }
            }
            val payload = byteArrayOf(42, 43)
            seams[0].broadcast(payload)
            receivers.forEach { deferred ->
                val swatch = deferred.await()
                assertTrue(swatch.toByteArray().contentEquals(payload), "payload must match")
                assertEquals(seams[0].selfId, swatch.sender, "sender must be the broadcaster")
            }
        }
    }

    // ── (3) sendTo routes to exactly one peer ───────────────────────────────
    //
    // Start collecting on bystander BEFORE sending, then send a direct message to
    // target, then broadcast a sentinel to all. The first frame bystander sees must
    // be the sentinel — proving the sendTo never reached it.

    @Test
    public fun sendToRoutesToExactlyOnePeer(): TestResult = onMeshOf(3) { seams ->
        coroutineScope {
            val sender = seams[0]
            val target = seams[1]
            val bystander = seams[2]

            // Start collecting on both receivers before any sends.
            val targetReceived = async { target.incoming.first() }
            // Bystander expects exactly one frame (the sentinel broadcast).
            val bystanderReceived = async { bystander.incoming.first() }

            val directPayload = byteArrayOf(7, 8, 9)
            sender.sendTo(target.selfId, directPayload)

            val targetSwatch = targetReceived.await()
            assertTrue(targetSwatch.toByteArray().contentEquals(directPayload), "target must receive the direct payload")
            assertEquals(sender.selfId, targetSwatch.sender)

            // Now broadcast a sentinel — bystander must see this as its FIRST frame,
            // proving the sendTo never reached it.
            val sentinel = byteArrayOf(99)
            sender.broadcast(sentinel)

            val bystanderSwatch = bystanderReceived.await()
            assertTrue(
                bystanderSwatch.toByteArray().contentEquals(sentinel),
                "bystander's first frame must be the broadcast sentinel, not the sendTo payload",
            )
        }
    }

    // ── (4) a peer leaving updates every survivor's roster ──────────────────

    @Test
    public fun peerLeaveUpdatesSurvivorRosters(): TestResult = onMeshOf(3) { seams ->
        val leavingPeer = seams[0]
        val survivors = seams.drop(1)

        leavingPeer.close()

        // Every survivor must eventually see the peer count drop to 2.
        survivors.forEach { survivor ->
            survivor.peers
                .filter { peers -> leavingPeer.selfId !in peers }
                .first()
            assertEquals(2, survivor.peers.value.size, "survivor must see 2 peers after one leaves; got ${survivor.peers.value}")
        }
    }

    // ── (5) a broadcast sent once is delivered ONCE to every peer ────────────
    //
    // The exactly-once obligation, and until #2309 the TCK had none at ANY peer count. Every other
    // delivery property here reads `incoming.first()`, which is satisfied by the FIRST of two copies —
    // so a fabric that delivered every frame twice passed the whole suite. That is not a theoretical
    // shape: it is what a surviving duplicate link between two peers produces, and dedup-to-one-link is
    // exactly what the property below this one was named for and could never see (a `Set<PeerId>`
    // cannot hold a peer twice, so no reading of `peers` can distinguish one link from two).
    //
    // ## The idiom, and what makes each part load-bearing
    //
    // [sendToRoutesToExactlyOnePeer] already uses a sentinel broadcast to prove a frame did NOT arrive;
    // this uses one to prove a frame arrived exactly once. The sender broadcasts `PAYLOADS + SENTINEL`;
    // each receiver takes exactly that many frames and must see precisely that sequence. The window and
    // the expectation are the same value, so neither can be narrowed without the other.
    //
    //  - **The sentinel is the window's closing brace, and its arrival is the proof the rig fired.**
    //    A bare "collect until the sentinel and check what preceded it" cannot tell "stopped at the
    //    sentinel" from "the flow ended first" — a torn seam would close the window early and the
    //    property would pass having observed nothing. Taking a FIXED count and asserting the sentinel
    //    is the LAST element converts both failures into a red: one extra frame pushes the sentinel out
    //    of the window, and a short flow leaves a payload (or nothing) in its place.
    //  - **[PAYLOADS] has more than one element on purpose.** With a single payload the only duplicate
    //    the window can hold is a duplicate of that payload; a defect that starts duplicating only
    //    after the first frame — a link that goes double partway through, a redial that re-attaches —
    //    would land entirely outside a two-frame window. Three payloads keep a duplicate of any frame
    //    inside it. Enlarging it further only buys depth, so this is a floor rather than a tuned value:
    //    what must not happen is it being reduced to one.
    //  - **Every receiver is checked, not just one.** A duplicate link is between a PAIR, so a mesh can
    //    duplicate to one peer and not another; asserting on `seams[1]` alone would be green whenever
    //    the doubled link happened to be elsewhere.
    //
    // ## What it rests on, and what it cannot see
    //
    // The assertion is an ordered list rather than a multiset, and that is a deliberate strengthening
    // rather than an accident: `incoming` is one ordered flow of one session's frames, pinned by
    // [SeamConformanceSuite.incomingPreservesSendOrderToSingleCollector], which nothing
    // switches off (#2371), because ordering is a contract property no fabric may honestly lack. Every fabric with a mesh harness here also has a [SeamConformanceSuite] subclass
    // holding it to that obligation, so writing the expectation as a multiset would assert strictly
    // less than the contract already guarantees.
    //
    // It cannot see a duplicate delivered AFTER the sentinel — the window closes there. A fabric that
    // replays a whole batch late escapes it. Closing that would need a quiesce (wait for the frame
    // count to stop moving), which this suite cannot express: its awaits are deliberately unbounded
    // because a real-socket mesh is a first-class harness here and `runTest`'s clock is virtual (see
    // the class KDoc). The in-window guarantee is what a fixed-count take can honestly give.
    //
    // Nor does it see the failure the property it replaced was NAMED for. A surviving duplicate link
    // only becomes duplicate delivery in a fabric that fans out over LINKS; `NwSeam` — the one place a
    // genuine double-dial happens — fans out over `registry`, one connection per peer, so its second
    // link carries no application frames at all. Deleting `NwSeam`'s dedup outright (row 4 below) is
    // green across the whole suite, and the branch is genuinely reached. Dedup-to-one-link is
    // therefore still unheld by this TCK; what is held now is the observable the issue named.
    //
    // ## Mutation receipt (#2309)
    //
    // JVM, source-changed so every row EXECUTED. "pre-existing" is the same mutation with this property
    // removed from the picture — it MEASURES the hole rather than asserting it. **real** = a defect that
    // could ship; **rig** = a mutation of this property's own fixture, checking each knob is load-bearing.
    //
    // | # | Mutation | Kind | this property | pre-existing suite |
    // |---|----------|------|---------------|--------------------|
    // | 1 | `MeshSeam.broadcast` sends every frame twice per link | real (fabric) | **RED — `MeshConformanceTest`, 1 of 6** | **green — all 5 mesh obligations**; 2 of 637 elsewhere in `:kuilt-conformance`, both `SeamConformanceSuite.incomingPreservesSendOrderToSingleCollector` |
    // | 2 | `NwSeam.broadcast` sends every frame twice per link | real (fabric) | **RED — `NwMeshConformanceTest`, 1 of 6** | green — all 5 mesh obligations (6 of 186 elsewhere in `:kuilt-nw`) |
    // | 3 | `InMemoryLoom.dispatch` delivers every frame twice | real (reference) | RED — in-memory mesh; **green — composite mesh (correct: `PlyLinkTable` absorbs it)** | RED — 6, blast radius |
    // | 3b | row 3 **plus** `PlyLinkTable` stops dropping duplicates | real (fabric) | RED — composite mesh too | RED — 8, blast radius |
    // | 4 | `NwSeam.resolveIdentity` does no dedup — BOTH links survive, neither is disconnected | real (fabric) | **green** | **green — all 186** |
    // | 5 | duplication starts at the 2nd frame; `PAYLOADS` = 3 | rig | RED | green |
    // | 6 | same defect as row 5; `PAYLOADS` = **1** | rig | **green** | green |
    // | 7 | only the LAST payload is duplicated; sentinel in the window | rig | RED | green |
    // | 8 | same defect as row 7; window shortened to drop the sentinel | rig | **green** | green |
    //
    // **Rows 1 and 2 are the argument** — the decisive shape, on the reference fabric and on the real
    // one: this property reds while `everyPeerSeesTheWholeRosterInAFourPeerMesh` (the test that used to
    // claim this coverage) and `broadcastReachesAllPeers` both stay green. Row 1's "pre-existing"
    // cell is the hole measured rather than asserted: at THREE peers nothing saw the defect, while the
    // two 2-peer reds show `SeamConformanceSuite` already catches interleaved duplication through its
    // ordering obligation — which is why this landed here and not there.
    //
    // **Rows 6 and 8 are why the fixture's two numbers are floors, not taste.** Each pairs with the row
    // above it: the SAME defect, one knob moved, and the red disappears. One payload cannot hold a
    // duplicate that begins after the first frame; a window that stops before the sentinel cannot hold a
    // duplicate of the last payload. Both are the shape this epic keeps finding — a fixture configured
    // at exactly the value where the property cannot fail — caught here by moving the knob rather than
    // by reasoning about it.
    //
    // **Row 4 is the honest green** and is discussed above: the mutation IS reached (a probe placed in
    // that branch fires 42 times across this suite's 6 tests on `NwMeshConformanceTest`, counted rather
    // than inferred), so it is a real green, not an unexecuted mutation.
    //
    // The roster precondition has **no red in any row**, and that is correct rather than a gap: on every
    // in-tree fabric `peers` is derived from the same link/registry map the send path fans out over, so
    // the two cannot diverge. It exists to convert a harness-contract violation — `newMeshOfSize`
    // returning peers that never met — from an unbounded wedge into a named failure, and only an
    // out-of-tree harness can produce that.

    @Test
    public fun broadcastIsDeliveredExactlyOnceToEveryPeer(): TestResult = onMeshOf(3) { seams ->
        val sender = seams[0]
        val receivers = seams.drop(1)

        // Preconditions. Without them the property can go green on a mesh that never carried the
        // broadcast at all: an empty receiver list asserts nothing, and a sender that does not hold
        // the receivers in its roster would leave every collector below waiting on a frame that was
        // never addressed to it — an unbounded wedge reporting nothing but `runTest`'s ceiling.
        assertEquals(3, seams.size, "harness contract: newMeshOfSize(3) must return exactly 3 seams")
        assertTrue(receivers.isNotEmpty(), "precondition: there must be a peer to deliver to")
        receivers.forEach { receiver ->
            assertTrue(
                receiver.selfId in sender.peers.value,
                "precondition: the sender must hold ${receiver.selfId} in its roster before broadcasting, " +
                    "or the frames below are never addressed to it and the collector wedges; " +
                    "sender peers: ${sender.peers.value}",
            )
        }
        assertTrue(
            PAYLOADS.none { it.contentEquals(SENTINEL) },
            "rig: the sentinel must be distinguishable from every payload, or the window closes on the " +
                "first payload and the property asserts nothing",
        )
        // Rows 5/6 of the receipt above: with ONE payload the same defect goes green, because the only
        // duplicate a two-frame window can hold is a duplicate of the very first frame. Nothing else in
        // the suite fails when this floor is lowered, so it is asserted here rather than left as prose
        // for a future editor to re-derive.
        assertTrue(
            PAYLOADS.size >= 2,
            "rig: at least two payloads are required — with one, a defect that starts duplicating after " +
                "the first frame lands entirely outside the window and this property passes (got ${PAYLOADS.size})",
        )

        // The window and the expectation are ONE value. Rows 7/8 of the receipt are the edit that
        // shortens the window past the sentinel, and it is green; deriving both from `sent` makes that
        // edit unrepresentable rather than merely untested.
        val sent = PAYLOADS + SENTINEL
        val expected = sent.map { it.toList() }

        coroutineScope {
            // Subscribe every receiver BEFORE the first send — `incoming` is single-collection
            // (ADR-034) and these are its sole collectors for the whole test.
            val collected = receivers.map { receiver ->
                async { receiver.incoming.take(sent.size).toList().map { it.toByteArray().toList() } }
            }

            sent.forEach { frame -> sender.broadcast(frame) }

            receivers.forEachIndexed { i, receiver ->
                val frames = collected[i].await()
                assertEquals(
                    expected,
                    frames,
                    "a frame broadcast ONCE must be delivered exactly ONCE: ${receiver.selfId} saw " +
                        "$frames where the sender sent $expected. A repeated payload here is duplicate " +
                        "delivery — the observable signature of a surviving duplicate link (which " +
                        "`Seam.peers`, being a Set, can never reveal). The sentinel " +
                        "${SENTINEL.toList()} not arriving last means an EXTRA frame pushed it out of " +
                        "the window, or `incoming` completed before it could arrive",
                )
            }
        }
    }

    // ── (6) every peer sees the whole roster, at an arity above the others ───
    //
    // **Renamed from `simultaneousDialsDedupToOneLink` (#2309), which is not what it checks and never
    // could be.** It reads only `Seam.peers` — a `StateFlow<Set<PeerId>>` — and a surviving duplicate
    // link between two peers changes nothing a set can express. The old inline comment had the causal
    // claim backwards ("no duplicate links causing wrong peer counts or missing peers"): a duplicate
    // link does not cause a wrong peer count, it causes duplicate frame DELIVERY, which is what
    // [broadcastIsDeliveredExactlyOnceToEveryPeer] above now observes. The harness contract sealed it
    // further — [newMeshOfSize] must not return until every handshake is complete, so any dedup race is
    // already over before the first assertion runs.
    //
    // It is renamed rather than deleted because it is NOT subsumed by [eachPeerSeesMeshSize], which was
    // the other option #2309 offered. Two things here are absent there: the arity (four peers, not
    // three — a mesh whose wiring is quadratic in n has bugs that only appear above three), and the
    // identity check. `eachPeerSeesMeshSize` asserts a peer's roster has the right SIZE and contains
    // itself; this asserts it contains exactly the right IDS, so a roster of the right size holding a
    // phantom peer — the shape a stale or misattributed link produces — fails here and passes there.
    // What was worth deleting was the claim in the name, not the coverage.

    @Test
    public fun everyPeerSeesTheWholeRosterInAFourPeerMesh(): TestResult = onMeshOf(4) { seams ->
        val n = 4
        seams.forEach { seam ->
            assertEquals(
                n,
                seam.peers.value.size,
                "each peer must see all $n peers; got ${seam.peers.value} on ${seam.selfId}",
            )
        }

        // Confirm all peer ids are distinct.
        val allSelfIds = seams.map { it.selfId }.toSet()
        assertEquals(n, allSelfIds.size, "all peer ids must be distinct")

        // Each peer must see all other peers' ids — the check a size-only assertion cannot make.
        seams.forEach { seam ->
            allSelfIds.forEach { peerId ->
                assertTrue(peerId in seam.peers.value, "${seam.selfId} must see $peerId in peers")
            }
        }
    }

    // ── (7) a member that stops reading holds up nobody else, and is let go (#4402) ──

    /**
     * One member stops reading while another broadcasts. The rest must go on hearing, and the sender must
     * let the member go. See [StalledMember] for the rule, and for what a fabric that falls short declares.
     *
     * The rest also go on hearing while the member is still listed. By the time it is let go they have [QUEUED_MEANWHILE] frames more than
     * its own end took in ([StallRig.memberTakes]). That is far more than a link takes on its own, so a fabric needs a queue for each
     * peer (#4572).
     *
     * It sends [STALL_FRAMES] frames, far more than the buffers on the way hold, and stops looking once
     * nothing has arrived for [StallRig.patience]. So a fabric may hold the others up, for less than that.
     */
    @Test
    public fun aMemberThatStopsReading(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runAMemberThatStopsReading() }

    internal suspend fun runAMemberThatStopsReading() {
        // Three, sender first. The reader is last: a fabric that sends to one after another in the order
        // they joined then reaches the stalled member first, which is the order that shows.
        val seams = newMeshOfSize(3)
        try {
            when (val declared = stalledMember()) {
                is StalledMember.CannotStage -> Unit
                is StalledMember.IsLetGo -> {
                    val seen = broadcastPast(seams, declared.rig, stall = true)
                    assertAll(
                        { assertEquals(STALL_FRAMES, seen.heard, "one member stopped reading, and another stopped hearing: $seen") },
                        { assertTrue(seen.letGo, "the member that stopped reading was never let go: $seen") },
                        { assertTrue((seen.heardMeanwhile ?: 0) >= declared.rig.memberTakes + QUEUED_MEANWHILE, "the others waited for the member until it was let go: $seen") },
                    )
                }
                is StalledMember.FallsShort -> {
                    val seen = broadcastPast(seams, declared.rig, stall = true)
                    assertAll(
                        { assertTrue(seen.stalled, "rig: nothing shows that the member stopped reading: $seen") },
                        {
                            assertEquals(
                                declared.holdsUpTheOthers to declared.staysInPeers,
                                (seen.heard < STALL_FRAMES) to !seen.letGo,
                                "(holdsUpTheOthers, staysInPeers) is not what the harness declares: $seen",
                            )
                        },
                    )
                }
            }
        } finally {
            closeAll(seams)
        }
    }

    /** The control for [aMemberThatStopsReading]: the same traffic, with every member reading, costs nobody a place. */
    @Test
    public fun aMeshWhoseMembersAllReadLetsNobodyGo(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runAMeshWhoseMembersAllReadLetsNobodyGo() }

    internal suspend fun runAMeshWhoseMembersAllReadLetsNobodyGo() {
        val seams = newMeshOfSize(3)
        try {
            val rig = when (val declared = stalledMember()) {
                is StalledMember.CannotStage -> return
                is StalledMember.IsLetGo -> declared.rig
                is StalledMember.FallsShort -> declared.rig
            }
            val seen = broadcastPast(seams, rig, stall = false)
            assertAll(
                { assertEquals(STALL_FRAMES, seen.heard, "with everyone reading, every frame arrives: $seen") },
                { assertFalse(seen.letGo, "a member that reads was let go: $seen") },
            )
        } finally {
            closeAll(seams)
        }
    }

    /**
     * A `sendTo` that is waiting for a member when the member is let go has to throw: the caller named that
     * peer, and may have another way to reach it (#4519).
     *
     * A fabric with a queue may accept frames for the member until its queue is full. So this sends until a
     * call throws, with a pause after each once [STALL_FRAMES] have gone. A call that waited, and then returned as
     * if all were well with the member gone, is the fault. On a fabric whose queue has no limit no call ever waits,
     * and this checks only that the next call throws. It runs only for [StalledMember.IsLetGo]: elsewhere the
     * member is never let go, so there is nothing to tell.
     */
    @Test
    public fun aSendToAMemberThatIsLetGoThrows(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runASendToAMemberThatIsLetGoThrows() }

    internal suspend fun runASendToAMemberThatIsLetGoThrows() {
        val seams = newMeshOfSize(3)
        try {
            val rig = (stalledMember() as? StalledMember.IsLetGo)?.rig ?: return
            val (sender, member) = seams
            rig.stop(sender, member)
            try {
                val ended = withContext(rig.context) {
                    withTimeoutOrNull(rig.patience * 2) { sendUntilTold(sender, member.selfId, step = rig.patience / 20) }
                }
                assertNotNull(ended, "rig: no sendTo failed, and the member was never let go")
                assertIs<PeerNotConnected>(ended.failure, "a sendTo returned normally, and its peer had been let go: $ended")
            } finally {
                withContext(NonCancellable) { rig.release() }
            }
        } finally {
            closeAll(seams)
        }
    }

    private class LastSend(val failure: Throwable?, private val before: Int) {
        override fun toString(): String = "failure=$failure, after $before that were accepted"
    }

    private suspend fun sendUntilTold(sender: Seam, member: PeerId, step: Duration): LastSend {
        val frame = ByteArray(STALL_FRAME_BYTES)
        var accepted = 0
        while (true) {
            val sent = sendOnce(sender, member, frame, step)
            if (sent.failure != null) return LastSend(sent.failure, accepted)
            // One that did not wait was queued, and the member can have been let go just after.
            if (sent.waited && member !in sender.peers.value) return LastSend(failure = null, accepted)
            if (++accepted < STALL_FRAMES) yield() else delay(step)
        }
    }

    private class Sent(val failure: Throwable?, val waited: Boolean)

    /** Whether it waited is told by a timer and not a clock, so that it holds in virtual time and in real time. */
    private suspend fun sendOnce(sender: Seam, member: PeerId, frame: ByteArray, step: Duration): Sent = coroutineScope {
        val timer = launch { delay(step) }
        val failure = try {
            sender.sendTo(member, frame)
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            failure
        }
        val waited = timer.isCompleted
        timer.cancel()
        Sent(failure, waited)
    }

    /** What the sender and the reader saw while the second seam did or did not read. */
    private class StallOutcome(val heard: Int, val sent: Boolean, val heardMeanwhile: Int?, val sendsHeld: Int) {
        val letGo: Boolean get() = heardMeanwhile != null
        val stalled: Boolean get() = letGo || !sent || sendsHeld > 0

        override fun toString(): String =
            "the reader heard $heard of $STALL_FRAMES, broadcasts finished=$sent, member let go=${heardMeanwhile?.let { "when $it were heard" } ?: false}, " +
                "sends held=$sendsHeld"
    }

    private suspend fun broadcastPast(seams: List<Seam>, rig: StallRig, stall: Boolean): StallOutcome = coroutineScope {
        val (sender, member, reader) = seams
        assertTrue(member.selfId in sender.peers.value, "precondition: the sender lists the member before it stops")
        // `peers` is watched, not read at the end: a member let go may dial back in.
        var heard = 0
        val letGo = async {
            sender.peers.first { member.selfId !in it }
            heard
        }
        val reading = launch { reader.incoming.collect { heard++ } }
        val memberReading = if (stall) null else launch { member.incoming.collect { } }
        if (stall) rig.stop(sender, member)
        val frame = ByteArray(STALL_FRAME_BYTES)
        val broadcasts = launch(rig.context) {
            repeat(STALL_FRAMES) {
                sender.broadcast(frame)
                // A fabric whose broadcast never waits may drop what a sender piles up without a pause. A paced link
                // takes a while to hear that its frames were read, so a pause has to let time pass now and then.
                if (it % STALL_BURST == 0) delay(1.milliseconds) else yield()
            }
        }
        try {
            val step = rig.patience / 20
            var quiet = Duration.ZERO
            while (quiet < rig.patience) {
                if (heard == STALL_FRAMES && broadcasts.isCompleted && (letGo.isCompleted || !stall)) break
                val before = heard
                withContext(rig.context) { delay(step) }
                quiet = if (heard > before) Duration.ZERO else quiet + step
            }
            StallOutcome(heard, broadcasts.isCompleted, if (letGo.isCompleted) letGo.await() else null, rig.sendsHeld())
        } finally {
            // Cancelled first: a broadcast that `release` fails would replace what was seen.
            listOfNotNull(letGo, reading, memberReading, broadcasts).forEach { it.cancel() }
            withContext(NonCancellable) { rig.release() }
        }
    }

    // ── (8) a link that only one end knows is dead keeps nobody out (#4543) ──

    /**
     * One end of a link finds it dead and dials again. The other end heard nothing, and still holds the dead link.
     * The two must soon list each other and go on doing so, and each frame sent from then on arrives once, in order.
     *
     * It runs with the draw between the two links going each way, for each way the fabric lets a peer come back, and with the end that heard nothing silent, and
     * sending all the time. See [DeadLink] for the rule, and for what a fabric that falls short declares.
     */
    @Test
    public fun aLinkThatOneEndKnowsIsDead(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runALinkThatOneEndKnowsIsDead() }

    internal suspend fun runALinkThatOneEndKnowsIsDead() {
        when (val declared = deadLink()) {
            is DeadLink.NeverTwoLinks, is DeadLink.CannotStage -> Unit
            is DeadLink.LetsThePeerBack -> assertAll(
                *afterOneEndNoticed(declared.rig).map { run -> { assertEquals(null, run.wrong, "$run") } }.toTypedArray(),
            )
            is DeadLink.KeepsThePeerOut -> assertAll(
                *afterOneEndNoticed(declared.rig).map { run ->
                    {
                        val expected = if (run.favours == Favours.THE_OLDER_LINK) NEVER_BACK else null
                        assertEquals(expected, run.wrong, "not what the harness declares: $run")
                    }
                }.toTypedArray(),
            )
        }
    }

    /**
     * A link is dead and neither end has noticed, as when a phone has changed networks. Whoever dials says that it doubts the old link. The
     * new one has to win at both ends whichever way the draw goes. Neither end may ever miss the other in [Seam.peers], and
     * each frame sent from then on arrives once, in order.
     *
     * It runs with the other end silent, and sending all the time. See [RedialInDoubt] for what a fabric that falls short declares.
     */
    @Test
    public fun aLinkThatNeitherEndKnowsIsDead(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runALinkThatNeitherEndKnowsIsDead() }

    internal suspend fun runALinkThatNeitherEndKnowsIsDead() {
        val rig = when (val declared = deadLink()) {
            is DeadLink.NeverTwoLinks, is DeadLink.CannotStage -> return
            is DeadLink.LetsThePeerBack -> declared.rig
            is DeadLink.KeepsThePeerOut -> declared.rig
        }
        val runs = deadLinkRuns(rig) { favours, comesBack, talking -> redialInDoubtRun(rig, favours, comesBack, talking) }
        assertAll(
            *runs.map { run ->
                {
                    val isLeftToTheDraw = rig.inDoubt is RedialInDoubt.LeftToTheDraw && run.favours == Favours.THE_OLDER_LINK
                    assertEquals(if (isLeftToTheDraw) STILL_DEAD else null, run.wrong, "not what the harness declares: $run")
                }
            }.toTypedArray(),
        )
    }

    /**
     * The old link is healthy after all, and somebody who doubts it dials. Nothing may be lost, repeated or put out of order: not what was
     * sent just before the redial, and not what is sent while it goes on. Neither end may ever miss the other. Whichever link the
     * fabric keeps, both ends have to keep the same one, also when both of them dial at one moment and two new links cross.
     */
    @Test
    public fun aHealthyLinkThatIsDialledAgain(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runAHealthyLinkThatIsDialledAgain() }

    internal suspend fun runAHealthyLinkThatIsDialledAgain() {
        val rig = when (val declared = deadLink()) {
            is DeadLink.NeverTwoLinks, is DeadLink.CannotStage -> return
            is DeadLink.LetsThePeerBack -> declared.rig
            is DeadLink.KeepsThePeerOut -> declared.rig
        }
        val runs = deadLinkRuns(rig) { favours, comesBack, both -> healthyRedialRun(rig, favours, comesBack, both) }
        assertAll(*runs.map { (what, wrong) -> { assertNull(wrong, "$what: $wrong") } }.toTypedArray())
    }

    /** What was run, and what went wrong. */
    private suspend fun healthyRedialRun(rig: DeadLinkRig, favours: Favours, comesBack: MeshReturn, both: Boolean): Pair<String, String?> =
        onDeadLinkPair(rig, favours, comesBack, talking = false) { pair, atAsleep, readers ->
            val ends = listOf(pair.awake, pair.asleep)
            val changes = MutableStateFlow(emptyList<Set<PeerId>>())
            readers += ends.map { seam ->
                launch(start = CoroutineStart.UNDISPATCHED) { seam.peers.drop(1).collect { now -> changes.update { it + listOf(now) } } }
            }
            val atAwake = reading(pair.awake).also { readers += it.job }
            val sent = List(REDIAL_FRAMES) { "$it" }
            val senders = ends.zip(ends.reversed()).map { (from, to) ->
                launch {
                    sent.forEachIndexed { i, text ->
                        // One that is refused is missing at the far end.
                        bestEffort { from.sendTo(to.selfId, text.encodeToByteArray()) }
                        if (i % REDIAL_BURST == 0) delay(rig.step / 100)
                    }
                }
            }
            delay(rig.step / 100 * 3)
            if (both) pair.redialFromBothEnds() else pair.redialInDoubt()
            val arrived = withTimeoutOrNull(rig.patience) {
                senders.joinAll()
                while (atAsleep.texts().size < sent.size || atAwake.texts().size < sent.size) delay(rig.step / 10)
            }
            // Long enough for a link that lost to be drained, and for a frame that is repeated.
            delay(rig.step)
            val wrong = when {
                changes.value.isNotEmpty() -> "an end missed the other: ${changes.value}"
                atAsleep.texts() != sent -> "${pair.asleep.selfId.value} heard ${atAsleep.texts()}"
                atAwake.texts() != sent -> "${pair.awake.selfId.value} heard ${atAwake.texts()}"
                arrived == null -> "the sends never ended"
                else -> null
            }
            "the draw favours $favours, ${if (both) "both ends dial" else "one end dials"}" to wrong
        }

    /**
     * Two peers that have never met dial each other at one moment, and each has its own link open before the other's. One of the two
     * replaces the other, perhaps after frames have gone on it. Nothing may be lost, repeated or out of order, and each end lists the other once and
     * for good.
     *
     * The order holds because an end that has the winner open waits for the loser to open as well, for up to 2 s in the shared mesh: the far end may
     * have had that one first, and written there ([us.tractat.kuilt.core.Seam.incoming]). So the rig's links have to open within that time.
     */
    @Test
    public fun twoFirstLinksThatCross(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { runTwoFirstLinksThatCross() }

    internal suspend fun runTwoFirstLinksThatCross() {
        val rig = when (val declared = deadLink()) {
            is DeadLink.NeverTwoLinks, is DeadLink.CannotStage -> return
            is DeadLink.LetsThePeerBack -> declared.rig
            is DeadLink.KeepsThePeerOut -> declared.rig
        }
        val runs = withContext(rig.context) { Favours.entries.map { favours -> async { "the draw favours $favours" to crossingRun(rig, favours) } }.awaitAll() }
        assertAll(*runs.map { (what, wrong) -> { assertNull(wrong, "$what: $wrong") } }.toTypedArray())
    }

    /**
     * As [twoFirstLinksThatCross], and the link that loses opens last at one end, when the winner has brought it frames already. The far end had
     * the loser first and wrote there. Those frames are older, and the app hears them first ([LateLoser]).
     */
    @Test
    public fun aFirstLinkThatLosesAndOpensLast(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { runAFirstLinkThatLosesAndOpensLast() }

    internal suspend fun runAFirstLinkThatLosesAndOpensLast() {
        val rig = when (val declared = deadLink()) {
            is DeadLink.NeverTwoLinks, is DeadLink.CannotStage -> return
            is DeadLink.LetsThePeerBack -> declared.rig
            is DeadLink.KeepsThePeerOut -> declared.rig
        }
        if (rig.lateLoser is LateLoser.CannotStage) return
        val runs = withContext(rig.context) { lateLoserRuns(rig) }
        assertTrue(runs.isNotEmpty(), "rig: the reader's own link lost in every run, so nothing was seen")
        assertAll(
            *runs.map { run -> { assertTrue(run.heard.sorted() == run.sent, "not the frames that were sent: $run") } }.toTypedArray(),
            {
                when (rig.lateLoser) {
                    is LateLoser.ComesLate ->
                        assertTrue(runs.any { it.heard != it.sent }, "every frame came in order, so this harness should say ${LateLoser.KeepsTheOrder}")
                    else -> assertEquals(emptyList(), runs.filter { it.heard != it.sent }, "not in the order they were sent")
                }
            },
        )
    }

    private class LateLoserRun(private val what: String, val sent: List<Int>, val heard: List<Int>) {
        override fun toString(): String = "$what heard $heard of ${sent.size}"
    }

    /**
     * Over a real transport an end's two links take their draws in whichever order they get to it. So chance can have the link that opens last win
     * for either draw and either reader, and then all of it is done again.
     */
    private suspend fun lateLoserRuns(rig: DeadLinkRig): List<LateLoserRun> = coroutineScope {
        repeat(MOST_BLIND_ROUNDS) {
            val seen = Favours.entries.flatMap { favours -> listOf(true, false).map { async { lateLoserRun(rig, favours, readerIsAwake = it) } } }.awaitAll().filterNotNull()
            if (seen.isNotEmpty()) return@coroutineScope seen
        }
        emptyList()
    }

    /** `null` if the link that opened last won, so that there was nothing to see. A machine that stood still gets another run. */
    private suspend fun lateLoserRun(rig: DeadLinkRig, favours: Favours, readerIsAwake: Boolean): LateLoserRun? {
        repeat(MOST_SLOW_RUNS) {
            val (seen, run) = oneLateLoserRun(rig, favours, readerIsAwake)
            if (seen != LateLoserSeen.TOO_SLOW) return run.takeIf { seen == LateLoserSeen.YES }
        }
        fail("rig: too slow in each of $MOST_SLOW_RUNS runs, so nothing was seen")
    }

    private suspend fun oneLateLoserRun(rig: DeadLinkRig, favours: Favours, readerIsAwake: Boolean): Pair<LateLoserSeen, LateLoserRun> = coroutineScope {
        val pair = rig.strangers(favours)
        val (reader, writer) = if (readerIsAwake) pair.awake to pair.asleep else pair.asleep to pair.awake
        val heard = reading(reader)
        val sent = mutableListOf<Int>()
        val crossed = MutableStateFlow(false)
        try {
            val sending = launch(start = CoroutineStart.UNDISPATCHED) {
                writer.peers.first { reader.selfId in it }
                // Some of them on the loser, some on the winner before the loser is open, and a few after that.
                var last = Int.MAX_VALUE
                while (sent.size < last) {
                    writer.sendTo(reader.selfId, "${sent.size}".encodeToByteArray())
                    sent += sent.size
                    if (last == Int.MAX_VALUE && crossed.value) last = sent.size + REDIAL_BURST
                    delay(rig.step / 100)
                }
            }
            val seen = pair.crossWithALateLoser(reader.selfId)
            crossed.value = true
            sending.join()
            withTimeoutOrNull(rig.patience) { while (heard.texts().size < sent.size) delay(rig.step / 10) }
            // Long enough for a frame that is repeated.
            delay(rig.step)
            seen to LateLoserRun("the draw favours $favours, ${reader.selfId.value}", sent, heard.texts().map { it.toInt() })
        } finally {
            heard.job.cancel()
            withContext(NonCancellable) { pair.release() }
        }
    }

    /** What went wrong. Each end sends from the moment it lists the other. */
    private suspend fun crossingRun(rig: DeadLinkRig, favours: Favours): String? = coroutineScope {
        val pair = rig.strangers(favours)
        val ends = listOf(pair.awake, pair.asleep)
        val both = ends.map { it.selfId }.toSet()
        val watching = mutableListOf<Job>()
        try {
            ends.forEach { assertEquals(setOf(it.selfId), it.peers.value, "rig: they have met") }
            val rosters = MutableStateFlow(emptyList<Set<PeerId>>())
            watching += ends.map { seam ->
                launch(start = CoroutineStart.UNDISPATCHED) { seam.peers.drop(1).collect { now -> rosters.update { it + listOf(now) } } }
            }
            val heard = ends.map { reading(it) }.also { all -> watching += all.map { it.job } }
            val sent = List(REDIAL_FRAMES) { "$it" }
            val senders = ends.zip(ends.reversed()).map { (from, to) ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    from.peers.first { to.selfId in it }
                    sent.forEach { text -> bestEffort { from.sendTo(to.selfId, text.encodeToByteArray()) } }
                }
            }.also { watching += it }
            pair.redialFromBothEnds()
            val arrived = withTimeoutOrNull(rig.patience) {
                senders.joinAll()
                while (heard.any { it.texts().size < sent.size }) delay(rig.step / 10)
            }
            delay(rig.step)
            fun whatWasHeard() = ends.zip(heard).joinToString { (end, its) -> "${end.selfId.value} heard ${its.texts()}" }
            when {
                rosters.value != listOf(both, both) -> "the rosters became ${rosters.value}"
                arrived == null -> "the sends never ended. ${whatWasHeard()}"
                heard.any { it.texts() != sent } -> "not the frames that were sent, in that order: ${whatWasHeard()}"
                else -> null
            }
        } finally {
            watching.forEach { it.cancel() }
            withContext(NonCancellable) { pair.release() }
        }
    }

    private suspend fun redialInDoubtRun(rig: DeadLinkRig, favours: Favours, comesBack: MeshReturn, talking: Boolean): DeadLinkRun =
        onDeadLinkPair(rig, favours, comesBack, talking) { pair, atAsleep, readers ->
            val changes = MutableStateFlow(emptyList<Set<PeerId>>())
            readers += listOf(pair.awake, pair.asleep).map { seam ->
                launch(start = CoroutineStart.UNDISPATCHED) { seam.peers.drop(1).collect { now -> changes.update { it + listOf(now) } } }
            }
            val atAwake = reading(pair.awake).also { readers += it.job }
            pair.dieUnnoticed()
            delay(rig.step)
            assertEquals(emptyList(), changes.value, "rig: an end found out")
            pair.redialInDoubt()
            delay(rig.step)
            val wrong = if (changes.value.isNotEmpty()) "an end missed the other: ${changes.value}" else whatGoesWrongAfterwards(rig, pair, atAwake, atAsleep)
            DeadLinkRun(favours, comesBack, talking, dials = 1, wrong)
        }

    private class DeadLinkRun(val favours: Favours, val comesBack: MeshReturn, val talking: Boolean, val dials: Int, val wrong: String?) {
        override fun toString(): String =
            "the draw favours $favours, the peer comes back $comesBack, the other end is ${if (talking) "sending all the time" else "silent"}, $dials dials: ${wrong ?: "back"}"
    }

    private suspend fun afterOneEndNoticed(rig: DeadLinkRig): List<DeadLinkRun> =
        deadLinkRuns(rig) { favours, comesBack, talking -> deadLinkRun(rig, favours, comesBack, talking) }

    private suspend fun <R> deadLinkRuns(rig: DeadLinkRig, run: suspend (Favours, MeshReturn, Boolean) -> R): List<R> = withContext(rig.context) {
        Favours.entries.flatMap { favours ->
            rig.returns.flatMap { comesBack ->
                listOf(false, true).map { also -> async { run(favours, comesBack, also) } }
            }
        }.awaitAll()
    }

    /** Runs [body] on a pair that has met, with what the end that is asleep hears. Whatever [body] adds to the readers is cancelled at the end. */
    private suspend fun <R> onDeadLinkPair(
        rig: DeadLinkRig,
        favours: Favours,
        comesBack: MeshReturn,
        talking: Boolean,
        body: suspend CoroutineScope.(DeadLinkPair, Heard, MutableList<Job>) -> R,
    ): R = coroutineScope {
        val pair = rig.pair(favours, comesBack)
        val readers = mutableListOf<Job>()
        try {
            val asleep = pair.asleep
            assertNotNull(withTimeoutOrNull(rig.patience) { while (!pair.isTogether()) delay(rig.step / 10) }, "rig: the pair never met")

            val atAsleep = reading(asleep).also { readers += it.job }
            if (talking) readers += launch { while (true) { bestEffort { asleep.broadcast(NOISE.encodeToByteArray()) }; delay(rig.step / 10) } }
            body(pair, atAsleep, readers)
        } finally {
            readers.forEach { it.cancel() }
            withContext(NonCancellable) { pair.release() }
        }
    }

    private fun DeadLinkPair.isTogether() = asleep.selfId in awake.peers.value && awake.selfId in asleep.peers.value

    private suspend fun deadLinkRun(rig: DeadLinkRig, favours: Favours, comesBack: MeshReturn, talking: Boolean): DeadLinkRun =
        onDeadLinkPair(rig, favours, comesBack, talking) { pair, atAsleep, readers ->
            val asleep = pair.asleep
            pair.die()
            val noticed = withTimeoutOrNull(rig.patience) { pair.awake.peers.first { asleep.selfId !in it } }
            assertNotNull(noticed, "rig: the end that is awake never lost the other")
            assertTrue(pair.awake.selfId in asleep.peers.value, "rig: the end that is asleep found out too")

            var dials = 0
            val back = withTimeoutOrNull(rig.patience) {
                while (true) {
                    if (asleep.selfId !in pair.awake.peers.value) {
                        pair.dialAgain()
                        dials++
                    }
                    delay(rig.step)
                    if (pair.isTogether()) break
                }
            }
            val wrong = if (back == null) NEVER_BACK else {
                val atAwake = reading(pair.awake).also { readers += it.job }
                whatGoesWrongAfterwards(rig, pair, atAwake, atAsleep)
            }
            DeadLinkRun(favours, comesBack, talking, dials, wrong)
        }

    /** The pair is together again. It has to stay so, and to lose, repeat and reorder nothing. */
    private suspend fun whatGoesWrongAfterwards(rig: DeadLinkRig, pair: DeadLinkPair, atAwake: Heard, atAsleep: Heard): String? = coroutineScope {
        val (awake, asleep) = pair.awake to pair.asleep
        val before = awake.peers.value to asleep.peers.value
        val changes = MutableStateFlow(emptyList<Set<PeerId>>())
        val watching = listOf(awake, asleep).map { seam -> launch { seam.peers.drop(1).collect { now -> changes.update { it + listOf(now) } } } }
        val sent = List(DEAD_LINK_FRAMES) { "frame-$it" }
        val refused = mutableListOf<String>()
        for (text in sent) {
            for ((from, to) in listOf(awake to asleep, asleep to awake)) {
                bestEffort { from.sendTo(to.selfId, text.encodeToByteArray()) }?.let { refused += "$text from ${from.selfId.value}: $it" }
            }
            delay(rig.patience / DEAD_LINK_FRAMES)
        }
        watching.forEach { it.cancel() }
        when {
            atAsleep.texts().isEmpty() && atAwake.texts().isEmpty() -> STILL_DEAD
            changes.value.isNotEmpty() || before != awake.peers.value to asleep.peers.value -> "it changed again: ${changes.value}"
            refused.isNotEmpty() -> "sends failed: $refused"
            atAsleep.texts() != sent -> "the end that was asleep heard ${atAsleep.texts()}"
            atAwake.texts() != sent -> "the end that was awake heard ${atAwake.texts()}"
            else -> null
        }
    }

    private class Heard(val job: Job, private val all: StateFlow<List<String>>) {
        fun texts(): List<String> = all.value.filter { it != NOISE }
    }

    private fun CoroutineScope.reading(seam: Seam): Heard {
        val all = MutableStateFlow(emptyList<String>())
        return Heard(launch { seam.incoming.collect { frame -> all.update { it + frame.toByteArray().decodeToString() } } }, all)
    }

    /** What [block] threw, unless it was this coroutine's own cancellation. */
    private suspend fun bestEffort(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        failure
    }

    /** Runs [body] on a new mesh of [n], and closes it after: a seam's timers would otherwise keep the test from ending. */
    private fun onMeshOf(n: Int, body: suspend (List<Seam>) -> Unit): TestResult = runTest {
        val seams = newMeshOfSize(n)
        try {
            body(seams)
        } finally {
            closeAll(seams)
        }
    }

    private suspend fun closeAll(seams: List<Seam>) = withContext(NonCancellable) {
        // Tear every seam down so a fabric that treats peer loss as *recoverable* (e.g. NwSeam since
        // #1513) does not leave survivors' redial loops re-arming against the departed peer — an
        // unbounded re-arm would spin runTest's terminal advanceUntilIdle. close() is idempotent.
        // BOUNDED best-effort: NonCancellable shields cleanup from outer cancellation; withTimeoutOrNull
        // bounds a close() that can wedge on a dead transport so one fabric can't hang the suite; a
        // timeout/error is deliberately swallowed (real close bugs surface in the close-obligation tests).
        //
        // The per-seam guard sits OUTSIDE the bound and is a plain `catch (Throwable)`, not a
        // `runCatchingCancellable` inside it (#1803). `withTimeoutOrNull` absorbs its own timeout; what it
        // rethrows is a `CancellationException` the fabric's `close` minted itself, and inside the shield
        // ours is never cancelled, so that is the only kind reachable. Letting it out would escape the
        // whole block, leaving every later seam in the mesh un-closed with its redial loop re-arming.
        seams.forEach { seam ->
            try {
                withTimeoutOrNull(2.seconds) { seam.close() }
            } catch (_: Throwable) {
                // Best-effort: one seam refusing to close must not strand the rest of the mesh.
            }
        }
    }

    private companion object {
        const val NEVER_BACK: String = "they were never both back for a whole step"
        const val STILL_DEAD: String = "neither end heard anything of the other"
        const val NOISE: String = "noise"
        const val DEAD_LINK_FRAMES: Int = 3
        const val REDIAL_FRAMES: Int = 200
        const val REDIAL_BURST: Int = 10

        /** How many runs a machine that stands still gets. */
        const val MOST_SLOW_RUNS: Int = 5

        /** How often a rig may see nothing in all four of its runs. */
        const val MOST_BLIND_ROUNDS: Int = 5

        /** Together 24 MiB, and more frames than the 256 each buffer on the way holds by default. */
        const val STALL_FRAMES: Int = 1_536
        const val STALL_FRAME_BYTES: Int = 16 * 1024

        /**
         * Nine times the window of a paced link, which is 16 of these frames. A queue of 4 MiB holds 255.
         */
        const val QUEUED_MEANWHILE: Int = 144

        /** 1 MiB, an eighth of what a gossip member queues for each neighbour. */
        const val STALL_BURST: Int = 64

        /**
         * The frames whose exactly-once delivery is under test. More than one on purpose — see
         * [broadcastIsDeliveredExactlyOnceToEveryPeer]'s comment: a single payload cannot hold a
         * duplicate that only starts after the first frame.
         */
        val PAYLOADS: List<ByteArray> = listOf(
            byteArrayOf(0x11, 0x01),
            byteArrayOf(0x11, 0x02),
            byteArrayOf(0x11, 0x03),
        )

        /** The window's closing brace. Distinct from every entry in [PAYLOADS] in its first byte. */
        val SENTINEL: ByteArray = byteArrayOf(0x22, 0x00)
    }
}
