package us.tractat.kuilt.test

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.TransportRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Unit tests for [FlakyLifecycleSeam] and [FlakyLifecycleLoom].
 *
 * All tests run under [runTest] for virtual-time control — no wall-clock
 * dependencies. Seeded randomness in [FlapSchedule] makes soak tests
 * deterministic across runs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FlakyLifecycleSeamTest {

    // ── Task 1: Core state transitions ────────────────────────────────────────

    @Test
    fun `initial state is Woven`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            // Await rather than sample: the seam is Woven synchronously at
            // construction on JVM/native, but the wasmJs/browser microtask
            // scheduler can intermittently defer the first observation. `first`
            // returns immediately when already Woven and is robust to that
            // deferral, removing a wasmJs-only flake (see #142).
            assertIs<SeamState.Woven>(seam.state.first { it is SeamState.Woven })
        }

    @Test
    fun `enterWeaving transitions state to Weaving`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            seam.enterWeaving()

            assertIs<SeamState.Weaving>(seam.state.first { it is SeamState.Weaving })
        }

    @Test
    fun `recover after enterWeaving restores Woven`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            seam.enterWeaving()
            seam.recover()

            assertIs<SeamState.Woven>(seam.state.first { it is SeamState.Woven })
        }

    @Test
    fun `tear transitions to Torn with given reason`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            seam.tear(CloseReason.Unreachable)

            val torn = assertIs<SeamState.Torn>(seam.state.first { it is SeamState.Torn })
            assertEquals(CloseReason.Unreachable, torn.reason)
        }

    @Test
    fun `tear is terminal — subsequent recover has no effect`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            seam.tear(CloseReason.Unreachable)
            seam.recover()

            assertIs<SeamState.Torn>(seam.state.first { it is SeamState.Torn })
        }

    /**
     * The first tear's reason wins. This used to be pinned one level down, on the pure `onTear`
     * helper (`onTear_alreadyTorn_preservesOriginalReason`); #2633 replaced that helper with
     * [us.tractat.kuilt.core.SeamStateGate.tear], whose single-shot latch now decides it, so the
     * property is re-pinned HERE — at the level a consumer actually observes — rather than deleted
     * along with the helper.
     */
    @Test
    fun `a second tear does not overwrite the first reason`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            seam.tear(CloseReason.Normal)
            seam.tear(CloseReason.Unreachable)

            val torn = assertIs<SeamState.Torn>(seam.state.first { it is SeamState.Torn })
            assertEquals(CloseReason.Normal, torn.reason, "the winning tear's reason must stand")
        }

    /**
     * A seam whose delegate is **already** `Torn` is born terminal, and a later [tear] must not
     * relabel it.
     *
     * This is the arm that pins the constructor's latch (#2633). Before the migration the
     * `onTear(current, reason) === current` pre-check made a later `tear` a no-op; after it,
     * [us.tractat.kuilt.core.SeamStateGate.tear] is what refuses — and a gate merely *constructed*
     * with a `Torn` is **not latched**, so without the `init` latch this seam's reason would be
     * silently rewritten to `Unreachable` and the delegate re-closed. Deleting that one line reds
     * exactly this test.
     */
    @Test
    fun `a seam born torn keeps its delegate's reason through a later tear`() =
        runTest {
            val delegate = FakeSeam(initialState = SeamState.Torn(CloseReason.Normal))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            seam.tear(CloseReason.Unreachable)

            val torn = assertIs<SeamState.Torn>(seam.state.first { it is SeamState.Torn })
            assertEquals(CloseReason.Normal, torn.reason, "a born-torn seam's reason is already decided")
        }

    @Test
    fun `peers collapses to selfId-only while Weaving`() =
        runTest {
            val loom = InMemoryLoom()
            val delegateA = loom.host(Pattern("A"))
            loom.join(InMemoryTag("B"))
            val seam = FlakyLifecycleSeam(delegateA, backgroundScope)

            seam.enterWeaving()

            val expected = setOf(seam.selfId)
            assertEquals(expected, seam.peers.first { it == expected })
        }

    @Test
    fun `peers refills from delegate on recover`() =
        runTest {
            val loom = InMemoryLoom()
            val delegateA = loom.host(Pattern("A"))
            val delegateB = loom.join(InMemoryTag("B"))
            val seam = FlakyLifecycleSeam(delegateA, backgroundScope)

            seam.enterWeaving()
            seam.recover()

            val peers = seam.peers.first { seam.selfId in it && delegateB.selfId in it }
            assertAll(
                { assertTrue(seam.selfId in peers) },
                { assertTrue(delegateB.selfId in peers) },
            )
        }

    /**
     * [FlakyLifecycleSeam.recover] is stopped where it reads the delegate's roster, and the seam is torn there. The
     * real-thread arms are in `:kuilt-core`'s `FlakyLifecycleSeamTearLatchConcurrencyTest`; this one is the same every time.
     */
    @Test
    fun `a tear in the middle of recover leaves nobody in peers`() =
        runTest {
            val remote = PeerId("remote")
            val inner = FakeSeam(initialPeers = setOf(PeerId("self"), remote))
            var onRosterRead = {}
            val delegate = object : Seam by inner {
                override val peers: StateFlow<Roster> get() = inner.peers.also { onRosterRead() }
            }
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)
            seam.enterWeaving()
            var tears = 0
            onRosterRead = {
                tears++
                seam.tear(CloseReason.Normal)
            }

            seam.recover()

            assertAll(
                { assertTrue(tears > 0, "the rig did not fire: recover never read the delegate's roster") },
                { assertIs<SeamState.Torn>(seam.state.value) },
                { assertEquals(setOf(seam.selfId), seam.peers.value, "a torn seam names a peer") },
            )
        }

    // ── Task 2: Inbound gating ────────────────────────────────────────────────

    @Test
    fun `frames sent while Weaving are dropped and not delivered after recover`() =
        runTest {
            val loom = InMemoryLoom()
            val delegateA = loom.host(Pattern("A"))
            val delegateB = loom.join(InMemoryTag("B"))
            val seam = FlakyLifecycleSeam(delegateA, backgroundScope)

            // Collect all arriving frames from the start
            val received = async { seam.incoming.take(1).toList() }
            testScheduler.runCurrent() // ensure collector is subscribed

            seam.enterWeaving()
            // Frame sent while Weaving must be dropped
            delegateB.broadcast(byteArrayOf(1, 2, 3))
            testScheduler.advanceUntilIdle()

            // Still Weaving — received must still be pending (nothing delivered)
            assertFalse(received.isCompleted, "No frames should arrive while Weaving")

            seam.recover()

            // Frame sent after recover must be delivered
            delegateB.broadcast(byteArrayOf(99))
            testScheduler.advanceUntilIdle()

            val frames = received.await()
            assertAll(
                { assertEquals(1, frames.size) },
                { assertTrue(frames[0].toByteArray().contentEquals(byteArrayOf(99))) },
            )
        }

    @Test
    fun `frames sent after recover are delivered normally`() =
        runTest {
            val loom = InMemoryLoom()
            val delegateA = loom.host(Pattern("A"))
            val delegateB = loom.join(InMemoryTag("B"))
            val seam = FlakyLifecycleSeam(delegateA, backgroundScope)

            val received = async { seam.incoming.take(3).toList() }
            seam.enterWeaving()
            seam.recover()

            delegateB.broadcast(byteArrayOf(10))
            delegateB.broadcast(byteArrayOf(20))
            delegateB.broadcast(byteArrayOf(30))

            val frames = received.await()
            assertAll(
                { assertEquals(3, frames.size) },
                { assertTrue(frames[0].toByteArray().contentEquals(byteArrayOf(10))) },
                { assertTrue(frames[1].toByteArray().contentEquals(byteArrayOf(20))) },
                { assertTrue(frames[2].toByteArray().contentEquals(byteArrayOf(30))) },
            )
        }

    @Test
    fun `incoming completes when torn`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            val collectionJob = launch {
                seam.incoming.collect { }
            }
            testScheduler.runCurrent() // start the collect

            seam.tear(CloseReason.Normal)
            // Yield to let backgroundScope tasks (delegate.close) process,
            // then advance until all downstream work completes.
            yield()
            testScheduler.advanceUntilIdle()

            assertTrue(
                collectionJob.isCompleted || collectionJob.isCancelled,
                "incoming must complete or be cancellable after tear",
            )
        }

    // ── Task 3: blip and flapThenTear ─────────────────────────────────────────

    @Test
    fun `blip traces Woven-Weaving-Woven`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            val states = mutableListOf<SeamState>()
            val collector = launch { seam.state.collect { states += it } }

            seam.blip(weavingFor = 100.milliseconds)
            testScheduler.advanceUntilIdle()

            collector.cancel()

            assertAll(
                { assertTrue(states.any { it is SeamState.Weaving }, "Weaving must appear") },
                { assertIs<SeamState.Woven>(states.last()) },
            )
        }

    @Test
    fun `broadcast while Weaving is a no-op — does not throw and does not deliver`() =
        runTest {
            val loom = InMemoryLoom()
            val delegateA = loom.host(Pattern("A"))
            val delegateB = loom.join(InMemoryTag("B"))
            val seam = FlakyLifecycleSeam(delegateA, backgroundScope)

            seam.enterWeaving()

            // Should not throw; should not deliver anything to B
            seam.broadcast(byteArrayOf(42))
            testScheduler.advanceUntilIdle()

            var bReceived = false
            val probe = launch {
                delegateB.incoming.first()
                bReceived = true
            }
            testScheduler.advanceUntilIdle()
            probe.cancel()
            assertFalse(bReceived, "B must not receive a frame sent while Weaving")
        }

    @Test
    fun `flapThenTear ends in Torn after N blips`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            seam.flapThenTear(flaps = 3, weavingFor = 50.milliseconds, reason = CloseReason.Unreachable)
            testScheduler.advanceUntilIdle()

            val torn = assertIs<SeamState.Torn>(seam.state.first { it is SeamState.Torn })
            assertEquals(CloseReason.Unreachable, torn.reason)
        }

    @Test
    fun `flapThenTear — sends throw after terminal Torn`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            seam.flapThenTear(flaps = 1, weavingFor = 10.milliseconds, reason = CloseReason.Unreachable)
            testScheduler.advanceUntilIdle()

            assertFails { seam.broadcast(byteArrayOf(1)) }
        }

    // ── Task 4: FlapSchedule soak ─────────────────────────────────────────────

    @Test
    fun `FlapSchedule with giveUpAfter=2 terminates in Torn`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            val schedule = FlapSchedule(
                seed = 42L,
                meanUptime = 50.milliseconds,
                meanDowntime = 20.milliseconds,
                giveUpAfter = 2,
            )
            val job = seam.drive(schedule)
            job.join()

            assertIs<SeamState.Torn>(seam.state.first { it is SeamState.Torn })
        }

    @Test
    fun `FlapSchedule with giveUpAfter=0 never tears on its own`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            val schedule = FlapSchedule(
                seed = 1L,
                meanUptime = 50.milliseconds,
                meanDowntime = 20.milliseconds,
                giveUpAfter = 0,
            )
            val job = seam.drive(schedule)
            // Advance enough virtual time for a few potential flaps
            testScheduler.advanceTimeBy(500)
            testScheduler.runCurrent()

            // Must NOT be torn — giveUpAfter=0 means infinite running
            assertFalse(seam.state.value is SeamState.Torn, "giveUpAfter=0 must not tear")
            job.cancel()
        }

    @Test
    fun `FlapSchedule is deterministic — same seed produces same flap count`() =
        runTest {
            suspend fun countFlaps(seed: Long): Int {
                val innerLoom = InMemoryLoom()
                val del = innerLoom.host(Pattern("X"))
                val s = FlakyLifecycleSeam(del, backgroundScope)
                val states = mutableListOf<SeamState>()
                val collector = launch { s.state.collect { states += it } }
                val job = s.drive(FlapSchedule(seed = seed, meanUptime = 30.milliseconds, meanDowntime = 10.milliseconds, giveUpAfter = 3))
                job.join()
                collector.cancel()
                return states.count { it is SeamState.Weaving }
            }

            val run1 = countFlaps(99L)
            val run2 = countFlaps(99L)
            assertEquals(run1, run2)
        }

    // ── Fix 1: close() must drive terminal Torn ───────────────────────────────

    @Test
    fun `close drives terminal Torn and sends throw`() =
        runTest {
            val delegate = InMemoryLoom().host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegate, backgroundScope)

            seam.close(CloseReason.Normal)
            testScheduler.advanceUntilIdle()

            assertEquals(SeamState.Torn(CloseReason.Normal), seam.state.first { it == SeamState.Torn(CloseReason.Normal) })
            assertFailsWith<SeamTorn> { seam.broadcast(byteArrayOf(1)) }
        }

    // ── Single-source invariant ───────────────────────────────────────────────

    /**
     * Contract/regression: [peers] must stay `{selfId}` throughout a
     * [SeamState.Weaving] window even when the delegate gains a new peer during it.
     *
     * Trivial-pass on the confined test dispatcher — the collector's check-and-write
     * is atomic there, so the cross-thread race cannot manifest in this test.
     * Documents the contract; does not reproduce the race.
     */
    @Test
    fun `peers stays selfId-only throughout Weaving even when delegate gains a peer`() =
        runTest {
            val loom = InMemoryLoom()
            val delegateA = loom.host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegateA, backgroundScope)

            seam.enterWeaving()
            // Peer B joins the underlying loom while the seam is Weaving.
            loom.join(InMemoryTag("B"))
            testScheduler.runCurrent()

            // peers must remain {selfId} — the Weaving gate must hold.
            val expected = setOf(seam.selfId)
            assertEquals(expected, seam.peers.first { it == expected })
        }

    // ── Live Woven membership tracking ───────────────────────────────────────

    @Test
    fun `peers reflects delegate membership changes while Woven`() =
        runTest {
            val loom = InMemoryLoom()
            val delegateA = loom.host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegateA, backgroundScope)
            // Prime the delegate.peers collector so it is subscribed before B joins.
            testScheduler.runCurrent()

            assertEquals(setOf(seam.selfId), seam.peers.value)

            // B joins the same mesh — the background collector forwards the update.
            val delegateB = loom.join(InMemoryTag("B"))

            // Await the background-collector forwarding B's join to seam.peers rather
            // than sampling with .value — the collector is launched in backgroundScope
            // and on wasmJs may not have run yet when we check (fixes #142 flake class).
            val peers = seam.peers.first { delegateB.selfId in it }
            assertAll(
                { assertTrue(seam.selfId in peers, "selfId must be in peers") },
                { assertTrue(delegateB.selfId in peers, "B must appear without recover()") },
            )
        }

    // ── Fix 2: peers refreshes from delegate on recover ───────────────────────

    @Test
    fun `peers refills from delegate on recover after delegate membership changed`() =
        runTest {
            val loom = InMemoryLoom()
            val delegateA = loom.host(Pattern("A"))
            val seam = FlakyLifecycleSeam(delegateA, backgroundScope)

            seam.enterWeaving()
            val delegateB = loom.join(InMemoryTag("B"))
            testScheduler.runCurrent()

            // recover() must refresh peers from the delegate synchronously.
            seam.recover()

            val peers = seam.peers.first { seam.selfId in it && delegateB.selfId in it }
            assertAll(
                { assertTrue(seam.selfId in peers, "selfId must be in peers after recover") },
                { assertTrue(delegateB.selfId in peers, "B must appear after recover()") },
            )
        }

    // ── FlakyLifecycleLoom ────────────────────────────────────────────────────

    @Test
    fun `FlakyLifecycleLoom wraps weave results in FlakyLifecycleSeam`() =
        runTest {
            val loom = FlakyLifecycleLoom(InMemoryLoom(), backgroundScope)
            val seam = loom.host(Pattern("A"))

            assertIs<FlakyLifecycleSeam>(seam)
        }

    @Test
    fun `FlakyLifecycleLoom links list grows in creation order`() =
        runTest {
            val loom = FlakyLifecycleLoom(InMemoryLoom(), backgroundScope)
            val a = loom.host(Pattern("A"))
            val b = loom.join(InMemoryTag("B"))

            assertAll(
                { assertEquals(2, loom.links.size) },
                { assertEquals(a.selfId, loom.links[0].selfId) },
                { assertEquals(b.selfId, loom.links[1].selfId) },
            )
        }

    // ── capability() forwards the delegate's verdict (#1936) ──────────────────

    /**
     * [FlakyLifecycleLoom] flaps its seams' *lifecycle*; it does not change which fabric carries
     * them or whether that fabric is usable on this runtime. So the delegate's verdict is this
     * loom's verdict, and one of its own would overwrite one that was correctly established a layer down.
     */
    @Test
    fun `FlakyLifecycleLoom capability forwards the delegate's established verdict`() =
        runTest {
            val declared = testCapability(
                roles = setOf(TransportRole.WifiDirect, TransportRole.Bluetooth),
                availability = FabricAvailability.Unavailable("delegate fabric unusable on this runtime"),
            )
            val delegate = FixedCapabilityLoom(declared)
            val loom = FlakyLifecycleLoom(delegate, backgroundScope)

            assertAll(
                { assertEquals(declared, loom.capability(), "FlakyLifecycleLoom must forward its delegate's capability()") },
                {
                    assertEquals(
                        declared.availability,
                        loom.availability(),
                        "availability() derives from the forwarded capability()",
                    )
                },
                { assertEquals(0, delegate.weaveCount, "capability() is a pre-connect surface — reading it must not weave") },
            )
        }
}

// ── Test helpers ──────────────────────────────────────────────────────────────

