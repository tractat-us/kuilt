@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.withPrincipal
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// not wire vectors: frames for a far end, whose bytes are vectors in LinkWireVectorsTest

private val ANN = PeerId("ann")
private val BOB = PeerId("bob")
private val BOTH = setOf(Paced, Replaceable)
private val LIMIT = 10.seconds

/** The greeting, between two real ends, and against a far end that is played frame by frame. */
class FormedLinkTest {

    // ── what comes out ─────────────────────────────────────────────────────

    @Test
    fun twoEndsThatOfferTheSameHaveItOn(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (annRaw, bobRaw) = connectionPair()
        val ann = greet(annRaw, ANN, settings(BOTH), LinkStanding(3, trustsNoLink = true))
        val bob = greet(bobRaw, BOB, settings(BOTH), LinkStanding(5, trustsNoLink = false))
        val links = listOf(ann, bob).map { it.await() }
        val said = links.map { link ->
            val ends = link.agreed.getValue(Replaceable)
            Replaceable.settings.read(ends.mine) to Replaceable.settings.read(ends.theirs)
        }
        val got = links.map { link -> async { link.connection.incoming.collectInto() } }
        links.forEach { it.connection.send(byteArrayOf(1, 2, 3)) }
        runCurrent()
        assertAll(
            { assertEquals(listOf(BOB, ANN), links.map { it.remoteId }) },
            { assertEquals(listOf(BOTH, BOTH), links.map { it.agreed.keys }) },
            { assertEquals(listOf(LinkStanding(3, true) to LinkStanding(5, false), LinkStanding(5, false) to LinkStanding(3, true)), said.map { (mine, theirs) -> mine.standing to theirs.standing }) },
            { assertEquals(said[0].first.nonce.toHexString(), said[1].second.nonce.toHexString()) },
            { assertTrue(said[0].first.nonce.toHexString() != said[0].second.nonce.toHexString(), "a nonce each") },
            { assertTrue(links.all { it.connection is PacedConnection }) },
        )
        links.forEach { it.connection.close() }
        assertEquals(listOf(listOf("010203"), listOf("010203")), got.map { it.await() })
    }

    /** The whole of one end's side, in bytes. Data may come right behind the far `Open`. */
    @Test
    fun eachEndSaysHelloThenOpenThenData(): TestResult = far { far ->
        val link = far.greets(settings(setOf(Paced)))
        runCurrent()
        val first = far.said()
        far.says(hello(0x0001), "110001000001000000", "12aa")
        runCurrent()
        val formed = link.await().getOrThrow()
        val opened = far.said()
        val got = async { formed.connection.incoming.collectInto() }
        formed.connection.send(byteArrayOf(5))
        far.raw.close()
        val received = got.await()
        assertAll(
            { assertEquals(listOf("6b75696c0100010003616e6e"), first) },
            { assertEquals(first + "110004000001000000", opened) },
            // Her report of the one frame she got, and then her own.
            { assertEquals(opened + listOf("130000000000000001", "1205"), far.said()) },
            { assertEquals(listOf("aa"), received) },
            { assertEquals(0, far.near.aborts) },
        )
    }

    /** Bob's host reads no message over 40,000 bytes, and Ann's has no limit. Each may send what the other takes in. */
    @Test
    fun eachEndSendsNoMoreThanTheOtherTakesIn(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (annRaw, bobRaw) = connectionPair()
        val reachedBob = mutableListOf<Int>()
        val limited = object : Connection by bobRaw {
            override val traits: LinkTraits = bobRaw.traits.copy(receives = FrameLimit.AtMost(40_000))
            override val incoming: Flow<ByteArray> = bobRaw.incoming.onEach { reachedBob += it.size }
        }
        val both = settings(setOf(Paced))
        val greeted = listOf(greet(annRaw, ANN, both), greet(limited, BOB, both))
        val (ann, bob) = greeted.map { it.await().connection }
        val got = listOf(ann, bob).map { link -> mutableListOf<Int>().also { backgroundScope.launch { link.incoming.collect { frame -> it += frame.size } } } }
        ann.send(ByteArray(40_000))
        bob.send(ByteArray(200_000))
        runCurrent()
        assertAll(
            { assertEquals(listOf<Int?>(40_000, DEFAULT_PACED_FRAME_BYTES), listOf(ann, bob).map { it.traits.sends.bytesOrNull }) },
            { assertEquals(listOf(listOf(200_000), listOf(40_000)), got) },
            { assertEquals(40_000, reachedBob.max(), "no message is larger than Bob's host reads") },
        )
    }

