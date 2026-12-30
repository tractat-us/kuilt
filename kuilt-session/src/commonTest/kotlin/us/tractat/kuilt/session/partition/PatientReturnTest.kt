@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.session.partition

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.asksOnlyThisDevice
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.FailureReason
import us.tractat.kuilt.session.RoomLock
import us.tractat.kuilt.session.SendOnlySeam
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.testCapabilityFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** When a joiner's return ends, by the machine alone (#3620). `SlowLinkAdmissionTest` has the same over a whole room and a slow link. */
class PatientReturnTest {
    private val nothing: suspend () -> FlushOutcome = { FlushOutcome.Drained }
    private val never: suspend () -> FlushOutcome = { awaitCancellation() }

    @Test
    fun aSilentHostIsLostAfterTheWindow() = rig(arrived = { 7 }, flush = nothing) { assertEquals(60.seconds, lostAfter()) }

    /** Its app has our Hello and does not read it. The Hello is not on this device any more, so nothing holds the time. */
    @Test
    fun aHelloThatAFarAppHasStillToReadHoldsNothing() =
        rig(arrived = { 7 }, flush = { if (asksOnlyThisDevice()) FlushOutcome.Unsupported else awaitCancellation() }) { assertEquals(60.seconds, lostAfter()) }

    /** Its flush never returns either, and that alone holds nothing. */
    @Test
    fun soItIsOnASeamThatCannotTellWhatArrives() = rig(arrived = { null }, flush = never) { assertEquals(60.seconds, lostAfter()) }

    /** Nothing comes and nothing goes. */
    @Test
    fun aHelloStuckOnThisDeviceIsSaidOnceAndEndsAfterTenMinutes() = rig(arrived = { 7 }, flush = never) {
        val after = lostAfter()
        assertAll(
            { assertEquals(600.seconds, after) },
            { assertEquals(1, hellos, "a second one would only stand behind the first") },
        )
    }

    /** The Hello is stuck on the first link, which tears after 7 s. The host says nothing on the next one. */
    @Test
    fun aHelloStuckOnALinkThatTearsHoldsTheTimeOnlyUntilThen(): TestResult {
        lateinit var link: Rig
        var flushes = 0
        return rig(arrived = { 7 }, flush = { if (++flushes <= 2) link.state.first { it is SeamState.Torn }; FlushOutcome.Drained }) {
            link = this
            tearsEvery(7.seconds, times = 1)
            val after = checkNotNull(lostAfter())
            assertTrue(after in 62.seconds..70.seconds, "$after")
        }
    }

    /** Each link lasts 7 s and counts from 0. */
    @Test
    fun aFlappingLinkEndsAfterTenMinutes() = rig(arrived = { (it % 7_000) * 10 }, flush = nothing) {
        tearsEvery(7.seconds)
        assertEquals(600.seconds, lostAfter())
    }

    /** The app's policy fails, say, and another channel brings 5 KB/s. The host answers at once, so it isn't the link that is slow. */
    @Test
    fun aHostThatRefusesOnABusyLinkIsLostAfterTheWindow() = rig(arrived = { it * 5 }, flush = nothing, send = { refuse() }) {
        val after = lostAfter()
        assertAll(
            { assertEquals(60.seconds, after) },
            { assertIs<FailureReason.Refused>(failure) },
            { assertEquals(emptyList(), moved) },
        )
    }

    /** The first refusal comes after 100 s, behind a large frame, and the window has moved until then. */
    @Test
    fun afterARefusalTheTimeAnnouncedLastStands() =
        rig(arrived = { it * 5 }, flush = nothing, send = { refuse(after = if (hellos == 1) 100.seconds else 100.milliseconds) }) {
            val after = checkNotNull(lostAfter())
            assertAll(
                { assertTrue(after in 155.seconds..160.seconds, "$after") },
                { assertEquals(moved.last(), began + after, "when it ended, and what it had announced: $moved") },
            )
        }

    /** Bytes come for 100 s, and then no more. */
    @Test
    fun theTimeAnnouncedLastIsWhenItEndsAndNoneGoesBack() = rig(arrived = { minOf(it, 100_000) * 10 }, flush = nothing) {
        val after = checkNotNull(lostAfter())
        assertAll(
            { assertTrue(moved.size > 10, "$moved") },
            { assertEquals(moved.sorted(), moved) },
            { assertEquals(moved.last(), began + after) },
        )
    }

    @Test
    fun withoutAWindowTheHostIsLostAtOnce() = lostAtOnce(Duration.ZERO)

    @Test
    fun soItIsWithANegativeOne() = lostAtOnce((-1).seconds)

    private fun lostAtOnce(window: Duration) = rig(arrived = { it * 10 }, flush = nothing, config = HeartbeatConfig(reconnectWindow = window)) {
        val after = lostAfter()
        assertAll(
            { assertEquals(Duration.ZERO, after) },
            { assertIs<FailureReason.WindowExpired>(failure) },
            { assertEquals(0, weaves) },
            { assertNull(escaped) },
        )
    }

