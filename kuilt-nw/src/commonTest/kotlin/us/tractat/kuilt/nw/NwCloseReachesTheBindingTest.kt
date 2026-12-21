package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A closed seam leaves its device neither listening nor browsing, whoever is cancelled (#4378) and whatever
 * start is in progress (#4374).
 *
 * [FakeNwApi] never suspends in these calls, so [HeldApi] does, where a test asks it to.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NwCloseReachesTheBindingTest {

    /** The bridge's calls suspend, so a cancelled closer used to get no further than the call it was in. */
    @Test
    fun aCloseWhoseCallerIsCancelledStillHangsUpAndStopsBothRoles() =
        withRig(peers = 2) { rig ->
            val session = async { rig.join("lobby") }
            rig.peersJoin(this)
            val seam = session.await()
            testScheduler.runCurrent() // the second peer
            val gate = CompletableDeferred<Unit>()
            rig.api.onDisconnect = { gate.await() }
            val peersBefore = seam.peers.value.size
            val rolesBefore = rig.api.running.toSet()
            rig.api.calls.clear()

            val closer = launch { seam.close() }
            testScheduler.runCurrent()
            val heldInTheFirstHangUp = rig.api.calls.toList()
            closer.cancel()
            testScheduler.runCurrent()
            val tornDownWhileHeld = seam.tornDown.isCompleted
            gate.complete(Unit)
            testScheduler.runCurrent()

            assertAll(
                { assertEquals(3, peersBefore, "rig: two peers were connected") },
                { assertEquals(setOf(LISTENING, BROWSING), rolesBefore, "rig: both roles were running") },
                { assertEquals(listOf("disconnect"), heldInTheFirstHangUp, "rig: the closer was cancelled inside the first hang-up") },
                { assertTrue(closer.isCancelled, "rig: the closer was cancelled") },
                { assertFalse(tornDownWhileHeld, "the binding is not let go while a call on it is in progress") },
                { assertEquals(2, rig.api.calls.count { it == "disconnect" }, "every link must be hung up") },
                { assertEquals(emptySet(), rig.api.running, "both roles must be stopped") },
                { assertTrue(seam.tornDown.isCompleted, "and then the binding is let go") },
            )
        }

    /** `RealNwApi` cannot be cut short in a start, so the close has to wait for one before it stops the role. */
    @Test
    fun aListenerRetryInProgressAtCloseLeavesNothingListening() =
        withRig(peers = 1) { rig ->
            val session = async { rig.join("lobby") }
            rig.peersJoin(this)
            val seam = session.await()
            val gate = CompletableDeferred<Unit>()
            rig.api.beforeListen = { withContext(NonCancellable) { gate.await() } }
            rig.fake.emitListenerFailed(domain = NW_ERROR_DOMAIN_DNS, code = -65569)
            testScheduler.advanceTimeBy(NwLoom.INITIAL_LISTEN_BACKOFF.inWholeMilliseconds + 1)
            testScheduler.runCurrent()
            val startsBeforeClose = rig.api.calls.count { it == "startListening" }
            var runningAtTornDown: Set<String>? = null
            seam.tornDown.invokeOnCompletion { runningAtTornDown = rig.api.running.toSet() }

            val closer = launch { seam.close() }
            testScheduler.runCurrent()
            rig.api.beforeListen = {}
            val nextWeave = async { rig.join("next") }
            testScheduler.runCurrent()
            val startsWhileHeld = rig.api.calls.count { it == "startListening" }
            gate.complete(Unit)
            testScheduler.runCurrent()
            nextWeave.await()
            val runningInTheNext = rig.api.running.toSet()

            assertAll(
                { assertEquals(2, startsBeforeClose, "rig: a second listen was in progress when the seam closed") },
                { assertTrue(closer.isCompleted, "the close finishes once the start has") },
                { assertEquals(emptySet(), runningAtTornDown, "the retry must not outlive the session") },
                { assertEquals(startsBeforeClose, startsWhileHeld, "the next session must not start before the stops") },
                { assertEquals(setOf(LISTENING, BROWSING), runningInTheNext, "and nothing stops the next session") },
            )
        }

    /** A repeat of the rendezvous can be given the seam, and close it, while the first caller is still starting it. */
    @Test
    fun aSeamClosedBeforeItsFirstCallerBrowsesNeverBrowses() =
        withRig(peers = 1) { rig ->
            val gate = CompletableDeferred<Unit>()
            rig.api.afterListen = { gate.await() }
            val first = async { failureOf { rig.join("lobby") } }
            testScheduler.runCurrent()
            val second = async { rig.join("lobby") }
            rig.peersJoin(this)
            val seam = second.await()
            val callsBeforeClose = rig.api.calls.toList()

            seam.close()
            gate.complete(Unit)
            testScheduler.runCurrent()
            val told = first.await()

            assertAll(
                { assertEquals(listOf("startListening"), callsBeforeClose, "rig: the first caller had not browsed yet") },
                { assertEquals(emptySet(), rig.api.running, "nothing may start once the seam has closed") },
                { assertFalse("startBrowsing" in rig.api.calls, "the browse must not start at all: ${rig.api.calls}") },
                { assertTrue(told is NwUnreachableException, "the first caller is told: $told") },
            )
        }

    private suspend fun failureOf(weave: suspend () -> Unit): Throwable? =
        try {
            weave()
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            failure
        }

    /**
     * Runs [test] and closes every seam it wove whatever it does. A seam left open re-arms its timers on the test
     * clock for ever, and then a failed assertion reads as a test that never ends.
     */
    private fun withRig(peers: Int, test: suspend TestScope.(Rig) -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = Rig(peers)
            try {
                test(rig)
            } finally {
                withContext(NonCancellable) { rig.woven.forEach { it.close() } }
            }
        }

    /** Our device and [peers] others on one radio. */
    private class Rig(peers: Int) {
        private val radio = FakeNwRadio()
        val fake = FakeNwApi(radio, deviceId = "us", serviceName = "us")
        val api = HeldApi(fake)
        private val loom = NwLoom(api, SERVICE_TYPE, selfId = PeerId("us"), random = Random(0))
        private val others = List(peers) {
            NwLoom(FakeNwApi(radio, "peer-$it", "peer-$it"), SERVICE_TYPE, selfId = PeerId("peer-$it"), random = Random(it + 1))
        }

        val woven = mutableListOf<Seam>()

        suspend fun join(session: String): NwSeam =
            (loom.join(InMemoryTag(session, peerKey = "us")) as NwSeam).also { woven += it }

        suspend fun peersJoin(scope: CoroutineScope) {
            others.map { scope.async { woven += it.join(InMemoryTag("lobby", peerKey = "peer")) } }.awaitAll()
        }
    }

    /** [api] with calls a test can hold. [calls] has each as it begins; [running] is what they have left running. */
    private class HeldApi(private val api: FakeNwApi) : NwApi by api {
        var beforeListen: suspend () -> Unit = {}
        var afterListen: suspend () -> Unit = {}
        var onDisconnect: suspend () -> Unit = {}
        val calls = mutableListOf<String>()
        val running = mutableSetOf<String>()

        override suspend fun startListening(serviceName: String, serviceType: String) {
            calls += "startListening"
            beforeListen()
            running += LISTENING
            api.startListening(serviceName, serviceType)
            afterListen()
        }

        override suspend fun stopListening() {
            calls += "stopListening"
            running -= LISTENING
            api.stopListening()
        }

        override suspend fun startBrowsing(serviceType: String) {
            calls += "startBrowsing"
            running += BROWSING
            api.startBrowsing(serviceType)
        }

        override suspend fun stopBrowsing() {
            calls += "stopBrowsing"
            running -= BROWSING
            api.stopBrowsing()
        }

        override suspend fun disconnect(connectionId: NwConnectionId) {
            calls += "disconnect"
            onDisconnect()
            api.disconnect(connectionId)
        }
    }

    private companion object {
        const val LISTENING = "listening"
        const val BROWSING = "browsing"
        const val SERVICE_TYPE = "_kuilt._tcp"
    }
}
