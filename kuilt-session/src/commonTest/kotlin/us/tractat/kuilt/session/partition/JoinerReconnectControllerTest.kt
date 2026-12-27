@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.partition

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Unit tests for [DefaultJoinerReconnectController].
 *
 * All tests run under [runTest] (virtual time). The injected [clock] always
 * returns 0 so [testScheduler.advanceTimeBy] drives the only time source —
 * no wall-clock dependency.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class JoinerReconnectControllerTest {
    private val sessionId = RoomId("session-abc")
    private val otherSession = RoomId("session-xyz")
    private val peerA = PeerId("peer-a")
    private val peerB = PeerId("peer-b")
    private val windowMs = 60_000L

    // Clock always returns 0; virtual time is advanced via testScheduler.
    private val fixedClock: () -> Long = { 0L }

    // The controller never reads who proved what (the room checks it first, #3159, #3165), so any key will do.
    private val keyA = fakeDidKey(1)
    private val keyB = fakeDidKey(2)

    private fun controller(scope: kotlinx.coroutines.CoroutineScope) =
        DefaultJoinerReconnectController(
            roomId = sessionId,
            reconnectWindowMs = windowMs,
            clock = fixedClock,
            scope = scope,
        )

    // ── Window opened ─────────────────────────────────────────────────────────

    @Test
    fun `WindowOpened event fires when peer goes unresponsive`() =
        runTest {
            val ctrl = controller(backgroundScope)

            val eventJob = async { ctrl.events.first() }
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)

            val event = eventJob.await()
            assertIs<JoinerReconnectEvent.WindowOpened>(event)
            assertAll(
                { assertEquals(peerA, event.peerId) },
                { assertEquals(windowMs, event.expiresAt) },
            )
        }

    /**
     * [JoinerReconnectEvent.WindowOpened.detectedAt] is the `at` the controller was **handed**,
     * echoed unchanged — the identity of the partition episode this window belongs to (#1781).
     *
     * The fixture's [fixedClock] reads 0 while the drop is reported at [DROP_AT], so the two
     * candidate sources are distinguishable: an implementation that sampled a clock at the emit
     * site — which would name *when the announcement was made* rather than *which drop it is
     * about*, reintroducing exactly the ambiguity the field exists to remove — reads 0 here.
     */
    @Test
    fun `WindowOpened echoes the detection instant it was handed rather than a clock read`() =
        runTest {
            val ctrl = controller(backgroundScope)

            val eventJob = async { ctrl.events.first() }
            ctrl.onPeerUnresponsive(peerA, at = DROP_AT)
            testScheduler.advanceTimeBy(1)

            val event = assertIs<JoinerReconnectEvent.WindowOpened>(eventJob.await())
            assertAll(
                {
                    assertEquals(
                        DROP_AT,
                        event.detectedAt,
                        "detectedAt must be the reported drop instant; 0 would mean it came from the clock",
                    )
                },
                {
                    assertEquals(
                        DROP_AT + windowMs,
                        event.expiresAt,
                        "…and the deadline is still measured from that same instant",
                    )
                },
            )
        }

    // ── Happy-path resume ─────────────────────────────────────────────────────

    @Test
    fun `resume within window returns Success and emits Resumed`() =
        runTest {
            val ctrl = controller(backgroundScope)

            // Subscribe before triggering so we catch all events.
            val eventsJob = async { ctrl.events.take(2).toList() }

            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1) // flush WindowOpened

            val token = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)
            val result = ctrl.tryResume(token, at = 30_000L)

            testScheduler.advanceUntilIdle()
            val events = eventsJob.await()

            assertAll(
                { assertIs<ResumeResult.Success>(result) },
                { assertIs<JoinerReconnectEvent.WindowOpened>(events[0]) },
                { assertIs<JoinerReconnectEvent.Resumed>(events[1]) },
                { assertEquals(peerA, (events[1] as JoinerReconnectEvent.Resumed).peerId) },
            )
        }

    @Test
    fun `second tryResume after success returns WindowClosed`() =
        runTest {
            val ctrl = controller(backgroundScope)
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)

            val token = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)
            ctrl.tryResume(token, at = 1L)

            val secondResult = ctrl.tryResume(token, at = 2L)
            assertIs<ResumeResult.WindowClosed>(secondResult)
        }

    // ── Window expiry ─────────────────────────────────────────────────────────

    @Test
    fun `resume after window expiry returns WindowClosed`() =
        runTest {
            val ctrl = controller(backgroundScope)
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)

            // Advance past the full window.
            testScheduler.advanceTimeBy(windowMs)
            testScheduler.runCurrent()

            val token = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)
            val result = ctrl.tryResume(token, at = windowMs + 1L)
            assertIs<ResumeResult.WindowClosed>(result)
        }

    @Test
    fun `WindowExpired event fires at exactly reconnectWindow after unresponsive`() =
        runTest {
            val ctrl = controller(backgroundScope)

            val eventsJob = async { ctrl.events.take(2).toList() }
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1) // flush WindowOpened

            testScheduler.advanceTimeBy(windowMs - 1)
            testScheduler.runCurrent()

            // One ms before expiry — should only have WindowOpened so far.
            // Now cross the boundary.
            testScheduler.advanceTimeBy(1)
            testScheduler.runCurrent()

            val events = eventsJob.await()
            assertAll(
                { assertIs<JoinerReconnectEvent.WindowOpened>(events[0]) },
                { assertIs<JoinerReconnectEvent.WindowExpired>(events[1]) },
                { assertEquals(peerA, (events[1] as JoinerReconnectEvent.WindowExpired).peerId) },
            )
        }

    @Test
    fun `WindowExpired echoes the detection instant of the window it closes`() =
        runTest {
            val ctrl = controller(backgroundScope)

            val eventsJob = async { ctrl.events.take(2).toList() }
            // Not 0: an `at` of 0 is indistinguishable from an un-set field and from a `clock()`
            // read (the injected clock returns 0), so it could not tell an echo from either.
            ctrl.onPeerUnresponsive(peerA, at = DETECTED_AT)
            testScheduler.advanceTimeBy(1)

            ctrl.expire(peerA, at = DETECTED_AT + 10L)
            testScheduler.advanceTimeBy(1)

            val expired = assertIs<JoinerReconnectEvent.WindowExpired>(eventsJob.await()[1])
            assertAll(
                {
                    assertEquals(
                        DETECTED_AT,
                        expired.detectedAt,
                        "the expiry must name the episode it closes, echoed from onPeerUnresponsive",
                    )
                },
                {
                    assertEquals(
                        DETECTED_AT + 10L,
                        expired.at,
                        "…and `at` stays the expiry instant, so the two are not the same field twice",
                    )
                },
            )
        }

    // ── Recovery closes the window without expiring it ────────────────────────

    /**
     * The #2556 root cause, at the controller: a peer restored by the liveness detector alone never
     * presents a token, so `tryResume` — the only other thing that closes a window — is never
     * reached, and the timer stayed armed behind a peer that was already back. Its `WindowExpired`
     * is what a room fans out as an authoritative farewell.
     *
     * The advance is a **full window past** the deadline, not up to it: a test that stopped at the
     * deadline could not distinguish "disarmed" from "not yet fired".
     */
    @Test
    fun `onPeerRecovered disarms the timer so no WindowExpired ever fires`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val events = mutableListOf<JoinerReconnectEvent>()
            val collector = backgroundScope.launch { ctrl.events.collect { events += it } }
            testScheduler.runCurrent()

            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)
            ctrl.onPeerRecovered(peerA, at = 1L)
            testScheduler.advanceTimeBy(windowMs * 2)
            testScheduler.runCurrent()
            collector.cancel()

            assertAll(
                {
                    assertEquals(
                        1,
                        events.size,
                        "rig: exactly the WindowOpened must have been seen — observed $events",
                    )
                },
                { assertIs<JoinerReconnectEvent.WindowOpened>(events.single()) },
            )
        }

    /**
     * Recovery closes the window **without expiring it**, and the difference is observable: an
     * expiry would leave the window terminally closed, so the next `tryResume` would answer
     * [ResumeResult.WindowClosed] — "re-join fresh" — for a peer whose window merely stopped being
     * needed. Routing recovery through `expire` would pass the test above and fail this one.
     */
    @Test
    fun `tryResume after onPeerRecovered is not answered as a closed window`() =
        runTest {
            val ctrl = controller(backgroundScope)
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)

            ctrl.onPeerRecovered(peerA, at = 1L)
            testScheduler.advanceTimeBy(1)

            val token = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)
            assertEquals(
                ResumeResult.Success,
                ctrl.tryResume(token, at = 2L),
                "a window whose peer recovered is closed, not expired — an in-flight resume must " +
                    "still be honoured rather than told the seat is gone",
            )
        }

    @Test
    fun `onPeerRecovered for a peer with no window is a no-op`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val events = mutableListOf<JoinerReconnectEvent>()
            val collector = backgroundScope.launch { ctrl.events.collect { events += it } }
            testScheduler.runCurrent()

            ctrl.onPeerRecovered(peerB, at = 5L)
            testScheduler.advanceTimeBy(windowMs * 2)
            testScheduler.runCurrent()
            collector.cancel()

            assertEquals(emptyList(), events, "no window was open, so nothing may be announced")
        }

    // ── force-expire ──────────────────────────────────────────────────────────

    @Test
    fun `expire short-circuits timer and emits WindowExpired`() =
        runTest {
            val ctrl = controller(backgroundScope)

            val eventsJob = async { ctrl.events.take(2).toList() }
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)

            ctrl.expire(peerA, at = 1_000L)
            testScheduler.advanceTimeBy(1)

            val events = eventsJob.await()
            assertAll(
                { assertIs<JoinerReconnectEvent.WindowOpened>(events[0]) },
                { assertIs<JoinerReconnectEvent.WindowExpired>(events[1]) },
            )
        }

    @Test
    fun `tryResume after expire returns WindowClosed`() =
        runTest {
            val ctrl = controller(backgroundScope)
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)

            ctrl.expire(peerA, at = 1_000L)
            testScheduler.advanceTimeBy(1)

            val token = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)
            val result = ctrl.tryResume(token, at = 1_001L)
            assertIs<ResumeResult.WindowClosed>(result)
        }

    // ── Session mismatch ──────────────────────────────────────────────────────

    @Test
    fun `mismatched RoomId returns WindowClosed`() =
        runTest {
            val ctrl = controller(backgroundScope)
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)

            val token = ProvenResume(peerId = peerA, roomId = otherSession, key = keyA)
            val result = ctrl.tryResume(token, at = 1L)

            assertEquals(ResumeResult.WindowClosed, result)
        }

    @Test
    fun `mismatched RoomId does not close the window`() =
        runTest {
            val ctrl = controller(backgroundScope)
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)

            // Wrong session — should bounce.
            val badToken = ProvenResume(peerId = peerA, roomId = otherSession, key = keyA)
            ctrl.tryResume(badToken, at = 1L)

            // Correct session — window must still be open.
            val goodToken = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)
            val result = ctrl.tryResume(goodToken, at = 2L)
            assertIs<ResumeResult.Success>(result)
        }

    // ── Unknown peer ──────────────────────────────────────────────────────────

    @Test
    fun `tryResume for peer with no open window returns WindowNotYetOpen`() =
        runTest {
            val ctrl = controller(backgroundScope)

            val token = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)
            val result = ctrl.tryResume(token, at = 0L)
            assertIs<ResumeResult.WindowNotYetOpen>(result)
        }

    /**
     * The #1572 split. A window that has **not opened yet** is the fast-reconnect race — the
     * joiner re-wove before the host's detector fired, and a retry a moment later recovers it.
     * A window that **expired** (or whose token was already consumed) is terminal: no retry can
     * ever succeed. Folding both into one result is what forced the joiner to retry blindly for
     * the whole window before surfacing a genuinely terminal refusal.
     */
    @Test
    fun `a window that never opened is distinguishable from one that expired`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val token = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)

            val neverOpened = ctrl.tryResume(token, at = 0L)

            ctrl.onPeerUnresponsive(peerA, at = 0L)
            testScheduler.advanceTimeBy(1)
            ctrl.expire(peerA, at = 1L)
            testScheduler.advanceTimeBy(1)
            val expired = ctrl.tryResume(token, at = 2L)

            assertAll(
                { assertIs<ResumeResult.WindowNotYetOpen>(neverOpened) },
                { assertIs<ResumeResult.WindowClosed>(expired) },
            )
        }

    // ── Per-peer independence ─────────────────────────────────────────────────

    @Test
    fun `peerA expiring does not affect peerB window`() =
        runTest {
            val ctrl = controller(backgroundScope)

            ctrl.onPeerUnresponsive(peerA, at = 0L)
            ctrl.onPeerUnresponsive(peerB, at = 0L)
            testScheduler.advanceTimeBy(1)

            ctrl.expire(peerA, at = 1_000L)
            testScheduler.advanceTimeBy(1)

            val tokenB = ProvenResume(peerId = peerB, roomId = sessionId, key = keyB)
            val result = ctrl.tryResume(tokenB, at = 1_001L)
            assertIs<ResumeResult.Success>(result)
        }

    @Test
    fun `two peers have independent windows that both expire independently`() =
        runTest {
            val ctrl = controller(backgroundScope)

            val eventsJob = async { ctrl.events.take(4).toList() }
            ctrl.onPeerUnresponsive(peerA, at = 0L)
            ctrl.onPeerUnresponsive(peerB, at = 0L)
            testScheduler.advanceTimeBy(1)

            // Advance past the full window so both expire.
            testScheduler.advanceTimeBy(windowMs)
            testScheduler.runCurrent()

            val events = eventsJob.await()
            val expired = events.filterIsInstance<JoinerReconnectEvent.WindowExpired>()
            assertAll(
                { assertEquals(2, expired.size) },
                { assertEquals(setOf(peerA, peerB), expired.map { it.peerId }.toSet()) },
            )
        }

    // ── Calls ordered by their instant (#3673) ────────────────────────────────
    //
    // The fixture's clock reads 0, so a window opened at `at` expires at virtual `at + windowMs`.

    /** A call for an ended membership arrives after the newer window opened, and changes nothing. */
    @Test
    fun `an older open is ignored while the held window is live`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val events = collect(ctrl)

            ctrl.onPeerUnresponsive(peerA, at = 200L)
            testScheduler.runCurrent()
            ctrl.onPeerUnresponsive(peerA, at = 100L)
            testScheduler.advanceTimeBy(150L + windowMs)
            testScheduler.runCurrent()
            val byOlderDeadline = events.map { it.normalised() }
            testScheduler.advanceTimeBy(100L)
            testScheduler.runCurrent()

            assertAll(
                { assertEquals(listOf(opened(200L)), byOlderDeadline, "the older open neither replaced nor expired it") },
                { assertEquals(listOf(opened(200L), expired(200L)), events.map { it.normalised() }, "the held window expires at its own deadline") },
            )
        }

    /** As above, with both opens launched before either runs: the older one is still the later to land. */
    @Test
    fun `two opens where the older lands last keep the newer window`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val events = collect(ctrl)

            ctrl.onPeerUnresponsive(peerA, at = 200L)
            ctrl.onPeerUnresponsive(peerA, at = 100L)
            testScheduler.advanceTimeBy(250L + windowMs)
            testScheduler.runCurrent()

            assertEquals(listOf(opened(200L), expired(200L)), events.map { it.normalised() })
        }

    /**
     * Once the held window has finished, an older `at` is not a stale call it must be protected from:
     * it is what a wall clock that stepped back reports for the next drop. Refused, that drop would get
     * no window, so nothing would ever expire its seat.
     */
    @Test
    fun `an older open after a disarmed window opens one`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val events = collect(ctrl)

            ctrl.onPeerUnresponsive(peerA, at = 200L)
            testScheduler.runCurrent()
            ctrl.onPeerRecovered(peerA, at = 300L)
            testScheduler.runCurrent()
            ctrl.onPeerUnresponsive(peerA, at = 100L)
            testScheduler.advanceTimeBy(150L + windowMs)
            testScheduler.runCurrent()

            assertEquals(listOf(opened(200L), opened(100L), expired(100L)), events.map { it.normalised() })
        }

    @Test
    fun `an older open after a resumed window opens one`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val token = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)

            ctrl.onPeerUnresponsive(peerA, at = 200L)
            testScheduler.runCurrent()
            val first = ctrl.tryResume(token, at = 250L)
            ctrl.onPeerUnresponsive(peerA, at = 100L)
            testScheduler.runCurrent()
            val second = ctrl.tryResume(token, at = 260L)

            assertAll(
                { assertEquals(ResumeResult.Success, first, "rig: the first window was spent on a resume") },
                { assertEquals(ResumeResult.Success, second, "the next drop has a window of its own") },
            )
        }

    /** A recovery older than the held window is about an earlier episode, and leaves it armed. */
    @Test
    fun `an older recovery leaves the window armed`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val events = collect(ctrl)

            ctrl.onPeerUnresponsive(peerA, at = 200L)
            testScheduler.runCurrent()
            ctrl.onPeerRecovered(peerA, at = 100L)
            testScheduler.advanceTimeBy(250L + windowMs)
            testScheduler.runCurrent()

            assertEquals(listOf(opened(200L), expired(200L)), events.map { it.normalised() })
        }

    /**
     * A detector reports a recovery only after at least one poll past the drop it recovers from, so a
     * recovery at the window's own instant is about the episode before it: a late frame's recovery,
     * then a transport close at the same instant, whose two calls land in the other order.
     */
    @Test
    fun `a recovery at the window's own instant leaves it armed`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val events = collect(ctrl)

            ctrl.onPeerUnresponsive(peerA, at = 100L)
            ctrl.onPeerRecovered(peerA, at = 100L)
            testScheduler.advanceTimeBy(150L + windowMs)
            testScheduler.runCurrent()

            assertEquals(listOf(opened(100L), expired(100L)), events.map { it.normalised() })
        }

    /**
     * An open at a live window's own instant is that episode again: the window is not re-armed or
     * announced again, and keeps its deadline.
     */
    @Test
    fun `an open at a live window's own instant is ignored`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val events = collect(ctrl)

            ctrl.onPeerUnresponsive(peerA, at = 100L)
            testScheduler.runCurrent()
            ctrl.onPeerUnresponsive(peerA, at = 100L)
            testScheduler.advanceTimeBy(150L + windowMs)
            testScheduler.runCurrent()

            assertEquals(listOf(opened(100L), expired(100L)), events.map { it.normalised() })
        }

    /**
     * Once a window is spent, a drop at its instant opens one: a clock that did not move between two
     * drops reports both at the same instant (`JoinerReconnectTest`'s repeated tears, on a fixed
     * clock), so the room can return a second time.
     */
    @Test
    fun `an open at a spent window's own instant opens one`() =
        runTest {
            val ctrl = controller(backgroundScope)
            val token = ProvenResume(peerId = peerA, roomId = sessionId, key = keyA)

            ctrl.onPeerUnresponsive(peerA, at = 100L)
            testScheduler.runCurrent()
            val first = ctrl.tryResume(token, at = 100L)
            ctrl.onPeerUnresponsive(peerA, at = 100L)
            testScheduler.runCurrent()
            val second = ctrl.tryResume(token, at = 100L)

            assertAll(
                { assertEquals(ResumeResult.Success, first, "rig: the window was spent on a resume") },
                { assertEquals(ResumeResult.Success, second, "the second drop has a window of its own") },
            )
        }

    // ── A timer that has run out as its window is dealt with (#2815) ──────────

    /**
     * The older window's timer has run out and is on its way to expire it when a newer drop opens a window. The
     * timer has nothing left to wait for, so cancelling it does not stop it: it must find for itself that the
     * window here is not its own.
     */
    @Test
    fun `a timer that ran out as a newer window opened expires nothing`() =
        runTest {
            val newer = windowMs + 5
            val (ctrl, raced) = racingTheFirstExpiry { onPeerUnresponsive(peerA, at = newer) }
            val events = collect(ctrl)
            ctrl.onPeerUnresponsive(peerA, at = 0L)

            testScheduler.advanceTimeBy(windowMs + 1)
            val afterTheRace = events.map { it.normalised() }
            testScheduler.advanceTimeBy(windowMs + 5)

            assertAll(
                { assertEquals(listOf(1), raced, "rig: the newer window opened after the older timer ran out, before it acted") },
                { assertEquals(listOf(opened(0L), opened(newer)), afterTheRace, "the older timer must not expire the newer window") },
                { assertEquals(listOf(opened(0L), opened(newer), expired(newer)), events.map { it.normalised() }, "which runs its own full length") },
            )
        }

    /** The same race against a recovery: the peer is back, so its window must not expire. */
    @Test
    fun `a timer that ran out as its peer recovered expires nothing`() =
        runTest {
            val (ctrl, raced) = racingTheFirstExpiry { onPeerRecovered(peerA, at = windowMs) }
            val events = collect(ctrl)
            ctrl.onPeerUnresponsive(peerA, at = 0L)

            testScheduler.advanceTimeBy(windowMs * 2)

            assertAll(
                { assertEquals(listOf(1), raced, "rig: the recovery landed after the timer ran out, before it acted") },
                { assertEquals(listOf(opened(0L)), events.map { it.normalised() }) },
            )
        }

    /**
     * A controller, and [race] run once inside the first timer to run out: after its delay ended, and before it
     * takes the controller's lock. The timer reads the clock at that point, so the clock is where it is forced, and
     * an unconfined dispatcher runs [race]'s work there and then. The list gets one entry when [race] has run.
     */
    private fun kotlinx.coroutines.test.TestScope.racingTheFirstExpiry(
        race: DefaultJoinerReconnectController.() -> Unit,
    ): Pair<DefaultJoinerReconnectController, List<Int>> {
        val raced = mutableListOf<Int>()
        lateinit var ctrl: DefaultJoinerReconnectController
        ctrl = DefaultJoinerReconnectController(
            roomId = sessionId,
            reconnectWindowMs = windowMs,
            clock = {
                if (testScheduler.currentTime == windowMs && raced.isEmpty()) {
                    raced += 1
                    ctrl.race()
                }
                testScheduler.currentTime
            },
            scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
        )
        return ctrl to raced
    }

    private fun kotlinx.coroutines.test.TestScope.collect(ctrl: JoinerReconnectController): MutableList<JoinerReconnectEvent> {
        val events = mutableListOf<JoinerReconnectEvent>()
        backgroundScope.launch { ctrl.events.collect { events += it } }
        testScheduler.runCurrent()
        return events
    }

    private fun opened(at: Long) = "opened($at)"

    private fun expired(detectedAt: Long) = "expired($detectedAt)"

    private fun JoinerReconnectEvent.normalised(): String = when (this) {
        is JoinerReconnectEvent.WindowOpened -> opened(detectedAt)
        is JoinerReconnectEvent.WindowExpired -> expired(detectedAt)
        is JoinerReconnectEvent.Resumed -> "resumed"
    }

    // ── Default constant ──────────────────────────────────────────────────────

    @Test
    fun `default reconnect window is 60s`() {
        assertEquals(60_000L, DefaultJoinerReconnectController.DEFAULT_RECONNECT_WINDOW_MS)
    }

    private companion object {
        /** A drop instant the fixture's always-zero clock could never produce. */
        const val DROP_AT = 7_000L

        /** The same, for the expiry echo — distinct from [DROP_AT] so neither can stand in. */
        const val DETECTED_AT = 3_500L
    }
}

