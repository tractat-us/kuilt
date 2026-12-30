package us.tractat.kuilt.conformance

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import us.tractat.kuilt.core.SeamTorn

/** Each case of [SingleSeamConformanceSuite] fails on a wrapper that breaks it, and passes on one that adds nothing. */
class SingleSeamConformanceRigTest {

    private val differs = ObligationDeclaration.NotApplicable.ContractDiffers("on purpose")

    /** The suite over a wrapper that breaks one thing. Anonymous, so that no test runner finds it and runs it. */
    private fun rigged(
        declared: ObligationDeclaration = ObligationDeclaration.Proven,
        build: (Seam, TestScope) -> Seam,
    ): SingleSeamConformanceSuite = object : SingleSeamConformanceSuite() {
        override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = build(under, scope)
        override suspend fun wrapBoth(near: Seam, far: Seam, scope: TestScope) = build(near, scope) to far
        override fun closeDeclaration() = declared
        override fun incomingEndDeclaration() = declared
        override fun tearDeclaration() = declared
        override fun tornSendDeclaration() = declared
        override fun absentPeerDeclaration() = declared
        override fun oversizeDeclaration() = declared
        override fun arrivedDeclaration() = declared
    }

    private fun reds(
        expected: String,
        obligation: suspend SingleSeamConformanceSuite.(TestScope) -> Unit,
        declared: ObligationDeclaration = ObligationDeclaration.Proven,
        build: (Seam, TestScope) -> Seam,
    ): TestResult = runTest {
        val failure = assertFailsWith<AssertionError> { rigged(declared, build).obligation(this) }
        val said = (listOf(failure) + failure.suppressedExceptions).joinToString { it.message.orEmpty() }
        assertTrue(expected in said, "it must fail for the reason planted (\"$expected\"), said: $said")
    }

    @Test
    fun aWrapperThatAddsNothingPassesEverything() = runTest {
        val suite = rigged { under, _ -> object : Seam by under {} }
        suite.runSelfIsAlwaysListed(this)
        suite.runAListedPeerIsReached(this)
        suite.runWhatArrivesIsPassedOn(this)
        suite.runASendToSelfIsRefused(this)
        suite.runASendToAnAbsentPeerIsReported(this)
        suite.runTheBudgetLeavesRoomForTheFraming(this)
        suite.runAPayloadOfTheWholeBudgetIsCarried(this)
        suite.runAPayloadOverTheBudgetIsRefused(this)
        suite.runCloseMayBeCalledTwice(this)
        suite.runCloseEndsTheSeam(this)
        suite.runIncomingCompletesAfterClose(this)
        suite.runATearUnderneathGoesThrough(this)
        suite.runASendAfterATearIsRefusedAsOne(this)
    }

    @Test
    fun aRosterWithoutSelfIsCaught() = reds("always contain selfId", { runSelfIsAlwaysListed(it) }) { under, scope ->
        object : Seam by under {
            override val peers: StateFlow<Set<PeerId>> = under.peers.map { it - under.selfId }
                .stateIn(scope.backgroundScope, SharingStarted.Eagerly, setOf(under.selfId))
        }
    }

    @Test
    fun aPeerThatStaysAfterItLeftIsCaught() = reds("must leave peers", { runSelfIsAlwaysListed(it) }) { under, _ ->
        object : Seam by under {
            override val peers = MutableStateFlow(Roster(under.selfId, under.peers.value))
        }
    }