    /** An end written against `docs/tcp-wire.md` offers nothing. There is no Open, and a body is one message. */
    @Test
    fun aFarEndThatOffersNothingHasALinkAsBefore(): TestResult = far { far ->
        val link = far.greets(settings(BOTH))
        far.says(hello(0), "11")
        runCurrent()
        val formed = link.await().getOrThrow()
        val got = async { formed.connection.incoming.collectInto() }
        formed.connection.send(byteArrayOf(5))
        far.raw.close()
        val received = got.await()
        assertAll(
            { assertEquals(emptyMap(), formed.agreed) },
            { assertEquals(listOf("6b75696c0100030003616e6e", "05"), far.said()) },
            { assertEquals(listOf("11"), received, "data, though it starts as an Open does") },
        )
    }

    @Test
    fun aFlagNobodyHereKnowsIsPassedOver(): TestResult = far { far ->
        val link = far.greets(settings(setOf(Paced)))
        far.says(hello(0xfffd), "110001000001000000")
        runCurrent()
        assertEquals(setOf<LinkFeature>(Paced), link.await().getOrThrow().agreed.keys)
    }

    /** A native feature sets no bit, and counts as one that is needed. */
    @Test
    fun aFeatureTheTransportHasIsNotOffered(): TestResult = far(native = setOf(Paced)) { far ->
        val link = far.greets(settings(BOTH, needs = setOf(Paced)))
        far.says(hello(0))
        val agreed = link.await().getOrThrow().agreed
        assertAll(
            { assertEquals("6b75696c0100020003616e6e", far.said().single()) },
            { assertEquals(emptyMap(), agreed) },
        )
    }

    /** As it writes its `Open`, and not when it dials. It asks about the far end, whom it knows only by then, and once. */
    @Test
    fun theStandingIsTheOneAsTheOpenIsWritten(): TestResult = far { far ->
        val asked = mutableListOf<PeerId>()
        var now = TRUSTING
        val link = far.greets(settings(setOf(Replaceable)), standing = { peer -> now.also { asked += peer } })
        runCurrent()
        now = LinkStanding(4, trustsNoLink = true)
        far.says(hello(0x0002), "11" + "00".repeat(25))
        runCurrent()
        val mine = Replaceable.settings.read(link.await().getOrThrow().agreed.getValue(Replaceable).mine)
        assertAll(
            { assertEquals(now, mine.standing) },
            { assertEquals(listOf(BOB), asked) },
        )
    }

    @Test
    fun aFarEndThatIsNotLetInIsToldNothingOfTheStanding(): TestResult = far { far ->
        var asked = 0
        val link = far.greets(settings(setOf(Replaceable)), standing = { LinkStanding.NEW.also { asked++ } }, admission = { _, _ -> false })
        far.says(hello(0x0002))
        runCurrent()
        val outcome = link.await()
        assertAll(
            { assertIs<LinkRejectedException>(outcome.exceptionOrNull()) },
            { assertEquals(0, asked) },
        )
    }

    @Test
    fun thePrincipalReachesTheAdmissionAndTheLink(): TestResult = far { far ->
        val asked = mutableListOf<Pair<Principal?, PeerId>>()
        val link = far.greets(settings(setOf(Paced)), principal = Principal("p")) { principal, remote -> asked.add(principal to remote) }
        far.says(hello(0x0001), "110001000001000000")
        val formed = link.await().getOrThrow()
        assertAll(
            { assertEquals(Principal("p"), formed.principal) },
            { assertEquals(listOf<Pair<Principal?, PeerId>>(Principal("p") to BOB), asked) },
        )
    }

    // ── what is refused ────────────────────────────────────────────────────

