package us.tractat.kuilt.conformance

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import us.tractat.kuilt.core.SeamTorn

/**
 * What a [Seam] owes its caller when it wraps another one and no [us.tractat.kuilt.core.Loom] weaves it (#2439).
 *
 * [SeamConformanceSuite] gets its seams from a loom, so it can't be given a wrapper that some class builds for itself.
 * Subclass this one instead, and say in [wrap] how the wrapper goes over a seam. The suite brings the seams
 * underneath: two ends of one link, with a small frame limit that the link enforces.
 *
 * Some wrappers answer an event differently on purpose: a view whose `close` ends nothing, or a seam that outlives the
 * one it wraps. They say so with a `…Declaration`, and the suite makes the event happen and checks that they do
 * answer differently. So a declaration that is no longer true fails, like a promise that isn't kept.
 *
 * It does not check `flush`, `plies` or `capability`. The link underneath is quick, so it does not see an unfinished frame counted.
 */
public abstract class SingleSeamConformanceSuite {

    /**
     * The wrapper under test, over [under]. Start its coroutines in [scope]'s `backgroundScope`. [far] is the peer at the
     * other end, for a wrapper that is a view of one peer.
     */
    public abstract suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam

    /**
     * Both ends, for a wrapper whose two ends differ. The suite tests the first. The second must be over [far]. It is
     * sent to, listened on, and closed when the other end is to leave.
     */
    public open suspend fun wrapBoth(near: Seam, far: Seam, scope: TestScope): Pair<Seam, Seam> =
        wrap(near, far.selfId, scope) to wrap(far, near.selfId, scope)

    /** What the wrapper puts around each payload, in bytes. It has to be missing from [Seam.maxPayloadBytes]. */
    public open val framingBytes: Int = 0

    /** `close` ends the wrapper: [SeamState.Torn] with the reason, and nobody left in `peers` but itself. One that differs does
     * not tear. */
    public open fun closeDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /** Once the wrapper is closed, [Seam.incoming] completes. */
    public open fun incomingEndDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /** When the seam underneath tears, so does the wrapper, and nobody is left in `peers` but itself. One that
     * differs does not tear. */
    public open fun tearDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /** Once the seam underneath has torn, either send is refused with [SeamTorn]. One that
     * differs drops it, or finds nobody there and throws [PeerNotConnected]. */
    public open fun tornSendDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /** An addressed send to a peer that isn't there is reported, with [PeerNotConnected]. One that differs drops it. */
    public open fun absentPeerDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /** An addressed payload over the limit is reported, with [PayloadTooLarge]. One that differs drops it, or carries it. */
    public open fun oversizeDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    /** [Seam.arrivedFrom] passes on what the seam underneath counts. One that differs cannot tell, and says `null`. */
    public open fun arrivedDeclaration(): ObligationDeclaration = ObligationDeclaration.Proven

    // ── peers ─────────────────────────────────────────────────────────────────

    /** Every `peers` is the roster of the wrapper's own `selfId`, with the other end there and after it has gone. */
    @Test
    public fun selfIsAlwaysListed(): TestResult = runTest { runSelfIsAlwaysListed(this) }

    internal suspend fun runSelfIsAlwaysListed(scope: TestScope): Unit = scope.overOneLink { ends ->
        val rosters = mutableListOf<Roster>()
        val monitor = launch { ends.near.peers.collect { rosters += it } }
        ends.nearListsFar()
        testScheduler.runCurrent()
        ends.far.close()
        ends.underFar.close()
        val alone = settles { ends.near.peers.first { ends.far.selfId !in it } }
        testScheduler.runCurrent()
        monitor.cancelAndJoin()
        val foreign = rosters.map { it.self }.filterNot { it == ends.near.selfId }
        assertAll(
            { assertTrue(rosters.any { ends.far.selfId in it }, "rig: the other end was never listed; saw $rosters") },
            { assertTrue(alone, "a peer that has left must leave peers; still ${ends.near.peers.value}") },
            { assertTrue(foreign.isEmpty(), "peers must always be the roster of selfId (${ends.near.selfId}); some were of: $foreign") },
        )
    }

    /** A peer in `peers` can be sent to, and gets the payload as it was given, from the wrapper's own `selfId`. */
    @Test
    public fun aListedPeerIsReached(): TestResult = runTest { runAListedPeerIsReached(this) }

