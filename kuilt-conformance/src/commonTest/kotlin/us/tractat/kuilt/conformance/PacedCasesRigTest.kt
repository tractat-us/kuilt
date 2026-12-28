package us.tractat.kuilt.conformance

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.fabric.Replaceable
import us.tractat.kuilt.core.fabric.greeted
import us.tractat.kuilt.core.fabric.handshaking
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Proof that each case of [Paced] in [SeamConformanceSuite] fails on a fabric that has the fault it looks for. */
class PacedCasesRigTest {
    @Test
    fun aLinkThatIsPacedPassesThemAll(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val honest = harness(FeatureSupport.Shared) { conn, self -> greeted(conn, self, dispatcher(), emptySet()) }
        honest.runSlowReadersAreKept(this)
        honest.runAStoppedJoinerIsLetGo(this)
        honest.runAStoppedHostIsLetGo(this)
        honest.runFramesCrossOnceInOrderWhoeverHasAFeature(this)
    }

    /** The rule before #4546. A transport frees its room in steps, so one send waits while a slow reader takes many frames. */
    @Test
    fun aClockOnEachSendIsRefused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val clocked = harness(FeatureSupport.Native) { conn, self -> handshaking(ClockOnEachSend(conn), self, dispatcher()) }
        assertRefused("which was slow and had not stopped") { clocked.runSlowReadersAreKept(this) }
    }

    /** Its loom says that the transport paces the link by itself, and nothing does. */
    @Test
    fun aLinkThatOnlyClaimsToBePacedIsRefused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val claims = harness(FeatureSupport.Native) { conn, self -> handshaking(conn, self, dispatcher()) }
        assertRefused("never let go of") { claims.runAStoppedJoinerIsLetGo(this) }
        assertRefused("never let go of") { claims.runAStoppedHostIsLetGo(this) }
    }

    /** The host tags its frames though the joiner never said that it reads the tag. */
    @Test
    fun aFeatureThatOneEndTurnsOnAloneIsRefused(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val alone = harness(FeatureSupport.Shared, FeatureSupport.None("an older build")) { conn, self ->
            handshaking(if (self == HOST) TagsEachFrame(conn) else conn, self, dispatcher())
        }
        assertRefused("joiner) got each frame once, in order") { alone.runFramesCrossOnceInOrderWhoeverHasAFeature(this) }
    }

    private suspend fun assertRefused(expected: String, body: suspend () -> Unit) {
        val failure = assertFailsWith<AssertionError> { body() }
        assertTrue(expected in failure.message.orEmpty(), "red on its own fault: ${failure.message}")
    }

    private suspend fun dispatcher() = requireNotNull(currentCoroutineContext()[ContinuationInterceptor])

    private fun harness(
        host: FeatureSupport,
        joiner: FeatureSupport = host,
        weave: suspend (Connection, PeerId) -> Seam,
    ): SeamConformanceSuite = object : SeamConformanceSuite() {
        override fun newLoomPair(): Pair<Loom, Loom> {
            val (hostEnd, joinerEnd) = steppedConnectionPair(roomBytes = 64 * 1024)
            return RigLoom(host) { weave(hostEnd, HOST) } to RigLoom(joiner) { weave(joinerEnd, PeerId("joiner")) }
        }

        override fun joinerRosterOrigin(): JoinerRosterOrigin = JoinerRosterOrigin.TheJoinPath("the greeting")
    }

    private class RigLoom(private val paced: FeatureSupport, private val weave: suspend () -> Seam) : Loom {
        override fun capability(): TransportCapability = testCapability(
            features = LinkFeatures.of { feature ->
                when (feature) {
                    Paced -> paced
                    Replaceable -> FeatureSupport.None("one link")
                }
            },
        )

        override suspend fun weave(rendezvous: Rendezvous): Seam = weave()
    }

    private class ClockOnEachSend(private val delegate: Connection) : Connection by delegate {
        override suspend fun send(frame: ByteArray) {
            withTimeoutOrNull(10.seconds) { delegate.send(frame) } ?: error("the send took too long")
        }
    }

    private class TagsEachFrame(private val delegate: Connection) : Connection by delegate {
        private var greeted = false

        override suspend fun send(frame: ByteArray) {
            delegate.send(if (greeted) byteArrayOf(0x12) + frame else frame)
            greeted = true
        }
    }

    private companion object {
        val HOST = PeerId("host")
    }
}
