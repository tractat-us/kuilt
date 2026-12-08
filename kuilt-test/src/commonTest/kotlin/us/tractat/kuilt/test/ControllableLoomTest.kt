package us.tractat.kuilt.test

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ControllableLoomTest {

    // ── Basic mesh (default / pass-through) ───────────────────────────────────

    @Test
    fun `availability is Available`() {
        assertEquals(FabricAvailability.Available, ControllableLoom().availability())
    }

    @Test
    fun `weave New uses pattern displayName as selfId`() = runTest {
        val loom = ControllableLoom()
        val seam = loom.host(Pattern("alice"))
        assertEquals(PeerId("alice"), seam.selfId)
    }

    @Test
    fun `weave Existing uses tag displayName as selfId`() = runTest {
        val loom = ControllableLoom()
        loom.host(Pattern("room"))
        val seam = loom.join(InMemoryTag("bob"))
        assertEquals(PeerId("bob"), seam.selfId)
    }

    @Test
    fun `blank displayName falls back to auto peer-N id`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern(""))
        val b = loom.host(Pattern(""))
        assertFalse(a.selfId == b.selfId, "auto IDs must be distinct")
    }

    @Test
    fun `peers StateFlow contains all joined peers`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))
        assertTrue(PeerId("a") in a.peers.value)
        assertTrue(PeerId("b") in a.peers.value)
        assertTrue(PeerId("a") in b.peers.value)
    }

    @Test
    fun `broadcast delivers to all other peers immediately by default`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))
        val c = loom.join(InMemoryTag("c"))

        val frameB = async { b.incoming.first() }
        val frameC = async { c.incoming.first() }

        a.broadcast(byteArrayOf(1, 2))

        assertContentEquals(byteArrayOf(1, 2), frameB.await().toByteArray())
        assertContentEquals(byteArrayOf(1, 2), frameC.await().toByteArray())
    }

    @Test
    fun `broadcast does not echo back to sender`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        loom.join(InMemoryTag("b"))  // needs a peer to route to

        // If a.incoming were to receive, it would be buffered — we check it stays empty
        // after the broadcast by observing that b receives it but a's channel has nothing.
        val b = loom.join(InMemoryTag("b2"))
        val bFrame = async { b.incoming.first() }
        a.broadcast(byteArrayOf(99))
        bFrame.await() // b got it
        assertEquals(0, loom.bufferedCount(a.selfId))
    }

    @Test
    fun `frames arrive in broadcast order`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))

        val frames = async { b.incoming.take(3).toList() }
        a.broadcast(byteArrayOf(1))
        a.broadcast(byteArrayOf(2))
        a.broadcast(byteArrayOf(3))

        val received = frames.await()
        assertContentEquals(byteArrayOf(1), received[0].toByteArray())
        assertContentEquals(byteArrayOf(2), received[1].toByteArray())
        assertContentEquals(byteArrayOf(3), received[2].toByteArray())
    }

    @Test
    fun `sender is stamped correctly on received frames`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))

        val frame = async { b.incoming.first() }
        a.broadcast(byteArrayOf(7))

        assertEquals(PeerId("a"), frame.await().sender)
    }

    // ── holdDelivery / releaseDelivery ────────────────────────────────────────

    @Test
    fun `holdDelivery buffers frames instead of delivering them`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))

        loom.holdDelivery(b.selfId)
        a.broadcast(byteArrayOf(42))

        assertEquals(1, loom.bufferedCount(b.selfId))
    }

    @Test
    fun `releaseDelivery flushes buffered frames to incoming`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))

        loom.holdDelivery(b.selfId)
        a.broadcast(byteArrayOf(1))
        a.broadcast(byteArrayOf(2))

        assertEquals(2, loom.bufferedCount(b.selfId))

        val frames = async { b.incoming.take(2).toList() }
        loom.releaseDelivery(b.selfId)

        val received = frames.await()
        assertContentEquals(byteArrayOf(1), received[0].toByteArray())
        assertContentEquals(byteArrayOf(2), received[1].toByteArray())
        assertEquals(0, loom.bufferedCount(b.selfId))
    }

    @Test
    fun `releaseDelivery restores immediate delivery for subsequent frames`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))

        loom.holdDelivery(b.selfId)
        loom.releaseDelivery(b.selfId)

        val frame = async { b.incoming.first() }
        a.broadcast(byteArrayOf(55))
        assertContentEquals(byteArrayOf(55), frame.await().toByteArray())
    }

    @Test
    fun `hold affects only the targeted peer`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))
        val c = loom.join(InMemoryTag("c"))

        loom.holdDelivery(b.selfId)

        val cFrame = async { c.incoming.first() }
        a.broadcast(byteArrayOf(7))

        // c receives immediately despite b being held
        assertContentEquals(byteArrayOf(7), cFrame.await().toByteArray())
        assertEquals(1, loom.bufferedCount(b.selfId))
    }

    // ── deliverNext ───────────────────────────────────────────────────────────

    @Test
    fun `deliverNext releases exactly one frame`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))

        loom.holdDelivery(b.selfId)
        a.broadcast(byteArrayOf(10))
        a.broadcast(byteArrayOf(20))
        a.broadcast(byteArrayOf(30))

        val firstFrame = async { b.incoming.first() }
        val delivered = loom.deliverNext(b.selfId)

        assertTrue(delivered)
        assertContentEquals(byteArrayOf(10), firstFrame.await().toByteArray())
        assertEquals(2, loom.bufferedCount(b.selfId))
    }

    @Test
    fun `deliverNext returns false when queue is empty`() = runTest {
        val loom = ControllableLoom()
        val id = PeerId("ghost")
        assertFalse(loom.deliverNext(id))
    }

    @Test
    fun `deliverNext preserves hold mode`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))

        loom.holdDelivery(b.selfId)
        a.broadcast(byteArrayOf(1))
        a.broadcast(byteArrayOf(2))

        loom.deliverNext(b.selfId)

        // hold mode still active — subsequent broadcast stays buffered
        a.broadcast(byteArrayOf(3))
        assertEquals(2, loom.bufferedCount(b.selfId))
    }

    // ── bufferedCount ─────────────────────────────────────────────────────────

    @Test
    fun `bufferedCount returns 0 when peer not held`() = runTest {
        val loom = ControllableLoom()
        val b = loom.host(Pattern("b"))
        assertEquals(0, loom.bufferedCount(b.selfId))
    }

    @Test
    fun `bufferedCount increments with each held frame`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))

        loom.holdDelivery(b.selfId)
        a.broadcast(byteArrayOf(1))
        a.broadcast(byteArrayOf(2))

        assertEquals(2, loom.bufferedCount(b.selfId))
    }

    // ── A Torn seam's roster collapses to { selfId } (#2443) ──────────────────
    //
    // `ControllableSeam.peers` used to BE the loom's shared registry, handed straight through — and
    // `close()` removes this peer from that registry. So a torn seam's roster was `registry − selfId`:
    // it kept advertising every remaining remote AND had dropped its own id, both halves of the #1816
    // obligation failing at once. `InMemoryLoom` — the loom this one is a drop-in replacement for —
    // carried the identical defect until #1849.
    //
    // The VALUE half is also asserted portably by `SeamConformanceSuite.peersCollapseToSelfIdWhenTorn`
    // via `ControllableLoomConformanceTest`. It is repeated here because this is where the ORDERING
    // half has to live, and a red on the value beside it is what makes the ordering red legible.

    @Test
    fun `a torn seam advertises exactly its own id`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        loom.join(InMemoryTag("b"))
        assertTrue(PeerId("b") in a.peers.value, "precondition: a remote must be in the roster before the tear")

        a.close()

        val peers = a.peers.value
        assertAll(
            {
                assertEquals(
                    emptySet(),
                    peers - a.selfId,
                    "a Torn seam must advertise NO reachable remote peer (Seam.peers): the shared registry " +
                        "outlives this seam, and a fixture that keeps handing it through names peers a torn " +
                        "fabric cannot reach",
                )
            },
            {
                assertTrue(
                    a.selfId in peers,
                    "a Torn seam's collapsed roster is { selfId }, not empty — removing self from the shared " +
                        "registry must not remove self from this seam's own view (got ${peers.map { it.value }})",
                )
            },
        )
    }

    /**
     * The ordering half, invisible to the portable suite: `peers` is a conflating `StateFlow`, so a
     * dispatched collector resumed after `close()` returns always reads the settled value and would pass
     * against any write order. Collecting on an [UnconfinedTestDispatcher] resumes the probe **inline**
     * inside the `_state` write, so what it reads is the value at exactly the instant `Torn` became
     * observable. Same shape, and same reason, as `CompositeCloseCollapseOrderTest` (#1816).
     */
    @Test
    fun `the collapsed roster is already published when Torn becomes observable`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        loom.join(InMemoryTag("b"))

        val peersWhenTornBecameVisible = CompletableDeferred<Set<PeerId>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            a.state.first { it is SeamState.Torn }
            peersWhenTornBecameVisible.complete(a.peers.value)
        }
        runCurrent()

        a.close()

        assertAll(
            {
                assertTrue(
                    peersWhenTornBecameVisible.isCompleted,
                    "the probe must have observed the terminal Torn — close() did not latch it",
                )
            },
            {
                assertEquals(
                    setOf(a.selfId),
                    peersWhenTornBecameVisible.getCompleted(),
                    "peers must ALREADY be collapsed at the instant Torn becomes observable (Seam.peers): " +
                        "a consumer woken by the terminal state must not read the pre-tear roster",
                )
            },
        )
    }

    /**
     * The control the collapse assertions rest on: a *live* seam still follows the shared registry, so
     * the collapse above is a latch rather than a permanent freeze at construction time. Without this a
     * `peers` hardwired to `setOf(selfId)` would pass both tests above and break every consumer.
     */
    @Test
    fun `a live seam still follows the shared registry as peers join and leave`() = runTest {
        val loom = ControllableLoom()
        val a = loom.host(Pattern("a"))
        val b = loom.join(InMemoryTag("b"))
        assertEquals(setOf(PeerId("a"), PeerId("b")), a.peers.value, "a must see b join")

        b.close()

        assertEquals(setOf(PeerId("a")), a.peers.value, "a must see b leave while staying Woven")
        assertTrue(a.state.value !is SeamState.Torn, "a itself never closed")
    }

    /**
     * The order `close()` rests on (#4251): the closing seam's latch is up before the registry it
     * leaves can read `{}`. The registry collector runs on an [UnconfinedTestDispatcher], inside the
     * registry write, so it reads the closing seam's `peers` at that instant. Same test as
     * `InMemorySeamNeverEmptyRosterTest.theLatchIsAlreadyUpWhenTheLastSeamEmptiesTheRegistry`.
     */
    @Test
    fun `the latch is already up when the last seam empties the registry`() = runTest {
        val loom = ControllableLoom()
        val host = loom.host(Pattern("host"))
        val joiner = loom.join(InMemoryTag("join"))
        joiner.close()
        val registryBeforeClose = loom.peersState.value

        val hostPeersWhenTheRegistryEmptied = CompletableDeferred<Set<PeerId>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            loom.peersState.first { it.isEmpty() }
            hostPeersWhenTheRegistryEmptied.complete(host.peers.value)
        }
        runCurrent()

        host.close()

        assertAll(
            { assertEquals(setOf(host.selfId), registryBeforeClose, "precondition: the host is the last seam") },
            { assertTrue(hostPeersWhenTheRegistryEmptied.isCompleted, "the probe must have seen the registry empty") },
            {
                assertEquals(
                    setOf(host.selfId),
                    hostPeersWhenTheRegistryEmptied.getCompleted(),
                    "the closing seam must latch its peers BEFORE it leaves the registry: a latch flipped " +
                        "after the registry empties lets the registry's {} through as this seam's roster",
                )
            },
        )
    }
}
