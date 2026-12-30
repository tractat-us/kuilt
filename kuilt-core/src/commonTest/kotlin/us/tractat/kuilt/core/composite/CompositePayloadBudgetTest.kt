@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.composite

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * A [CompositeSeam] publishes the tightest budget across its **attached** plies, less its own
 * `PlyFrame.Data` envelope (#2058).
 *
 * Both halves matter and they fail differently. One payload is wrapped once and handed to *every*
 * live ply, on a `broadcast` and on a `sendTo` alike, so a frame
 * that overflows one ply is over budget for the composite — hence the minimum. And the envelope is
 * paid on every send, so its bytes come out of the caller's budget rather than being added to the
 * wire.
 *
 * The ply set is **live**, so the number moves as plies attach and detach — the composite is the
 * one decorator in #2058 whose fold has to be recomputed rather than captured.
 */
class CompositePayloadBudgetTest {

    /**
     * A **multi-ply** composite over plies with different ceilings publishes the tightest, less the
     * envelope. A single-ply fixture could not tell "the minimum across plies" from "the one ply's",
     * so the rig asserts there really are two.
     */
    @Test
    fun aCompositeIsBoundedByItsTightestPlyLessItsEnvelope() = runTest {
        val seam = compositeOver(
            PlyId("roomy") to WIDE_BUDGET,
            PlyId("cramped") to NARROW_BUDGET,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        seam.state.first { it is SeamState.Woven }

        val envelope = envelopeBytes()
        assertAll(
            {
                assertEquals(
                    2,
                    seam.plies.value.size,
                    "rig: a single-ply composite cannot distinguish 'the tightest ply' from 'the only ply'",
                )
            },
            { assertTrue(NARROW_BUDGET < WIDE_BUDGET, "rig: the plies must differ, or min and max agree") },
            { assertTrue(envelope > 0, "rig: a zero-byte envelope is the one cost at which the subtraction cannot fail") },
            {
                assertEquals(
                    NARROW_BUDGET - envelope,
                    seam.maxPayloadBytes,
                    "a composite publishes its tightest ply's budget less the PlyFrame envelope it wraps every " +
                        "payload in — one payload goes to every live ply",
                )
            },
        )

        seam.close()
    }

    /**
     * A ply that names no ceiling does not erase what the others know — the call `MeshSeam` already
     * makes across a mesh of one bounded and one unknown link.
     */
    @Test
    fun aPlyThatNamesNoCeilingDoesNotEraseTheOnesThatDo() = runTest {
        val seam = compositeOver(
            PlyId("bounded") to WIDE_BUDGET,
            PlyId("unknown") to null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        seam.state.first { it is SeamState.Woven }

        assertEquals(
            WIDE_BUDGET - envelopeBytes(),
            seam.maxPayloadBytes,
            "an unknown ply contributes no bound; the bounded ply's is still the composite's",
        )

        seam.close()
    }

    /** Every ply is unknown, so the composite has nothing to be bounded by and invents nothing. */
    @Test
    fun aCompositeOverWhollyUnknownPliesNamesNothing() = runTest {
        val seam = compositeOver(
            PlyId("a") to null,
            PlyId("b") to null,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        seam.state.first { it is SeamState.Woven }

        assertNull(seam.maxPayloadBytes, "unknown, not unbounded — the composite invents nothing")

        seam.close()
    }

    /**
     * The fold is over the **live** ply set, so detaching the tight ply loosens the composite. A
     * composite that captured its plies at construction would keep publishing the tighter number
     * for a transport it no longer holds.
     */
    @Test
    fun detachingTheTightPlyLoosensTheCompositeBudget() = runTest {
        val roomy = PlyId("roomy") to (BudgetedLoom(InMemoryLoom(), WIDE_BUDGET) as Loom)
        val cramped = PlyId("cramped") to (BudgetedLoom(InMemoryLoom(), NARROW_BUDGET) as Loom)
        val desired = MutableStateFlow(listOf(roomy, cramped))
        val seam = CompositeLoom(
            plies = desired,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        ).host(Pattern("host"))
        seam.state.first { it is SeamState.Woven }

        val envelope = envelopeBytes()
        val whileCramped = seam.maxPayloadBytes

        desired.value = listOf(roomy)
        seam.plies.first { it.keys == setOf(PlyId("roomy")) }
        val afterDetach = seam.maxPayloadBytes

        assertAll(
            {
                assertNotEquals(
                    NARROW_BUDGET,
                    WIDE_BUDGET,
                    "rig: the two plies must differ, or a detach cannot move the number",
                )
            },
            { assertEquals(NARROW_BUDGET - envelope, whileCramped, "the tight ply bounds the composite while attached") },
            {
                assertEquals(
                    WIDE_BUDGET - envelope,
                    afterDetach,
                    "detaching the tight ply must loosen the budget — the fold is over the LIVE ply set",
                )
            },
        )

        seam.close()
    }

    /**
     * A ply that has latched `Torn` but is **still attached** must stop bounding the composite.
     *
     * Distinct from the detach arm above, and not covered by it: a ply is never detached *because*
     * it tore — only a desired-set change detaches one — so a self-torn ply sits in the live map
     * until the consumer re-reconciles, which it may never do. Both send paths already skip it, so
     * counting its ceiling would peg the published budget to a transport the composite cannot put a
     * byte on, for as long as the ply sits there.
     */
    @Test
    fun aTornButStillAttachedPlyStopsBoundingTheComposite() = runTest {
        val cramped = BudgetedLoom(InMemoryLoom(), NARROW_BUDGET)
        val seam = CompositeLoom(
            plies = listOf(
                PlyId("roomy") to (BudgetedLoom(InMemoryLoom(), WIDE_BUDGET) as Loom),
                PlyId("cramped") to (cramped as Loom),
            ),
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        ).host(Pattern("host"))
        seam.state.first { it is SeamState.Woven }

        val envelope = envelopeBytes()
        val whileCarrying = seam.maxPayloadBytes

        cramped.wovenSeam().close()
        seam.plies.first { it[PlyId("cramped")] is SeamState.Torn }
        val afterTear = seam.maxPayloadBytes

        assertAll(
            {
                assertEquals(
                    setOf(PlyId("roomy"), PlyId("cramped")),
                    seam.plies.value.keys,
                    "rig: the torn ply must still be ATTACHED, or this is the detach case, not this one",
                )
            },
            { assertEquals(NARROW_BUDGET - envelope, whileCarrying, "the narrow ply bounds the composite while it can carry") },
            {
                assertEquals(
                    WIDE_BUDGET - envelope,
                    afterTear,
                    "a torn ply carries nothing, so it must stop bounding the composite — broadcast and " +
                        "resolveSendTargets already skip it",
                )
            },
        )

        seam.close()
    }

    /**
     * A ply tighter than the envelope floors at **0**, not at a negative number: nothing this
     * composite can wrap fits, and 0 is how [Seam.maxPayloadBytes] says so.
     */
    @Test
    fun aCompositeFloorsAtZeroRatherThanPublishingANegativeBudget() = runTest {
        val seam = compositeOver(
            PlyId("starved") to STARVED_BUDGET,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        seam.state.first { it is SeamState.Woven }

        assertAll(
            {
                assertTrue(
                    STARVED_BUDGET - envelopeBytes() < 0,
                    "rig: the unfloored arithmetic must actually go negative, or the floor is never exercised",
                )
            },
            {
                assertEquals(
                    0,
                    seam.maxPayloadBytes,
                    "a composite whose envelope outgrows its tightest ply publishes 0 — floored, not negative",
                )
            },
        )

        seam.close()
    }

    /** The ply's own number counts the envelope, which the caller never sees. */
    @Test
    fun aRefusalForSizeIsInTheCompositesNumbers() = runTest {
        val (host, joiner) = compositePairOver(PlyId("only") to NARROW_BUDGET, dispatcher = UnconfinedTestDispatcher(testScheduler))
        val budget = checkNotNull(host.maxPayloadBytes)

        host.sendTo(joiner.selfId, ByteArray(budget))
        val refusal = assertFailsWith<PayloadTooLarge> { host.sendTo(joiner.selfId, ByteArray(budget + 1)) }

        assertAll(
            { assertEquals(budget, refusal.budgetBytes, "the budget the composite publishes, not its ply's") },
            { assertEquals(budget + 1, refusal.payloadBytes, "the caller's payload, without the envelope") },
            { assertEquals(NARROW_BUDGET, refusal.budgetBytes + refusal.reservedBytes, "the two still add up to the ply's limit") },
        )
        host.close()
        joiner.close()
    }

    /** The budget is the tightest ply's, but one ply that takes the frame is enough, and only the roomiest says when none will. */
    @Test
    fun aPayloadOverTheTightestPlyStillGoesByARoomierOne() = runTest {
        val failures = mutableListOf<PlyReconcileException>()
        val (host, joiner) = compositePairOver(
            PlyId("roomy") to WIDE_BUDGET,
            PlyId("cramped") to NARROW_BUDGET,
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            onPlyFailure = { failures += it },
        )
        val roomiest = WIDE_BUDGET - envelopeBytes()

        host.sendTo(joiner.selfId, ByteArray(roomiest))
        val received = joiner.incoming.first()
        val refusal = assertFailsWith<PayloadTooLarge> { host.sendTo(joiner.selfId, ByteArray(roomiest + 1)) }

        assertAll(
            { assertEquals(roomiest, received.payloadSize, "carried whole by the roomier ply") },
            { assertEquals(roomiest, refusal.budgetBytes, "what this send would have accepted, by the roomiest ply that refused it") },
            { assertEquals(emptyList(), failures, "a ply that has less room has not failed") },
        )
        host.close()
        joiner.close()
    }

    /** Two composites on the same plies, once each lists the other. */
    private suspend fun compositePairOver(
        vararg plies: Pair<PlyId, Int?>,
        dispatcher: kotlin.coroutines.CoroutineContext,
        onPlyFailure: (PlyReconcileException) -> Unit = {},
    ): Pair<Seam, Seam> {
        val shared = plies.map { (id, budget) -> Triple(id, budget, InMemoryLoom()) }
        fun loom() = CompositeLoom(shared.map { (id, budget, loom) -> id to (BudgetedLoom(loom, budget) as Loom) }, dispatcher = dispatcher, onPlyFailure = onPlyFailure)
        val host = loom().host(Pattern("host"))
        val joiner = loom().join(InMemoryTag("joiner"))
        host.peers.first { joiner.selfId in it }
        joiner.peers.first { host.selfId in it }
        return host to joiner
    }

    private suspend fun compositeOver(
        vararg plies: Pair<PlyId, Int?>,
        dispatcher: kotlin.coroutines.CoroutineContext,
    ): Seam = CompositeLoom(
        plies = plies.map { (id, budget) -> id to (BudgetedLoom(InMemoryLoom(), budget) as Loom) },
        dispatcher = dispatcher,
    ).host(Pattern("host"))

    /**
     * The `PlyFrame.Data` envelope's cost — computed by
     * encoding an empty payload rather than restating the layout, so a wire change moves the
     * expectation with it instead of leaving this test asserting yesterday's arithmetic.
     */
    private fun envelopeBytes(): Int =
        PlyFrame.encode(PlyFrame.Data(1, 1, ByteArray(0))).size

    private companion object {
        const val WIDE_BUDGET = 4096
        const val NARROW_BUDGET = 1024

        /** Narrower than any composite envelope, so the floor is actually reached. */
        const val STARVED_BUDGET = 3
    }
}

/** A [Loom] whose woven seams publish [budget] and delegate everything else to [delegate]'s. */
private class BudgetedLoom(private val delegate: Loom, private val budget: Int?) : Loom {
    private var last: Seam? = null

    override suspend fun weave(rendezvous: Rendezvous): Seam =
        BudgetedPly(delegate.weave(rendezvous), budget).also { last = it }

    /** The ply seam this loom last handed the composite — the handle a test needs to tear it. */
    fun wovenSeam(): Seam = checkNotNull(last) { "nothing woven yet" }

    override fun capability(): TransportCapability = delegate.capability()
}

/**
 * A ply seam that publishes [maxPayloadBytes], refuses an addressed send over it, and is otherwise its [delegate].
 *
 * Deliberately local: [InMemoryLoom]'s seam correctly names no ceiling, and against a wholly
 * unknown ply set a composite that folds and one that gives up publish the identical `null`.
 */
private class BudgetedPly(
    private val delegate: Seam,
    override val maxPayloadBytes: Int?,
) : Seam {
    override val selfId: PeerId get() = delegate.selfId
    override val peers: StateFlow<Roster> get() = delegate.peers
    override val state: StateFlow<SeamState> get() = delegate.state
    override val plies: StateFlow<Map<PlyId, SeamState>> get() = delegate.plies
    override val capability: StateFlow<TransportCapability> get() = delegate.capability
    override val incoming: Flow<Swatch> get() = delegate.incoming

    override suspend fun broadcast(payload: ByteArray): Unit = delegate.broadcast(payload)

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        val budget = maxPayloadBytes
        if (budget != null && payload.size > budget) throw PayloadTooLarge(payload.size, budget, reservedBytes = 0)
        delegate.sendTo(peer, payload)
    }

    override suspend fun close(reason: CloseReason): Unit = delegate.close(reason)

    override fun arrivedFrom(peer: PeerId): Long? = null
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}
