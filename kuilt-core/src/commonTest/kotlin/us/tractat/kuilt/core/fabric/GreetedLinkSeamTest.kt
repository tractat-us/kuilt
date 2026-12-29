package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.count
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.FlushFixture
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// not wire vectors: frames for a far end, whose bytes are vectors in LinkWireVectorsTest

private val PACES = LinkSettings()

@OptIn(CoreInternalApi::class)
private val PLAIN = LinkSettings().without(Paced)

private val ROLES = setOf(TransportRole.Data)

/** One in the app's hand, 256 in the inbox, one that waits to go in, and some that the far end never counts. */
private const val MORE_THAN_AN_INBOX = 300

private suspend fun greetedSeam(conn: Connection, selfId: PeerId, settings: LinkSettings, dispatcher: ContinuationInterceptor): Seam =
    greeted(conn, selfId, dispatcher, ROLES, settings = settings)

/** The whole suite over two greeted ends of one link. */
abstract class GreetedLinkSeamConformance internal constructor(private val host: LinkSettings, private val joiner: LinkSettings) : SeamConformanceSuite() {
    private var ends: Pair<HoldableConnection, HoldableConnection>? = null

    override fun newLoomPair(): Pair<Loom, Loom> {
        val (hostEnd, joinerEnd) = connectionPair().let { (h, j) -> HoldableConnection(h) to HoldableConnection(j) }.also { ends = it }
        return GreetedLoom(PeerId("host"), hostEnd, host) to GreetedLoom(PeerId("joiner"), joinerEnd, joiner)
    }

    override fun blankPeerIdDeclaration(): ObligationDeclaration = ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)

    /** Only a paced link has a limit here: this transport names none of its own. */
    override fun payloadBudgetGap(): String? = if (Paced in host.offers && Paced in joiner.offers) null else super.payloadBudgetGap()

    override fun flushFixture(): FlushFixture {
        val (hostEnd, joinerEnd) = requireNotNull(ends) { "flushFixture is read after the pair is woven" }
        return FlushFixture.Holdable(hostEnd, joinerEnd)
    }

    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath("the greeting: the joiner reads the host's id off the wire before its seam is made")

    override fun midSessionDeathDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    override suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean {
        val (hostEnd, joinerEnd) = ends ?: return false
        hostEnd.close()
        joinerEnd.close()
        return true
    }

    private class GreetedLoom(private val self: PeerId, private val conn: Connection, private val settings: LinkSettings) : Loom {
        override fun capability(): TransportCapability = testCapability(
            availability = FabricAvailability.Available,
            features = LinkFeatures.of { if (it in settings.offers) FeatureSupport.Shared else FeatureSupport.None("switched off") },
        )

        override suspend fun weave(rendezvous: Rendezvous): Seam = greetedSeam(
            conn,
            rendezvous.selfId ?: self,
            settings,
            requireNotNull(currentCoroutineContext()[ContinuationInterceptor]),
        )
    }
}

class BothEndsPacedConformanceTest : GreetedLinkSeamConformance(PACES, PACES)
class OnlyTheHostPacedConformanceTest : GreetedLinkSeamConformance(PACES, PLAIN)
class OnlyTheJoinerPacedConformanceTest : GreetedLinkSeamConformance(PLAIN, PACES)

class GreetedLinkSeamTest {
    /** It was told it would reach Carol, and Bob answered. Neither end gets a seam. */
    @Test
    fun anEndRefusesAnybodyButWhomItWasToldItWouldReach(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (near, far) = connectionPair()
        val answering = async { runCatchingCancellable { greeted(far, PeerId("bob"), dispatcher, ROLES) } }
        val refusal = assertFailsWith<HelloUnexpectedPeerException> { greeted(near, PeerId("ann"), PeerId("carol"), dispatcher, ROLES) }
        val refused = answering.await().exceptionOrNull()
        assertAll(
            { assertEquals(PeerId("carol") to PeerId("bob"), refusal.expected to refusal.received) },
            { assertIs<LinkNotOpenedException>(refused, "it was never let in") },
        )
    }

