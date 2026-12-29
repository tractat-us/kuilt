package us.tractat.kuilt.nw

import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import java.lang.ref.Reference.reachabilityFence
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Linux-CI-safe wiring tests for the JVM Network.framework bridge — no dylib.
 * Drives one or two [BridgeNwApi] instances over the in-process
 * [FakeNwNativeLib] deliver-through, exercising the callback → staging-channel →
 * SharedFlow path, availability gating, and result-code mapping. The real
 * dylib-backed conformance is the gated Task 4.2 loopback test.
 *
 * A bridge holds its native callbacks' target weakly, so one that a test reads only through its flows can be
 * collected mid-test, and then its events are dropped. Such a test ends with a [reachabilityFence] on it.
 */
class BridgeNwApiTest {

    @Test
    fun availabilityMapsLoadedFlagBothWays() {
        assertAll(
            { assertEquals(FabricAvailability.Available, NwNativeLib.availabilityFor(loaded = true)) },
            { assertTrue(NwNativeLib.availabilityFor(loaded = false) is FabricAvailability.Unavailable) },
        )
    }

    @Test
    fun bridgeAvailabilityDelegatesToPlatformGate() = runTest {
        // On the Linux CI runner load() is null ⇒ Unavailable; on a macOS runner with the dylib it
        // is Available. Either way, the bridge's availability() must equal the platform gate — this
        // asserts the delegation, not a fixed platform value.
        val api = BridgeNwApi(FakeNwNativeLib(), FakeNwNativeLib.HOST, StandardTestDispatcher(testScheduler))
        assertEquals(NwNativeLib.jvmAvailability(), api.availability())
    }

    @Test
    fun bytesReceivedPreservesFifoOrder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib()
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        val joiner = BridgeNwApi(fake, FakeNwNativeLib.JOINER, dispatcher)

        val received = mutableListOf<Int>()
        joiner.bytesReceived.onEach { received += it.bytes.single().toInt() }.launchIn(backgroundScope)
        testScheduler.runCurrent() // let the collector subscribe before we send

        val conn = NwConnectionId("c")
        host.send(conn, byteArrayOf(1))
        host.send(conn, byteArrayOf(2))
        host.send(conn, byteArrayOf(3))
        testScheduler.runCurrent()