    /** Each is refused by name, before this end's Open, and the link is cut. */
    @Test
    fun aFarEndThisEndWillNotHaveIsRefusedByName(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val needed = refusal(settings(BOTH, needs = BOTH), says = listOf(hello(0x0001)))
        val native = refusal(settings(BOTH), native = setOf(Paced), says = listOf(hello(0x0001)))
        val itself = refusal(settings(BOTH), says = listOf("6b75696c0100000003616e6e"))
        val foreign = refusal(settings(BOTH), says = listOf("616c696365"))
        val turnedAway = refusal(settings(BOTH), says = listOf(hello(0x0003))) { _, _ -> false }
        assertAll(
            { assertEquals(Replaceable, assertIs<LinkFeatureException>(needed).feature) },
            { assertTrue("does not offer REPLACEABLE" in needed.message.orEmpty(), needed.message) },
            { assertEquals(Paced, assertIs<LinkFeatureException>(native).feature) },
            { assertTrue("offers to share PACED" in native.message.orEmpty(), native.message) },
            { assertIs<HelloSelfConnectionException>(itself) },
            { assertIs<HelloBadMagicException>(foreign) },
            { assertEquals(BOB, assertIs<LinkRejectedException>(turnedAway).remoteId) },
        )
    }

    /** The far end picks its own id, and what each of these says may go into this end's log. */
    @Test
    fun aRefusalNamesTheFarEndSafely(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val forged = "x)\n16:00 forged" + "y".repeat(60_000)
        fun forgedHello(offers: Set<LinkFeature>) = Hello.encode(LinkHello(PeerId(forged), offers)).toHexString()
        assertNamesItSafely(refusal(settings(BOTH, needs = BOTH), says = listOf(forgedHello(setOf(Paced)))))
        assertNamesItSafely(refusal(settings(BOTH), native = setOf(Paced), says = listOf(forgedHello(setOf(Paced)))))
        assertNamesItSafely(refusal(settings(BOTH), says = listOf(forgedHello(BOTH)), leaves = true, frames = 2))
        assertNamesItSafely(refusal(settings(BOTH), says = listOf(forgedHello(BOTH))) { _, _ -> false })

        val far = Far(this, emptySet())
        val greeted = far.greets(settings(BOTH))
        far.says(forgedHello(BOTH))
        assertNamesItSafely(assertNotNull(greeted.await().exceptionOrNull(), "the limit ran out"))
    }

    @Test
    fun anOpenThatDoesNotFitEndsTheLink(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val bad = listOf("110001000000", "1100010000", "110000000101000000", "110001000000000008", "12aa")
        bad.forEach { open ->
            assertIs<LinkOpenFormatException>(refusal(settings(setOf(Paced)), says = listOf(hello(0x0001), open), frames = 2), open)
        }
    }

    @Test
    fun aFarEndThatLeavesPartWayIsAbsent(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val atOnce = refusal(settings(BOTH), says = emptyList(), leaves = true)
        val afterHello = refusal(settings(BOTH), says = listOf(hello(0x0003)), leaves = true, frames = 2)
        assertAll(
            { assertIs<HelloAbsentException>(atOnce) },
            { assertTrue("did not let this end in" in assertIs<LinkNotOpenedException>(afterHello).message.orEmpty()) },
        )
    }

    // ── time, and giving up ────────────────────────────────────────────────

    /** Where a greeting can wait, and what its failure then says. Each is tried with the time running out, and cancelled. */
    private enum class Wait(val says: String) {
        OUR_HELLO("take this end's Hello"),
        THEIR_HELLO("the far end's Hello"),
        OUR_DECISION("this end to decide"),
        OUR_OPEN("take this end's Open"),
        THEIR_OPEN("to let this end in"),
    }

    private suspend fun TestScope.waitingAt(wait: Wait): Pair<Far, Deferred<Result<FormedLink>>> {
        val far = Far(this, emptySet(), stuckFrom = when (wait) { Wait.OUR_HELLO -> 0; Wait.OUR_OPEN -> 1; else -> Int.MAX_VALUE })
        val greeted = far.greets(settings(BOTH)) { _, _ -> if (wait == Wait.OUR_DECISION) awaitCancellation() else true }
        if (wait > Wait.THEIR_HELLO) far.says(hello(0x0003))
        return far to greeted
    }