    @Test
    fun anEndThatReachesWhomItWasToldItWouldHasASeam(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (near, far) = connectionPair()
        val answering = async { greeted(far, PeerId("bob"), dispatcher, ROLES) }
        val seam = greeted(near, PeerId("ann"), PeerId("bob"), dispatcher, ROLES)
        assertEquals(setOf(PeerId("ann"), PeerId("bob")), seam.peers.value)
        answering.await()
    }

    @Test
    fun aSeamSaysWhatItsEndOffers(): TestResult = seams(PACES, PLAIN) { paces, plain ->
        val ungreeted = identified(connectionPair().first, PeerId("a"), PeerId("b"), StandardTestDispatcher(testScheduler))
        assertAll(
            { assertEquals(FeatureSupport.Shared, paces.capability.value.features[Paced], "offered, though the far end did not") },
            { assertIs<FeatureSupport.None>(paces.capability.value.features[Replaceable]) },
            { assertIs<FeatureSupport.None>(plain.capability.value.features[Paced]) },
            { assertEquals(ROLES, paces.capability.value.roles) },
            { assertIs<FeatureSupport.None>(ungreeted.capability.value.features[Paced]) },
        )
        ungreeted.close()
    }

    /** One frame each 8 s, with a limit of 10 s, over a link that shows no room for longer than that. */
    @Test
    fun aSlowReaderIsKept(): TestResult = seams(PACES, PACES) { a, b ->
        var got = 0
        backgroundScope.launch { b.incoming.collect { delay(8.seconds); got++ } }
        // More than the far inbox, the window and the outbox hold together.
        val sent = async { repeat(700) { a.broadcast(ByteArray(16 * 1024)) } }
        advanceTimeBy(1_000.seconds)
        val waited = sent.isActive
        advanceTimeBy(6_000.seconds)
        assertAll(
            { assertTrue(waited, "rig: the sender had to wait") },
            { assertEquals(700, got) },
            { assertEquals(SeamState.Woven, a.state.value) },
        )
    }