    internal suspend fun runAListedPeerIsReached(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        val received = async { withTimeoutOrNull(SETTLE) { ends.far.incoming.first() } }
        testScheduler.runCurrent()
        val remotes = ends.near.peers.value.others
        val failures = remotes.associateWith { failureOf { ends.near.sendTo(it, PAYLOAD) } }.filterValues { it != null }
        val swatch = received.await()
        assertAll(
            { assertTrue(failures.isEmpty(), "every peer in peers must take a send; these did not: $failures") },
            { assertEquals(PAYLOAD.toList(), swatch?.toByteArray()?.toList(), "the payload must arrive as it was sent") },
            { assertEquals(ends.near.selfId, swatch?.sender, "the far end must see it come from the wrapper's selfId") },
        )
    }

    /**
     * What has come from the other end is what the seam underneath counts. A wrapper that forgets to pass it on loses a healthy peer while a
     * large frame is on its way (#3620). See [arrivedDeclaration].
     */
    @Test
    public fun whatArrivesIsPassedOn(): TestResult = runTest { runWhatArrivesIsPassedOn(this) }

    internal suspend fun runWhatArrivesIsPassedOn(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        assertTrue(settles { ends.far.peers.first { ends.near.selfId in it } }, "rig: the other end never listed the wrapper; ${ends.far.describe()}")
        fun readings() = ends.underNear.arrivedFrom(ends.underFar.selfId) to ends.near.arrivedFrom(ends.far.selfId)
        val before = readings()
        val reading = async { withTimeoutOrNull(SETTLE) { ends.near.incoming.first() } }
        ends.far.sendTo(ends.near.selfId, PAYLOAD)
        val received = reading.await()
        val after = readings()
        val nobody = listOf(ends.near.selfId, PeerId("nobody-by-this-name")).associateWith { ends.near.arrivedFrom(it) }
        assertAll(
            { assertTrue(received != null, "rig: the payload arrived") },
            { assertTrue(checkNotNull(after.first) > checkNotNull(before.first), "rig: the seam underneath counts it") },
            { assertTrue(nobody.values.all { it == null }, "neither itself nor an absent peer has a count: $nobody") },
        )
        val passedOn = listOf(before, after).all { (under, wrapped) -> under == wrapped }
        val cannotTell = before.second == null && after.second == null
        arrivedDeclaration().check("arrivedFrom is the answer of the seam underneath", passedOn, differs = cannotTell) {
            "underneath ${before.first}, then ${after.first}; here ${before.second}, then ${after.second}"
        }
    }

    // ── refusals ──────────────────────────────────────────────────────────────

    /** `sendTo(selfId)` is an [IllegalArgumentException]. No declaration excuses a wrapper from it. */
    @Test
    public fun aSendToSelfIsRefused(): TestResult = runTest { runASendToSelfIsRefused(this) }

    internal suspend fun runASendToSelfIsRefused(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        val failure = failureOf { ends.near.sendTo(ends.near.selfId, PAYLOAD) }
        assertIs<IllegalArgumentException>(
            failure,
            "sendTo(selfId) must be refused with IllegalArgumentException, got ${failure ?: "no exception"}",
        )
    }

    /** `sendTo` a peer that isn't there is [PeerNotConnected]. See [absentPeerDeclaration]. */
    @Test
    public fun aSendToAnAbsentPeerIsReported(): TestResult = runTest { runASendToAnAbsentPeerIsReported(this) }

    internal suspend fun runASendToAnAbsentPeerIsReported(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        val failure = failureOf { ends.near.sendTo(PeerId("nobody-by-this-name"), PAYLOAD) }
        absentPeerDeclaration().check("a send to an absent peer throws PeerNotConnected", failure is PeerNotConnected, differs = failure == null) {
            "got ${failure ?: "no exception"}"
        }
    }

    // ── the payload budget ────────────────────────────────────────────────────

    /** The published limit is the wrapped seam's, less what the wrapper adds. */
    @Test
    public fun theBudgetLeavesRoomForTheFraming(): TestResult = runTest { runTheBudgetLeavesRoomForTheFraming(this) }

    internal suspend fun runTheBudgetLeavesRoomForTheFraming(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        val under = checkNotNull(ends.underNear.maxPayloadBytes) { "rig: the seam underneath names a limit" }
        assertEquals(
            under - framingBytes,
            ends.near.maxPayloadBytes,
            "maxPayloadBytes must be the wrapped seam's $under less framingBytes ($framingBytes)",
        )
    }