    /** One limit for all of it, measured from the start. */
    @Test
    fun theOneLimitCoversEveryWait(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        Wait.entries.forEach { wait ->
            val startedAt = currentTime
            val (far, greeted) = waitingAt(wait)
            advanceTimeBy(LIMIT - 1.milliseconds)
            val early = greeted.isCompleted
            advanceTimeBy(2.milliseconds)
            assertTrue(greeted.isCompleted, "$wait: over by ${currentTime - startedAt}")
            val failure = greeted.await().exceptionOrNull()
            assertAll(
                { assertEquals(false, early, "$wait: not before the limit") },
                { assertEquals(wait > Wait.THEIR_HELLO, failure is LinkNotOpenedException, "$wait: $failure") },
                { assertEquals(wait <= Wait.THEIR_HELLO, failure is HelloAbsentException, "$wait: $failure") },
                { assertTrue(wait.says in failure?.message.orEmpty(), "$wait: $failure") },
                { assertTrue(far.near.aborts > 0, "$wait: cut") },
                { assertEquals(0, far.near.closes, "$wait: a close could wait for a far end that does not read") },
                { assertEquals(0, far.near.stuck, "$wait: no write is left behind") },
            )
        }
    }

    /** Two steps that end in time leave the third only what is left. */
    @Test
    fun theLimitDoesNotStartAgainAtEachStep(): TestResult = far { far ->
        val greeted = far.greets(settings(BOTH)) { _, _ -> delay(3.seconds).let { true } }
        advanceTimeBy(6.seconds)
        far.says(hello(0x0003))
        advanceTimeBy(4.seconds)
        val early = greeted.isCompleted
        advanceTimeBy(1.milliseconds)
        assertAll(
            { assertEquals(false, early, "not before the limit") },
            { assertTrue(greeted.isCompleted, "at the limit, counted from the start") },
            { assertTrue(Wait.THEIR_OPEN.says in assertIs<LinkNotOpenedException>(far.outcome).message.orEmpty()) },
        )
        greeted.cancel()
    }

    /**
     * An admission with a limit of its own, or a transport that ends with a cancellation, throws one that is not the
     * caller's. Passed on, it would end the caller's coroutine without a word.
     */
    @Test
    fun aCancellationThatIsNotTheCallersIsAFailure(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val hasty = Far(this, emptySet())
        val hastyGreets = hasty.greets(settings(BOTH)) { _, _ -> withTimeout(1.seconds) { awaitCancellation() } }
        hasty.says(hello(0x0003))
        advanceTimeBy(1.seconds + 1.milliseconds)
        val broken = Far(this, emptySet(), sendThrows = CancellationException("the socket's own"))
        val brokenGreets = broken.greets(settings(BOTH))
        runCurrent()
        assertAll(
            { assertTrue(hastyGreets.isCompleted && brokenGreets.isCompleted) },
            { assertTrue("this end to decide" in assertIs<LinkGreetingException>(hasty.outcome).message.orEmpty(), "${hasty.outcome}") },
            { assertTrue("broke before the far end said its Hello" in assertIs<LinkNotOpenedException>(broken.outcome).message.orEmpty(), "${broken.outcome}") },
            { assertTrue(hasty.near.aborts > 0 && broken.near.aborts > 0, "cut") },
        )
    }

    @Test
    fun aCallerThatIsCancelledPartWayLetsTheLinkGo(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        Wait.entries.forEach { wait ->
            val (far, greeted) = waitingAt(wait)
            runCurrent()
            val waited = greeted.isActive && far.near.aborts == 0
            greeted.cancel()
            runCurrent()
            assertAll(
                { assertTrue(waited, "$wait: rig") },
                { assertTrue(greeted.isCompleted && greeted.isCancelled, "$wait: over, as cancelled") },
                { assertIs<CancellationException>(far.outcome, "$wait: the caller's own cancellation, and not what the cut caused") },
                { assertTrue(far.near.aborts > 0, "$wait: cut") },
                { assertEquals(0, far.near.stuck, "$wait: no write is left behind") },
            )
        }
    }

    // ── the rig ────────────────────────────────────────────────────────────

    private fun settings(offers: Set<LinkFeature>, needs: Set<LinkFeature> = emptySet()) =
        LinkSettings(offers, needs, greetingBound = LIMIT)