    @Test
    fun aSendThatGoesNowhereIsCaught() = reds("arrive as it was sent", { runAListedPeerIsReached(it) }) { under, _ ->
        object : Seam by under {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) = Unit
        }
    }

    @Test
    fun aCountThatIsNotPassedOnIsCaught() = reds("answer of the seam underneath", { runWhatArrivesIsPassedOn(it) }) { under, _ ->
        object : Seam by under {
            override fun arrivedFrom(peer: PeerId): Long? = null
        }
    }

    @Test
    fun aCountForNobodyIsCaught() = reds("has a count", { runWhatArrivesIsPassedOn(it) }) { under, _ ->
        object : Seam by under {
            override fun arrivedFrom(peer: PeerId): Long? = under.arrivedFrom(PeerId("far"))
        }
    }

    /** It declares that it cannot tell, and then says something. */
    @Test
    fun aDeclaredGapInTheCountThatIsMadeUpIsCaught() = reds("this is neither", { runWhatArrivesIsPassedOn(it) }, differs) { under, _ ->
        object : Seam by under {
            override fun arrivedFrom(peer: PeerId): Long? = under.arrivedFrom(peer)?.plus(1)
        }
    }

    @Test
    fun aSendToSelfThatIsTakenIsCaught() = reds("must be refused", { runASendToSelfIsRefused(it) }) { under, _ -> SwallowsRefusals(under) }

    @Test
    fun anUnreportedAbsentPeerIsCaught() =
        reds("absent peer", { runASendToAnAbsentPeerIsReported(it) }) { under, _ -> SwallowsRefusals(under) }

    @Test
    fun aBudgetThatIsNotPublishedIsCaught() = reds("less framingBytes", { runTheBudgetLeavesRoomForTheFraming(it) }) { under, _ ->
        object : Seam by under {
            override val maxPayloadBytes: Int? get() = null
        }
    }

    @Test
    fun aWrapperThatRefusesTheWholeBudgetIsCaught() = reds("within the limit", { runAPayloadOfTheWholeBudgetIsCarried(it) }) { under, _ ->
        object : Seam by under {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                val budget = checkNotNull(maxPayloadBytes) - 1
                if (payload.size > budget) throw PayloadTooLarge(payload.size, budget, reservedBytes = 1)
                under.sendTo(peer, payload)
            }
        }
    }

    @Test
    fun aRefusalInTheNumbersOfTheSeamUnderneathIsCaught() = reds("not the seam underneath", { runAPayloadOverTheBudgetIsRefused(it) }) { under, _ ->
        object : Seam by under {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) = try {
                under.sendTo(peer, payload)
            } catch (tooLarge: PayloadTooLarge) {
                throw PayloadTooLarge(tooLarge.payloadBytes + 1, tooLarge.budgetBytes + 1, reservedBytes = 0)
            }
        }
    }

    @Test
    fun anUnreportedOversizeIsCaught() =
        reds("over the limit", { runAPayloadOverTheBudgetIsRefused(it) }) { under, _ -> SwallowsRefusals(under) }

    @Test
    fun aSecondCloseThatThrowsIsCaught() = reds("a second close", { runCloseMayBeCalledTwice(it) }) { under, _ ->
        object : Seam by under {
            override suspend fun close(reason: CloseReason) {
                check(state.value !is SeamState.Torn) { "closed already" }
                under.close(reason)
            }
        }
    }

    @Test
    fun aCloseThatMakesUpACancellationIsCaught() = reds("close must not throw", { runCloseMayBeCalledTwice(it) }) { under, _ ->
        object : Seam by under {
            override suspend fun close(reason: CloseReason): Unit = throw CancellationException("made up")
        }
    }

    @Test
    fun aCloseThatEndsNothingIsCaught() = reds("close() leaves", { runCloseEndsTheSeam(it) }) { under, _ -> NeverEnds(under) }

    @Test
    fun anIncomingThatNeverCompletesIsCaught() = reds("incoming completes", { runIncomingCompletesAfterClose(it) }) { under, _ -> NeverEnds(under) }

    @Test
    fun aTearThatIsKeptQuietIsCaught() = reds("a tear underneath", { runATearUnderneathGoesThrough(it) }) { under, _ ->
        object : Seam by under {
            override val state = MutableStateFlow<SeamState>(SeamState.Woven)
        }
    }

    @Test
    fun aRefusalThatLosesItsTypeIsCaught() = reds("throws SeamTorn", { runASendAfterATearIsRefusedAsOne(it) }) { under, _ ->
        object : Seam by under {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) = try {
                under.sendTo(peer, payload)
            } catch (torn: SeamTorn) {
                throw IllegalStateException("could not send", torn)
            }
        }
    }

    // ── the declarations ──────────────────────────────────────────────────────

    @Test
    fun aWrapperThatDiffersAndSaysSoPasses() = runTest {
        rigged(differs) { under, _ -> NeverEnds(under) }.run {
            runCloseEndsTheSeam(this@runTest)
            runIncomingCompletesAfterClose(this@runTest)
        }
        rigged(differs) { under, _ -> SwallowsRefusals(under) }.run {
            runASendToAnAbsentPeerIsReported(this@runTest)
            runAPayloadOverTheBudgetIsRefused(this@runTest)
        }
    }

    @Test
    fun aDeclaredDifferenceThatIsNotThereIsCaught() =
        reds("the declaration says it does not", { runCloseEndsTheSeam(it) }, differs) { under, _ -> object : Seam by under {} }

    @Test
    fun aDeclaredDropThatThrowsIsCaught() = reds("this is neither", { runASendToAnAbsentPeerIsReported(it) }, differs) { under, _ ->
        object : Seam by under {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray): Unit = error("the wrong exception")
        }
    }

    @Test
    fun aDeclaredOpenViewThatTearsWithItsPeersIsCaught() = reds("this is neither", { runCloseEndsTheSeam(it) }, differs) { under, _ ->
        object : Seam by under {
            override val peers = MutableStateFlow(Roster(under.selfId, under.peers.value + PeerId("far")))
        }
    }

    @Test
    fun aGapThatHasClosedIsCaught() =
        reds("Declare it Proven", { runCloseEndsTheSeam(it) }, ObligationDeclaration.Gap("#1")) { under, _ -> object : Seam by under {} }

    @Test
    fun aGapWithoutAnIssueIsCaught() =
        reds("must name the issue", { runCloseEndsTheSeam(it) }, ObligationDeclaration.Gap(" ")) { under, _ -> NeverEnds(under) }

    @Test
    fun aClaimThatTheEventCannotHappenIsCaught() = reds(
        "can't be true",
        { runCloseEndsTheSeam(it) },
        ObligationDeclaration.NotApplicable.NotConstructible("it can't"),
    ) { under, _ -> object : Seam by under {} }
}

private class SwallowsRefusals(private val under: Seam) : Seam by under {
    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        try {
            under.sendTo(peer, payload)
        } catch (_: PeerNotConnected) {
        } catch (_: IllegalArgumentException) {
        }
    }
}

private class NeverEnds(under: Seam) : Seam by under {
    override val incoming: Flow<Swatch> = MutableStateFlow<Swatch?>(null).let { never -> kotlinx.coroutines.flow.flow { never.collect { } } }
    override suspend fun close(reason: CloseReason) = Unit
}