        assertEquals(listOf(1, 2, 3), received)
        reachabilityFence(joiner)
    }

    @Test
    fun sendThrowsOnNegativeResult() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib(sendFailsFor = "dead")
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)

        assertFailsWith<NwSendFailedException> {
            host.send(NwConnectionId("dead"), byteArrayOf(9))
        }
    }

    @Test
    fun aSendWaitsForTheCompletionTheDylibReports() = runTest {
        val fake = FakeNwNativeLib().apply { holdSends = true }
        val api = BridgeNwApi(fake, FakeNwNativeLib.HOST, StandardTestDispatcher(testScheduler))
        val taken = async { outcomeOf { api.send(NwConnectionId("c"), byteArrayOf(1)) } }
        val refused = async { outcomeOf { api.send(NwConnectionId("c"), byteArrayOf(2)) } }
        testScheduler.runCurrent()
        val endedBeforeTheReport = listOf(taken, refused).count { it.isCompleted }
        val (first, second) = fake.heldSends

        fake.completeSend(FakeNwNativeLib.HOST, first, 0)
        testScheduler.runCurrent()
        val secondStillWaits = refused.isActive
        fake.completeSend(FakeNwNativeLib.HOST, second, -1)
        fake.completeSend(FakeNwNativeLib.HOST, first, -1) // late and wrong: the first is already decided

        assertAll(
            { assertEquals(0, endedBeforeTheReport, "neither send may end before the dylib reports it") },
            { assertTrue(secondStillWaits, "one send's report must not end another") },
        )
        assertEquals(listOf(null, "NwSendFailedException"), listOf(taken.await(), refused.await()))
        assertEquals(0, api.sendsInFlightForTest())
    }

    @Test
    fun aCancelledSendIsForgottenAndItsLateReportIsIgnored() = runTest {
        val fake = FakeNwNativeLib().apply { holdSends = true }
        val api = BridgeNwApi(fake, FakeNwNativeLib.HOST, StandardTestDispatcher(testScheduler))
        val sending = launch { api.send(NwConnectionId("c"), byteArrayOf(1)) }
        testScheduler.runCurrent()
        val waiting = api.sendsInFlightForTest()

        sending.cancelAndJoin()
        val leftBehind = api.sendsInFlightForTest()
        fake.completeSend(FakeNwNativeLib.HOST, fake.heldSends.single(), 0)

        assertAll(
            { assertEquals(1, waiting, "rig: a send was waiting") },
            { assertEquals(0, leftBehind, "a cancelled send must leave nothing behind") },
        )
    }

    @Test
    fun closeFailsEverySendStillWaiting() = runTest {
        val fake = FakeNwNativeLib().apply { holdSends = true }
        val api = BridgeNwApi(fake, FakeNwNativeLib.HOST, StandardTestDispatcher(testScheduler))
        val sending = List(3) { async { outcomeOf { api.send(NwConnectionId("c"), byteArrayOf(1)) } } }
        testScheduler.runCurrent()
        val waiting = api.sendsInFlightForTest()

        api.close()

        // The destroy ends every callback, so no report comes for these.
        assertEquals(List(3) { "NwSendFailedException" }, sending.awaitAll())
        assertAll(
            { assertEquals(3, waiting, "rig: the sends were waiting") },
            { assertEquals(1, fake.destroyCount, "a send that waits must not put the destroy off") },
            { assertEquals(0, api.sendsInFlightForTest()) },
        )
    }

    /** What [op] threw, or `null`. */
    private suspend fun outcomeOf(op: suspend () -> Unit): String? =
        try {
            op()
            null
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            failure::class.simpleName
        }

    /** Every call here hops through `withContext`, which refuses a caller already cancelled (#4378). */
    @Test
    fun aSeamClosedByACancelledCallerStillStopsBothRoles() = runTest {
        val stops = mutableListOf<String>()
        val watched = object : NwNativeLib by FakeNwNativeLib() {
            override fun nw_stop_listening(handle: Pointer?): Int = 0.also { stops += "listening" }
            override fun nw_stop_browsing(handle: Pointer?): Int = 0.also { stops += "browsing" }
        }
        val api = BridgeNwApi(watched, FakeNwNativeLib.HOST, StandardTestDispatcher(testScheduler))
        // Safe (#4423): built from runTest's context, on its test dispatcher, so it keeps the TestScope's handler and runs only inside this test.
        val seam = NwSeam(PeerId("us"), api, CoroutineScope(coroutineContext + SupervisorJob()), Random(0))
        var cancelledBeforeClosing = false

        launch {
            coroutineContext.job.cancel()
            cancelledBeforeClosing = !coroutineContext.job.isActive
            seam.close()
        }.join()
        testScheduler.runCurrent()
        val tornDown = seam.tornDown.isCompleted
        api.close()

        assertAll(
            { assertTrue(cancelledBeforeClosing, "rig: the closer was already cancelled") },
            { assertTrue(tornDown, "rig: the seam said it was done with the bridge") },
            { assertEquals(listOf("listening", "browsing"), stops) },
        )
    }

    @Test
    fun closeIsIdempotentAndDisposesRuntimeExactlyOnce() = runTest {
        val fake = FakeNwNativeLib()
        val api = BridgeNwApi(fake, FakeNwNativeLib.HOST, StandardTestDispatcher(testScheduler))

        api.close()
        api.close()

        // Two close()s (and, on a real host, a later Cleaner run) must dispose the native handle at
        // most once — a second nw_runtime_destroy on the same pointer is a use-after-free.
        assertEquals(1, fake.destroyCount)
    }

    @Test
    fun aDialWaitsUntilItsConnectionHasOpenedOrFailed() = runTest {
        val dials = DialsByHand()
        val bridge = BridgeNwApi(dials, FakeNwNativeLib.JOINER, StandardTestDispatcher(testScheduler))
        val endpoint = NwEndpoint(FakeNwNativeLib.ENDPOINT_ID, FakeNwNativeLib.SERVICE_NAME)
        val opens = async { runCatchingCancellable { bridge.connect(endpoint) } }
        val fails = async { runCatchingCancellable { bridge.connect(endpoint) } }
        val givenUp = async { withTimeoutOrNull(10.seconds) { bridge.connect(endpoint) } }
        testScheduler.runCurrent()
        val waiting = listOf(opens, fails, givenUp).map { it.isActive }

        dials.fake.fireViability(FakeNwNativeLib.JOINER, "nw-1", viable = true)
        dials.fake.fireClosedState(FakeNwNativeLib.JOINER, "nw-2")
        testScheduler.advanceUntilIdle()
        dials.nothingToDial = true
        val refused = runCatchingCancellable { bridge.connect(endpoint) }

        assertAll(
            { assertEquals(listOf(true, true, true), waiting, "each waits while nothing is known") },
            { assertEquals(Result.success(Unit), opens.getCompleted(), "the first opened") },
            { assertTrue(fails.getCompleted().exceptionOrNull() is NwConnectFailedException, "the second failed: ${fails.getCompleted()}") },
            { assertEquals(null, givenUp.getCompleted(), "the third was given up") },
            { assertEquals(listOf("nw-3"), dials.hungUp, "which hangs it up, and no other") },
            { assertTrue(refused.exceptionOrNull() is NwConnectFailedException, "nothing was dialled: $refused") },
        )
        reachabilityFence(bridge)
    }

    /** Numbers each dial as the dylib does, and leaves it to the test to say what became of it. */
    private class DialsByHand(val fake: FakeNwNativeLib = FakeNwNativeLib()) : NwNativeLib by fake {
        var nothingToDial = false
        val hungUp = mutableListOf<String>()
        private var dials = 0

        override fun nw_connect(handle: Pointer?, endpointId: String): Int = if (nothingToDial) -1 else ++dials

        override fun nw_disconnect(handle: Pointer?, connectionId: String): Int {
            hungUp += connectionId
            return 0
        }
    }

    @Test
    fun browseAndConnectOpenBothEnds() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib()
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        val joiner = BridgeNwApi(fake, FakeNwNativeLib.JOINER, dispatcher)

        val endpoints = mutableListOf<NwEndpoint>()
        val hostOpened = mutableListOf<NwConnectionOpened>()
        val joinerOpened = mutableListOf<NwConnectionOpened>()
        joiner.endpointFound.onEach { endpoints += it }.launchIn(backgroundScope)
        host.connectionOpened.onEach { hostOpened += it }.launchIn(backgroundScope)
        joiner.connectionOpened.onEach { joinerOpened += it }.launchIn(backgroundScope)
        testScheduler.runCurrent()

        joiner.startBrowsing("_kuilt._tcp")
        testScheduler.runCurrent()
        joiner.connect(NwEndpoint(FakeNwNativeLib.ENDPOINT_ID, FakeNwNativeLib.SERVICE_NAME))
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(listOf(NwEndpoint(FakeNwNativeLib.ENDPOINT_ID, FakeNwNativeLib.SERVICE_NAME)), endpoints) },
            // Joiner carries the dialled endpoint…
            {
                assertEquals(
                    listOf(
                        NwConnectionOpened(
                            NwConnectionId(FakeNwNativeLib.JOINER_CONN),
                            NwEndpoint(FakeNwNativeLib.ENDPOINT_ID, FakeNwNativeLib.SERVICE_NAME),
                        ),
                    ),
                    joinerOpened,
                )
            },
            // …the host's accept is inbound: null endpoint (empty strings ⇒ null).
            {
                assertEquals(
                    listOf(NwConnectionOpened(NwConnectionId(FakeNwNativeLib.HOST_CONN), null)),
                    hostOpened,
                )
            },
        )
        reachabilityFence(host)
    }

    @Test
    fun disconnectClosesBothEndsWithGracefulReason() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib()
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        val joiner = BridgeNwApi(fake, FakeNwNativeLib.JOINER, dispatcher)

        val hostClosed = mutableListOf<NwConnectionClosed>()
        val joinerClosed = mutableListOf<NwConnectionClosed>()
        host.connectionClosed.onEach { hostClosed += it }.launchIn(backgroundScope)
        joiner.connectionClosed.onEach { joinerClosed += it }.launchIn(backgroundScope)
        testScheduler.runCurrent()

        joiner.disconnect(NwConnectionId(FakeNwNativeLib.JOINER_CONN))
        testScheduler.runCurrent()

        assertAll(
            // Empty native reason maps back to null (graceful).
            { assertEquals(listOf(NwConnectionClosed(NwConnectionId(FakeNwNativeLib.HOST_CONN), null)), hostClosed) },
            { assertEquals(listOf(NwConnectionClosed(NwConnectionId(FakeNwNativeLib.JOINER_CONN), null)), joinerClosed) },
        )
        reachabilityFence(host)
    }

    @Test
    fun connectionStatesTracksLatestAndLatchesClosedOnClose() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib()
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        testScheduler.runCurrent()

        val id = NwConnectionId(FakeNwNativeLib.HOST_CONN)

        fake.fireViability(FakeNwNativeLib.HOST, FakeNwNativeLib.HOST_CONN, viable = false)
        testScheduler.runCurrent()
        val afterLoss = host.connectionStates.value[id]

        fake.fireViability(FakeNwNativeLib.HOST, FakeNwNativeLib.HOST_CONN, viable = true)
        testScheduler.runCurrent()
        val afterRecovery = host.connectionStates.value[id]

        // A close latches Closed (supersedes the live value — mirrors RealNwApi).
        host.disconnect(id)
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(NwConnState.PathLost, afterLoss, "path-loss tracked as the latest value") },
            { assertEquals(NwConnState.Viable, afterRecovery, "recovery replaces the loss (latest wins)") },
            { assertEquals(NwConnState.Closed(null), host.connectionStates.value[id], "close latches Closed(null)") },
        )
    }

    @Test
    fun connectionStatesRetainsLatestUnderRapidFlaps() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib()
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        testScheduler.runCurrent()

        val id = NwConnectionId(FakeNwNativeLib.HOST_CONN)
        // A rapid Viable→PathLost: intermediate transitions may coalesce, but the LATEST (PathLost) must
        // survive — the drop-tolerance guarantee of #1509.
        fake.fireViability(FakeNwNativeLib.HOST, FakeNwNativeLib.HOST_CONN, viable = true)
        fake.fireViability(FakeNwNativeLib.HOST, FakeNwNativeLib.HOST_CONN, viable = false)
        testScheduler.runCurrent()

        assertEquals(NwConnState.PathLost, host.connectionStates.value[id], "latest (PathLost) retained after a rapid Viable→PathLost")
    }

    @Test
    fun closeLatchesConnectionStatesClosedBypassingEventStaging() = runTest {
        // #1522/#1539: the drop-tolerant native connectionClosedState callback latches a Closed STATE entry
        // directly (a monotone map add), bypassing the DROP_OLDEST close-EVENT staging that can drop the
        // event. So a close is reflected in connectionStates whether or not the EVENT survives — the
        // JVM-side fix for the event-drop zombie. Empty native reason ⇒ Closed(null) (graceful).
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib()
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        testScheduler.runCurrent()

        val hostId = NwConnectionId(FakeNwNativeLib.HOST_CONN)
        host.disconnect(hostId)
        testScheduler.runCurrent()

        assertEquals(NwConnState.Closed(null), host.connectionStates.value[hostId], "the close latches Closed(null) STATE (empty native reason ⇒ graceful)")
    }

    @Test
    fun connectionStatesClosedSourcedFromNativeStateSurvivesDroppedCloseEvent() = runTest {
        // #1539 Stage 1 — the whole point: the bridge's Closed STATE is sourced from the authoritative
        // drop-tolerant native `connectionClosedState` callback, NOT the lossy per-event `connectionClosed`
        // stream. Drop the close EVENT (buffer-pressure model) and the close must STILL be reflected in
        // connectionStates as Closed — the zombie backstop that a native-signal source guarantees.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib(dropCloseEvents = true)
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        testScheduler.runCurrent()

        val hostId = NwConnectionId(FakeNwNativeLib.HOST_CONN)
        val closedEvents = mutableListOf<NwConnectionClosed>()
        host.connectionClosed.onEach { closedEvents += it }.launchIn(backgroundScope)
        testScheduler.runCurrent()

        host.disconnect(hostId)
        testScheduler.runCurrent()

        assertAll(
            { assertTrue(closedEvents.isEmpty(), "the lossy close EVENT was dropped") },
            {
                assertEquals(
                    NwConnState.Closed(null),
                    host.connectionStates.value[hostId],
                    "connectionStates recovers the Closed marker from the native signal despite the dropped event",
                )
            },
        )
    }

    @Test
    fun closedNativeStateSupersedesViabilityEntry() = runTest {
        // #1539: the close latch is driven off the drop-tolerant native closedState callback, so a dropped
        // close EVENT can't leave a stale live viability entry — the entry becomes Closed, not absent.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib(dropCloseEvents = true)
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        testScheduler.runCurrent()

        val id = NwConnectionId(FakeNwNativeLib.HOST_CONN)
        fake.fireViability(FakeNwNativeLib.HOST, FakeNwNativeLib.HOST_CONN, viable = true)
        testScheduler.runCurrent()
        val beforeClose = host.connectionStates.value[id]

        host.disconnect(id)
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(NwConnState.Viable, beforeClose, "viability tracked while live") },
            { assertEquals(NwConnState.Closed(null), host.connectionStates.value[id], "close supersedes the live entry with Closed via the native state signal") },
        )
    }

    @Test
    fun closedIsDominant_aLateViabilitySetDoesNotRevertAClosedConnection() = runTest {
        // #1539 dominance/latch (RED before the setViabilityFromCallback Closed-guard). A viability callback
        // that fires AFTER the connectionClosedState callback (a late `ready`/`waiting` racing its own close
        // from a different K/N thread) must NOT overwrite the Closed marker. Without the in-lambda `is Closed`
        // guard, the late Viable would resurrect a torn connection as live.
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib()
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        testScheduler.runCurrent()

        val id = NwConnectionId(FakeNwNativeLib.HOST_CONN)
        host.disconnect(id) // fires connectionClosedState → Closed(null)
        testScheduler.runCurrent()

        // A late viability Set for the already-closed id.
        fake.fireViability(FakeNwNativeLib.HOST, FakeNwNativeLib.HOST_CONN, viable = true)
        testScheduler.runCurrent()

        assertEquals(
            NwConnState.Closed(null),
            host.connectionStates.value[id],
            "a late Viable must NOT revert a Closed connection (terminal-closed-wins-over-late-viability)",
        )
    }

    @Test
    fun deliversAfterGcChurn() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val fake = FakeNwNativeLib()
        val host = BridgeNwApi(fake, FakeNwNativeLib.HOST, dispatcher)
        val joiner = BridgeNwApi(fake, FakeNwNativeLib.JOINER, dispatcher)

        val received = mutableListOf<Int>()
        joiner.bytesReceived.onEach { received += it.bytes.single().toInt() }.launchIn(backgroundScope)
        testScheduler.runCurrent()

        // NB: with FakeNwNativeLib there are no JNA trampolines (the fake stores the Kotlin Callback
        // objects directly), so this asserts delivery-through survives a GC, not SIGSEGV-safety of a
        // real trampoline — that can only be proven by the gated real-dylib loopback test (Task 4.2).
        @Suppress("ExplicitGarbageCollectionCall")
        System.gc()

        host.send(NwConnectionId("c"), byteArrayOf(42))
        testScheduler.runCurrent()

        assertEquals(listOf(42), received)
        reachabilityFence(joiner)
    }
}