    /**
     * The far app takes one frame and stops. Once its inbox is full it is let go, though this end's app reads nothing
     * either, so that this end's read loop is stuck too. The far seam finds out when its own app reads on.
     */
    @Test
    fun aStoppedReaderIsLetGo(): TestResult = seams(PACES, PACES) { a, b ->
        val readsOn = CompletableDeferred<Unit>()
        backgroundScope.launch { b.incoming.collect { readsOn.await() } }
        repeat(MORE_THAN_AN_INBOX) { a.broadcast(ByteArray(1)) }
        runCurrent()
        val before = a.state.value
        advanceTimeBy(5.seconds)
        // Later, so that it is this end whose clock runs out. What arrives buys that clock 3 s.
        repeat(MORE_THAN_AN_INBOX) { b.broadcast(ByteArray(1)) }
        advanceTimeBy(7.seconds)
        val early = a.state.value
        advanceTimeBy(1.seconds + 500.milliseconds)
        val torn = assertIs<SeamState.Torn>(a.state.value)
        readsOn.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(listOf<SeamState>(SeamState.Woven, SeamState.Woven), listOf(before, early)) },
            { assertEquals(LinkLoss.Stalled, torn.loss) },
            { assertEquals(setOf(a.selfId), a.peers.value) },
            { assertIs<SeamState.Torn>(b.state.value, "the far end") },
        )
    }

    /** The same with a send in hand, which fails before the loss is heard of. The reason is the same. */
    @Test
    fun aStoppedReaderIsLetGoWhileAFrameWaits(): TestResult = seams(PACES, PACES) { a, b ->
        backgroundScope.launch { b.incoming.collect { awaitCancellation() } }
        val sender = backgroundScope.launch {
            runCatchingCancellable { while (true) a.broadcast(ByteArray(16 * 1024)) }
        }
        advanceTimeBy(5.seconds)
        val waited = sender.isActive && a.state.value == SeamState.Woven
        advanceTimeBy(6.seconds)
        assertAll(
            { assertTrue(waited, "rig: a frame had to wait") },
            { assertEquals(LinkLoss.Stalled, (a.state.value as? SeamState.Torn)?.loss) },
        )
    }

    /**
     * Bob's stream is cut inside a frame while Ann has a send waiting and frames unread. She reads them all, and then
     * learns that it was no clean close (`docs/tcp-wire.md`, section 5).
     */
    @Test
    fun aCutStreamIsNoCleanCloseThoughASendWaits(): TestResult {
        val cut = IllegalStateException("the stream ended inside a frame")
        return seams(PACES, PACES, cut) { a, b ->
            repeat(MORE_THAN_AN_INBOX) { b.broadcast(ByteArray(1)) }
            val sender = launch { runCatchingCancellable { repeat(700) { a.broadcast(ByteArray(16 * 1024)) } } }
            runCurrent()
            val waited = sender.isActive
            far.close()
            runCurrent()
            val got = a.incoming.count()
            assertAll(
                { assertTrue(waited, "rig: a frame had to wait") },
                { assertEquals(MORE_THAN_AN_INBOX, got) },
                { assertEquals(cut, ((a.state.value as? SeamState.Torn)?.reason as? CloseReason.Error)?.throwable, "${a.state.value}") },
                { assertTrue(sender.isCompleted) },
            )
        }
    }

    /**
     * Bob says his last and leaves while Ann's app is slow. She sends on, not knowing. That costs her none of his
     * frames, and she is not held up, or an app that answers each frame it reads would never get to the end.
     */
    @Test
    fun aSendToAPeerThatLeftCostsNoFrameItSent(): TestResult = seams(PACES, PACES, body = ::sendsAfterItLeft)

    /** The transport refuses each such send, and without a pace nothing else is there to say that it was no loss. */
    @Test
    fun aSendToAPeerThatLeftCostsNoFrameThoughItIsNotPaced(): TestResult = seams(PACES, PLAIN, body = ::sendsAfterItLeft)

    /** Ann's piece is refused before she can know that he left: nothing has told her, and his last is still on its way. */
    @Test
    fun aRefusedPieceCostsNoFrameEither(): TestResult = seams(PACES, PACES) { a, b ->
        repeat(MORE_THAN_AN_INBOX) { b.broadcast(ByteArray(1)) }
        runCurrent()
        wire.refuses = true
        a.broadcast(ByteArray(1))
        runCurrent()
        val before = a.state.value
        b.broadcast(ByteArray(2))
        runCurrent()
        b.close()
        val got = a.incoming.map { it.payloadSize }.toList()
        assertAll(
            { assertEquals(SeamState.Woven, before, "frames are still unread") },
            { assertEquals(List(MORE_THAN_AN_INBOX) { 1 } + 2, got) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), a.state.value) },
        )
    }

    private suspend fun sendsAfterItLeft(scope: TestScope, a: Seam, b: Seam) = with(scope) {
        repeat(MORE_THAN_AN_INBOX) { b.broadcast(ByteArray(1)) }
        runCurrent()
        b.close()
        runCurrent()
        // More than her queue holds, so some wait for room when it ends.
        val sends = launch { repeat(2 * MORE_THAN_AN_INBOX) { a.broadcast(ByteArray(16 * 1024)) } }
        runCurrent()
        val before = a.state.value
        val sent = sends.isCompleted
        val flushed = a.flush(1.seconds)
        val got = a.incoming.count()
        assertAll(
            { assertEquals(SeamState.Woven, before, "frames are still unread") },
            { assertTrue(sent) },
            { assertIs<FlushOutcome.Failed>(flushed, "nothing says that those frames went") },
            { assertEquals(MORE_THAN_AN_INBOX, got) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), a.state.value) },
        )
    }

    /**
     * As above, but her sends go on after the queue has ended. An app that answers each frame it reads may not be told that the seam is
     * closed while there are frames left to read.
     */
    @Test
    fun aSendAfterTheQueueOfAPeerThatLeftHasEndedReturnsToo(): TestResult = seams(PACES, PACES) { a, b ->
        repeat(MORE_THAN_AN_INBOX) { b.broadcast(ByteArray(1)) }
        runCurrent()
        b.close()
        runCurrent()
        a.broadcast(ByteArray(1))
        runCurrent()
        val next = runCatchingCancellable { a.broadcast(ByteArray(1)); a.sendTo(b.selfId, ByteArray(1)) }
        val before = a.state.value
        val got = a.incoming.count()
        assertAll(
            { assertEquals(SeamState.Woven, before, "frames are still unread") },
            { assertEquals(null, next.exceptionOrNull()) },
            { assertEquals(MORE_THAN_AN_INBOX, got) },
        )
    }

    /** Bob leaves while Ann's app reads nothing. Nobody is left to wait for, so her seam does not stay up for ever. */
    @Test
    fun aSeamEndsWhenItsAppStopsReadingAfterThePeerLeft(): TestResult = seams(PACES, PACES, body = ::endsUnread)

    /** Bob does not know of features, so nothing but the end of his stream says that he left. */
    @Test
    fun aSeamThatIsNotPacedEndsSoToo(): TestResult = seams(PACES, PLAIN, body = ::endsUnread)

    private suspend fun endsUnread(scope: TestScope, a: Seam, b: Seam) = with(scope) {
        val readsOn = CompletableDeferred<Unit>()
        val got = async { a.incoming.onEach { readsOn.await() }.count() }
        repeat(MORE_THAN_AN_INBOX) { b.broadcast(ByteArray(1)) }
        runCurrent()
        advanceTimeBy(5.seconds)
        val whileHeStayed = a.state.value
        b.close()
        advanceTimeBy(9.seconds)
        val early = a.state.value
        advanceTimeBy(3.seconds)
        val late = a.state.value
        readsOn.complete(Unit)
        assertAll(
            { assertEquals(listOf<SeamState>(SeamState.Woven, SeamState.Woven), listOf(whileHeStayed, early)) },
            { assertIs<CloseReason.Error>(assertIs<SeamState.Torn>(late).reason, "frames are lost, so it is no clean end") },
            { assertEquals(setOf(a.selfId), a.peers.value) },
        )
        assertTrue(got.await() < MORE_THAN_AN_INBOX, "rig: more frames than the inbox holds")
    }

    /** The limit counts from the last frame that the app took, so an app that is only slow gets them all. */
    @Test
    fun aSlowAppStillGetsEveryFrameOfAPeerThatLeft(): TestResult = seams(PACES, PACES) { a, b ->
        repeat(MORE_THAN_AN_INBOX) { b.broadcast(ByteArray(1)) }
        runCurrent()
        b.close()
        val got = a.incoming.onEach { delay(8.seconds) }.count()
        assertAll(
            { assertEquals(MORE_THAN_AN_INBOX, got) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), a.state.value) },
        )
    }

    /** A polite close could hold the thread that the cut needs. So the cut is first, however the loss is found. */
    @Test
    fun aLostLinkIsCutBeforeItIsClosed(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val stalled = letGo { seam, _ ->
            backgroundScope.launch { runCatchingCancellable { while (true) seam.broadcast(ByteArray(16 * 1024)) } }
            advanceTimeBy(11.seconds)
        }
        val badReport = letGo { _, far -> far.send("13ffffffffffffffff".hexToByteArray()) }
        val badPiece = letGo { _, far -> far.send("14".hexToByteArray()) }
        assertAll(
            { assertEquals("abort" to LinkLoss.Stalled, stalled) },
            { assertEquals("abort", badReport.first) },
            { assertIs<LinkLoss.BrokenRules>(badReport.second) },
            { assertEquals("abort", badPiece.first) },
            { assertIs<LinkLoss.BrokenRules>(badPiece.second) },
        )
    }

    /** How a seam first let its link go when the far end did what [body] says, and why. The far end reads nothing. */
    private suspend fun TestScope.letGo(body: suspend TestScope.(Seam, Connection) -> Unit): Pair<String?, LinkLoss?> {
        val (near, far) = steppedConnectionPair(64 * 1024)
        val wire = Wire(near, cutWith = null)
        val greeted = async { greetedSeam(wire, PeerId("ann"), onTestTime(PACES), StandardTestDispatcher(testScheduler)) }
        listOf("6b75696c0100010003626f62", "110001000001000000").forEach { far.send(it.hexToByteArray()) }
        val seam = greeted.await()
        body(seam, far)
        runCurrent()
        return wire.ends.firstOrNull() to (seam.state.value as? SeamState.Torn)?.loss.also { seam.close() }
    }

    /** A transport that notes how it is let go, and whose stream ends with [cutWith] where that is set. */
    private class Wire(private val delegate: Connection, private val cutWith: Throwable?) : Connection by delegate {
        val ends = mutableListOf<String>()
        var refuses = false

        override suspend fun send(frame: ByteArray) {
            check(!refuses) { "refused" }
            delegate.send(frame)
        }

        override val incoming: Flow<ByteArray> = flow {
            emitAll(delegate.incoming)
            cutWith?.let { throw it }
        }

        override suspend fun close() {
            ends += "close"
            delegate.close()
        }

        override suspend fun abort() {
            ends += "abort"
            delegate.abort()
        }
    }

    private val SeamState.Torn.loss: LinkLoss?
        get() = ((reason as? CloseReason.Error)?.throwable as? PacedLinkException)?.loss

    /**
     * Bob takes Ann's frame and never says so. What he sends her at 8.9 s starts her clock again, so she lets him go 10 s after that. On the
     * machine's clock it would be 0.9 s too soon: her link would not know that any time had passed since its last look at 8 s.
     */
    @OptIn(CoreInternalApi::class)
    @Test
    fun aLinkReadsTheTimeOfItsContext(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (left, right) = steppedConnectionPair(1024 * 1024)
        val silent = object : Connection by right {
            override suspend fun send(frame: ByteArray) {
                if (PacedFrame.decode(frame) !is PacedFrame.Report) right.send(frame)
            }
        }
        val time = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource)
        val opening = async { greeted(left, PeerId("ann"), time, ROLES) }
        val bob = greeted(silent, PeerId("bob"), time, ROLES)
        val ann = opening.await()
        val began = currentTime
        ann.sendTo(bob.selfId, byteArrayOf(1))
        delay(8_900.milliseconds)
        bob.sendTo(ann.selfId, ByteArray(MAX_PIECE_BYTES))
        ann.state.first { it is SeamState.Torn }
        assertEquals(18_900L, currentTime - began)
        bob.close()
    }

    /** Ann's end of the wire, and Bob's. */
    private lateinit var wire: Wire
    private lateinit var far: Connection

    private fun seams(left: LinkSettings, right: LinkSettings, cutWith: Throwable? = null, body: suspend TestScope.(Seam, Seam) -> Unit): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            val (near, b) = steppedConnectionPair(64 * 1024)
            val a = Wire(near, cutWith)
            wire = a
            far = b
            val dispatcher = StandardTestDispatcher(testScheduler)
            val ann = async { greetedSeam(a, PeerId("ann"), onTestTime(left), dispatcher) }
            val bob = async { greetedSeam(b, PeerId("bob"), onTestTime(right), dispatcher) }
            val both = listOf(ann.await(), bob.await())
            body(both[0], both[1])
            both.forEach { it.close() }
        }

    /** [settings] that read the test's clock. On the machine's, a pause of 100 ms on a busy runner makes a report due early. */
    private fun TestScope.onTestTime(settings: LinkSettings): LinkSettings = settings.withTime(testScheduler.timeSource)
}