    /** A payload of exactly the limit arrives whole. */
    @Test
    public fun aPayloadOfTheWholeBudgetIsCarried(): TestResult = runTest { runAPayloadOfTheWholeBudgetIsCarried(this) }

    internal suspend fun runAPayloadOfTheWholeBudgetIsCarried(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        val payload = ByteArray(ends.mostCarried()) { (it % FILL_MODULUS + 1).toByte() }
        val received = async { withTimeoutOrNull(SETTLE) { ends.far.incoming.first() } }
        testScheduler.runCurrent()
        val failure = failureOf { ends.near.sendTo(ends.far.selfId, payload) }
        val swatch = received.await()
        assertAll(
            { assertNull(failure, "a payload of ${payload.size} B is within the limit and must be taken") },
            { assertEquals(payload.toList(), swatch?.toByteArray()?.toList(), "it must arrive whole") },
        )
    }

    /** One byte more is refused with [PayloadTooLarge], in the wrapper's own numbers (#2642). See [oversizeDeclaration]. */
    @Test
    public fun aPayloadOverTheBudgetIsRefusedInTheWrappersNumbers(): TestResult =
        runTest { runAPayloadOverTheBudgetIsRefused(this) }

    internal suspend fun runAPayloadOverTheBudgetIsRefused(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        val most = ends.mostCarried()
        val failure = failureOf { ends.near.sendTo(ends.far.selfId, ByteArray(most + 1)) }
        oversizeDeclaration().check("a payload over the limit throws PayloadTooLarge", failure is PayloadTooLarge, differs = failure == null) {
            "got ${failure ?: "no exception"}"
        }
        if (failure is PayloadTooLarge) {
            assertAll(
                { assertEquals(most, failure.budgetBytes, "budgetBytes must be what this wrapper carries, not the seam underneath") },
                { assertEquals(most + 1, failure.payloadBytes, "payloadBytes must be the caller's payload, without the framing") },
            )
        }
    }

    // ── the end ───────────────────────────────────────────────────────────────

    /** `close` may be called twice, and doesn't throw a cancellation of its own making. */
    @Test
    public fun closeMayBeCalledTwice(): TestResult = runTest { runCloseMayBeCalledTwice(this) }

    internal suspend fun runCloseMayBeCalledTwice(scope: TestScope): Unit = scope.overOneLink { ends ->
        val first = failureOf { ends.near.close() }
        val second = failureOf { ends.near.close() }
        assertAll(
            { assertNull(first, "close must not throw") },
            { assertNull(second, "a second close must not throw") },
        )
    }

    /** See [closeDeclaration]. */
    @Test
    public fun closeEndsTheSeam(): TestResult = runTest { runCloseEndsTheSeam(this) }

    internal suspend fun runCloseEndsTheSeam(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        ends.near.close(CloseReason.Normal)
        val ended = settles { ends.near.awaitEnd() }
        closeDeclaration().check("close() leaves the seam Torn(Normal), with only itself in peers", ended, ends.near.isUp()) { ends.near.describe() }
    }

    /** See [incomingEndDeclaration]. */
    @Test
    public fun incomingCompletesAfterClose(): TestResult = runTest { runIncomingCompletesAfterClose(this) }

    internal suspend fun runIncomingCompletesAfterClose(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        ends.near.close(CloseReason.Normal)
        val completed = settles { ends.near.incoming.collect() }
        incomingEndDeclaration().check("incoming completes once the seam is closed", completed, differs = !completed) { ends.near.describe() }
    }

    /** See [tearDeclaration]. */
    @Test
    public fun aTearUnderneathGoesThrough(): TestResult = runTest { runATearUnderneathGoesThrough(this) }

    internal suspend fun runATearUnderneathGoesThrough(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        ends.underNear.close(CloseReason.Normal)
        val torn = settles { ends.near.awaitEnd() }
        tearDeclaration().check("a tear underneath leaves the seam Torn(Normal), with only itself in peers", torn, ends.near.isUp()) { ends.near.describe() }
    }

    /** A wrapper passes on the type of the refusal, or refuses with it itself. See [tornSendDeclaration]. */
    @Test
    public fun aSendAfterATearIsRefusedAsOne(): TestResult = runTest { runASendAfterATearIsRefusedAsOne(this) }