    /** No attempt has any time, so none gets as far as its Hello. */
    @Test
    fun withoutTimeForAnAttemptTheHostIsLostAfterTheWindow() = lostWithoutAHello(Duration.ZERO)

    @Test
    fun soItIsWithLessThanNone() = lostWithoutAHello((-1).seconds)

    private fun lostWithoutAHello(attempt: Duration) = rig(arrived = { 7 }, flush = nothing, config = HeartbeatConfig(resumeTimeout = attempt)) {
        val after = lostAfter()
        assertAll(
            { assertEquals(60.seconds, after) },
            { assertEquals(0, hellos) },
            { assertNull(escaped) },
        )
    }

    private fun rig(
        arrived: (Long) -> Long?,
        flush: suspend () -> FlushOutcome,
        send: suspend Rig.() -> Unit = {},
        config: HeartbeatConfig = HeartbeatConfig(),
        body: suspend Rig.() -> Unit,
    ) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { Rig(this, arrived, flush, send, config).body() }

    /** The room and the seam of one joiner whose link has just torn. [arrivedAt] says what has come from the host, by the time in ms. */
    private class Rig(
        val test: TestScope,
        private val arrivedAt: (Long) -> Long?,
        private val flushing: suspend () -> FlushOutcome,
        private val sending: suspend Rig.() -> Unit,
        config: HeartbeatConfig,
    ) : JoinerResumeHost, Seam {
        override val state = MutableStateFlow<SeamState>(SeamState.Torn(CloseReason.Normal))
        var hellos = 0
        var weaves = 0
        val moved = mutableListOf<Instant>()
        var escaped: Throwable? = null
        var failure: FailureReason? = null
        val began = now()
        private var lostAt: Instant? = null
        private var claimed = false
        private val own = SendOnlySeam(this)
        private val machine: JoinerResumeMachine = JoinerResumeMachine(
            seam = own,
            scope = CoroutineScope(
                test.backgroundScope.coroutineContext + Job(test.backgroundScope.coroutineContext.job) + CoroutineExceptionHandler { _, e -> escaped = e },
            ),
            clock = ::now,
            heartbeatConfig = config,
            reweave = {
                weaves++
                state.value = SeamState.Woven
                own
            },
            lock = RoomLock(),
            host = this,
        )

        private fun now() = Instant.fromEpochMilliseconds(test.currentTime)

        suspend fun lostAfter(): Duration? {
            machine.attemptReconnect(began)
            delay(1_000.seconds)
            return lostAt?.let { it - began }
        }

        fun refuse(after: Duration = 100.milliseconds) {
            test.backgroundScope.launch {
                delay(after)
                machine.rejectFlight("not yet", RejectCode.Unknown("odd"))
            }
        }

        fun tearsEvery(period: Duration, times: Int = Int.MAX_VALUE) {
            test.backgroundScope.launch {
                repeat(times) {
                    delay(period)
                    state.value = SeamState.Torn(CloseReason.Normal)
                }
            }
        }

        // JoinerResumeHost
        override fun hostPeer() = PeerId("host")
        override fun isTerminal() = claimed
        override fun isClosed() = false
        override fun silenceHostDetector(hostId: PeerId) = Unit
        override fun restoreHostDetector(hostId: PeerId) = Unit
        override suspend fun <T> readingHealedStream(attempt: suspend () -> T): T = attempt()
        override fun onReconnectStarted(hostId: PeerId, at: Instant, windowDeadline: Instant) = Unit
        override fun prepareReHello(): ByteArray = byteArrayOf(1)
        override fun forgetLatestHello() = Unit
        override fun roomId() = "room-1"
        override fun claimHostLost() = !claimed.also { claimed = true }

        override fun onWindowMoved(hostId: PeerId, windowDeadline: Instant) {
            if (windowDeadline != moved.lastOrNull()) moved += windowDeadline
        }

        override suspend fun onReconnectFailed(at: Instant, reason: FailureReason) {
            lostAt = now()
            failure = reason
        }

        // Seam
        override val selfId = PeerId("joiner")
        override val capability: StateFlow<TransportCapability> = testCapabilityFlow()
        override val peers: StateFlow<Roster> = MutableStateFlow(Roster(selfId, setOf(PeerId("host"))))
        override val incoming: Flow<Swatch> = emptyFlow()
        override suspend fun broadcast(payload: ByteArray) = Unit
        override suspend fun close(reason: CloseReason) = Unit
        override fun arrivedFrom(peer: PeerId): Long? = arrivedAt(test.currentTime)
        override suspend fun flush(timeout: Duration): FlushOutcome = flushing()

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            hellos++
            sending()
        }
    }
}