    /** Bob's Hello with [flags]. */
    private fun hello(flags: Int) = "6b75696c01" + flags.toHexString().takeLast(4) + "0003626f62"

    private fun TestScope.greet(conn: Connection, selfId: PeerId, settings: LinkSettings, standing: LinkStanding = LinkStanding.NEW) = async {
        FormedLink.greet(conn, selfId, settings, LinkAdmission.AcceptAll, StandardTestDispatcher(testScheduler), Random(selfId.hashCode())) { standing }
    }

    /**
     * This end's transport. It counts how it is let go, and from its [stuckFrom]th frame a write waits as a TCP write
     * does: for a cut of the link, and for nothing else.
     */
    private class Near(private val delegate: Connection, native: Set<LinkFeature>, private val stuckFrom: Int, private val sendThrows: Throwable?) : Connection by delegate {
        var aborts = 0
        var closes = 0
        var stuck = 0
        private var sends = 0
        private val cut = CompletableDeferred<Unit>()
        override val traits: LinkTraits = delegate.traits.copy(native = native)

        override suspend fun send(frame: ByteArray) {
            sendThrows?.let { throw it }
            if (sends++ < stuckFrom) return delegate.send(frame)
            stuck++
            withContext(NonCancellable) { cut.await() }
            stuck--
            error("the link was cut under this write")
        }

        override suspend fun close() {
            closes++
            delegate.close()
        }

        override suspend fun abort() {
            aborts++
            cut.complete(Unit)
            delegate.abort()
        }
    }

    /** The far end, played frame by frame in hex, and Ann's end of the same link. */
    private class Far(private val scope: TestScope, native: Set<LinkFeature>, stuckFrom: Int = Int.MAX_VALUE, sendThrows: Throwable? = null) {
        private val pair = connectionPair()
        val raw = pair.second
        val near = Near(pair.first, native, stuckFrom, sendThrows)
        private val heard = mutableListOf<String>()

        /** What Ann's greeting threw, a cancellation included. */
        var outcome: Throwable? = null

        init {
            scope.backgroundScope.launch { raw.incoming.collect { heard += it.toHexString() } }
        }

        fun said(): List<String> {
            scope.runCurrent()
            return heard.toList()
        }

        suspend fun says(vararg frames: String) = frames.forEach { raw.send(it.hexToByteArray()) }

        fun greets(
            settings: LinkSettings,
            standing: (PeerId) -> LinkStanding = { LinkStanding.NEW },
            principal: Principal? = null,
            admission: LinkAdmission = LinkAdmission.AcceptAll,
        ): Deferred<Result<FormedLink>> = scope.async {
            try {
                Result.success(
                    FormedLink.greet(near.withPrincipal(principal), ANN, settings, admission, StandardTestDispatcher(scope.testScheduler), Random(1), standing = standing),
                )
            } catch (failure: Throwable) {
                outcome = failure
                if (failure is CancellationException) throw failure
                Result.failure(failure)
            }
        }
    }

    private fun far(native: Set<LinkFeature> = emptySet(), body: suspend TestScope.(Far) -> Unit): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { body(Far(this, native)) }

    /** Why Ann's end refused a far end that [says] this. It said [frames] frames of its own first, and was cut. */
    private suspend fun TestScope.refusal(
        settings: LinkSettings,
        native: Set<LinkFeature> = emptySet(),
        says: List<String>,
        leaves: Boolean = false,
        frames: Int = 1,
        admission: LinkAdmission = LinkAdmission.AcceptAll,
    ): Throwable {
        val far = Far(this, native)
        val greeted = far.greets(settings, admission = admission)
        far.says(*says.toTypedArray())
        if (leaves) far.raw.close()
        runCurrent()
        assertTrue(greeted.isCompleted, "refused at once")
        assertAll(
            { assertEquals(frames, far.said().size, "what Ann said") },
            { assertTrue(far.near.aborts > 0, "cut") },
            { assertEquals(0, far.near.closes) },
        )
        return assertNotNull(greeted.await().exceptionOrNull())
    }
}

private suspend fun Flow<ByteArray>.collectInto(): List<String> =
    buildList { collect { add(it.toHexString()) } }