    internal suspend fun runASendAfterATearIsRefusedAsOne(scope: TestScope): Unit = scope.overOneLink { ends ->
        ends.nearListsFar()
        ends.underNear.close(CloseReason.Normal)
        settles { ends.near.awaitEnd() }
        val refusals = listOf(
            failureOf { ends.near.broadcast(PAYLOAD) },
            failureOf { ends.near.sendTo(ends.far.selfId, PAYLOAD) },
        )
        val ignoresTheTear = refusals.all { it == null || it is PeerNotConnected }
        tornSendDeclaration().check("a send after a tear throws SeamTorn", refusals.all { it is SeamTorn }, differs = ignoresTheTear) {
            "broadcast and sendTo gave $refusals"
        }
    }

    // ── how it is done ────────────────────────────────────────────────────────

    private class Ends(val underNear: Seam, val underFar: Seam, val near: Seam, val far: Seam)

    private suspend fun Ends.nearListsFar() {
        assertTrue(settles { near.peers.first { far.selfId in it } }, "rig: the wrapper never listed the other end; ${near.describe()}")
    }

    /** The largest payload that an addressed send on this link should carry. */
    private fun Ends.mostCarried(): Int = checkNotNull(underNear.maxPayloadBytes) - framingBytes

    private suspend fun Seam.awaitEnd() {
        state.first { it == SeamState.Torn(CloseReason.Normal) }
        peers.first { it == setOf(selfId) }
    }

    private fun Seam.isUp() = state.value !is SeamState.Torn

    private fun Seam.describe() = "state ${state.value}, peers ${peers.value.map { it.value }}"

    /** Whether [event] comes. The bound is virtual time, and everything under test runs on that clock. */
    private suspend fun settles(event: suspend () -> Unit): Boolean = withTimeoutOrNull(SETTLE) { event() } != null

    private suspend fun TestScope.overOneLink(test: suspend TestScope.(Ends) -> Unit) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val (nearLink, farLink) = connectionPair(maxFrameBytes = FRAME_BYTES, enforcesFrameCeiling = true)
        val (underNear, underFar) = coroutineScope {
            // Each waits for the other's handshake.
            val near = async { hubMesh(PeerId("near"), listOf(nearLink), dispatcher, Random(1)) }
            val far = async { hubMesh(PeerId("far"), listOf(farLink), dispatcher, Random(2)) }
            near.await() to far.await()
        }
        val (near, far) = wrapBoth(underNear, underFar, this)
        try {
            test(Ends(underNear, underFar, near, far))
        } finally {
            underNear.close()
            underFar.close()
        }
    }

    /** What [block] threw, or `null`. A cancellation that [block] made up is an answer. This coroutine's own is not. */
    private suspend fun failureOf(block: suspend () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (minted: CancellationException) {
            currentCoroutineContext().ensureActive()
            minted
        } catch (refusal: Exception) {
            refusal
        }

    /**
     * Holds this declaration against what was seen. The suite makes the event happen itself, so every arm is checked, and
     * [ObligationDeclaration.NotApplicable.NotConstructible] is never true. [differs] is the one other answer a wrapper may
     * give on purpose, so that a declared difference can't hide a fault.
     */
    private fun ObligationDeclaration.check(obligation: String, held: Boolean, differs: Boolean, saw: () -> String) {
        when (this) {
            is ObligationDeclaration.Proven -> assertTrue(held, "$obligation: ${saw()}")
            is ObligationDeclaration.Gap -> {
                assertFalse(trackingUrl.isBlank(), "a Gap must name the issue that will close it")
                assertFalse(held, "$obligation, and that is declared a Gap ($trackingUrl). Declare it Proven. ${saw()}")
            }
            is ObligationDeclaration.NotApplicable.ContractDiffers -> {
                assertFalse(reason.isBlank(), "ContractDiffers must say why")
                assertFalse(held, "$obligation, and the declaration says it does not (\"$reason\"). ${saw()}")
                assertTrue(differs, "$obligation, or the wrapper does as declared (\"$reason\"), and this is neither: ${saw()}")
            }
            is ObligationDeclaration.NotApplicable.NotConstructible ->
                throw AssertionError("this suite makes the event happen, so NotConstructible (\"$reason\") can't be true")
        }
    }

    private companion object {
        /** Small enough to be cheap, and above every frame a wrapper sends of its own accord. */
        const val FRAME_BYTES = 1024
        const val FILL_MODULUS = 100
        val PAYLOAD = "one payload".encodeToByteArray()
        val SETTLE = 5.seconds
    }
}
