@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)
package us.tractat.kuilt.raft

import kotlinx.serialization.builtins.ByteArraySerializer
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.core.freshPeerId
import us.tractat.kuilt.raft.internal.LeadsAs
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `RaftEngine`'s propose bound must hold back what the `AppendEntries` envelope actually costs, not
 * what a constant says it costs (#2156).
 *
 * The gate admits a command whose *encoded* size fits `budget − reserved`, and everything else — the
 * envelope's five `Long`s, the entry's own `index` / `term`, and its `dedupKey` — rides in `reserved`.
 * Before this, `reserved` was the flat `HEADER_BUDGET` and the bound's soundness was an unstated
 * assumption about it. It was false: a command accepted at exactly the published limit minted a
 * frame *over* the transport budget, dropped at `SeamRaftTransport.sendTo`, never acked, `nextIndex`
 * frozen — the exact wedge the gate exists to prevent, reached **through** the reserve.
 *
 * ### Why a flat number could not be repaired by bounding the ClientId
 *
 * The envelope holds eight `Long`s and CBOR widens each from one byte to nine as the log grows, so
 * the headroom a 256 B reserve leaves an id is not a constant: 125 characters on a fresh log, 93 at
 * 1e9 entries, and 61 once every `Long` is at its widest, up to `MAX_PLAUSIBLE_INDEX` /
 * `MAX_PLAUSIBLE_TERM`. And the id is the consumer's: a durable one is whatever it persists, and
 * `ClientId.auto` embeds the consumer's `NodeId`, so it outgrows the reserve for any `NodeId` past 39
 * characters. That is why the fix measures rather than bounds.
 * [aFlatReserveIsStillInsufficientAtThePlausibilityCeiling] keeps the premise under a test rather than
 * in prose — and #2160's short frame tags have already moved it once (the headroom at the ceiling was
 * 11 characters, below the shortest auto id's 23), which is the case for keeping it there.
 *
 * ### What each test holds
 *
 * - [aDurableClientIdAtThePublishedLimitNeverMintsAnOverBudgetFrame] — the behaviour, on the
 *   canonical harness. This is the arm that reddened before the fix.
 * - [theChargedReserveCoversTheWorstCaseEnvelopeItStandsFor] — the arithmetic, against an
 *   **independently constructed** envelope. The test builds the frame from [RaftMessage] itself; it
 *   never asks the engine what it reserved and then checks that against itself.
 * - [theEnvelopeOverheadIsAdditiveInTheCommand] — the property the fix's *cheapness* rests on.
 * - [aFlatReserveIsStillInsufficientAtThePlausibilityCeiling] — the premise the fix exists for.
 */
class ProposeEnvelopeReserveTest {

    /**
     * `RaftEngine.HEADER_BUDGET`, restated by value — the engine's copy is `private` to its
     * companion. Same direction of coupling as [ProposePayloadBudgetTest]: a test that read the
     * constant would agree with the engine by construction and assert nothing about *which* number
     * it is. Since the fix this is the published **floor**, not the reserve.
     */
    private val headerBudget = 256

    /** A transport budget comfortably above [headerBudget], as in [ProposePayloadBudgetTest]. */
    private val budget = 1024

    /**
     * The engine's own plausibility ceiling for a term and an index (`RaftEngine.MAX_PLAUSIBLE_TERM`
     * / `MAX_PLAUSIBLE_INDEX`, both `1L shl 60`), restated by value for the same reason as
     * [headerBudget]. Anything above it the engine refuses outright, so it is the top of the range
     * the reserve has to cover — not a hypothetical.
     */
    private val plausibleCeiling = 1L shl 60

    /**
     * The engine's own codec, not a bare `Cbor`.
     *
     * This used to be `Cbor`, on the argument that the engine's instance differed only by
     * `ignoreUnknownKeys`, a *decoding* option. #2160 falsified that: `alwaysUseByteString` is an
     * **encoding** option, and a bare `Cbor` would measure an envelope around a command framed as an
     * array of integers while the engine reserves against one framed as a byte string. The frames
     * are the same size either way — the command is empty in every probe here — but the identity
     * [theEnvelopeOverheadIsAdditiveInTheCommand] asserts is not, and neither is
     * [commandOfWireSize]'s arithmetic.
     */
    private val cbor = raftCbor

    private fun wireBytes(command: ByteArray): Int =
        cbor.encodeToByteArray(ByteArraySerializer(), command).size

    /** The frame one proposed entry produces, built here rather than obtained from the engine. */
    private fun frameBytes(
        clientId: String?,
        index: Long,
        term: Long,
        round: Long,
        requestId: Long,
        command: ByteArray,
    ): Int {
        val frame: RaftMessage = RaftMessage.AppendEntries(
            term = term,
            prevLogIndex = index - 1,
            prevLogTerm = term,
            entries = listOf(
                LogEntry(
                    index = index,
                    term = term,
                    command = command,
                    dedupKey = clientId?.let { DedupKey(ClientId(it), requestId) },
                ),
            ),
            leaderCommit = index - 1,
            round = round,
            ct = LeadsAs.CaretakerOfAGroupThatWaits.ct,
        )
        return cbor.encodeToByteArray(RaftMessage.serializer(), frame).size
    }

    /** What that frame costs *beyond* its command — the quantity the engine holds back. */
    private fun envelopeOverhead(clientId: String?, index: Long, term: Long, round: Long, requestId: Long): Int {
        val empty = ByteArray(0)
        return frameBytes(clientId, index, term, round, requestId, empty) - wireBytes(empty)
    }

    /** The widest envelope this node can ever produce — what the engine's probe stands for. */
    private fun worstCaseOverhead(clientId: String) =
        envelopeOverhead(clientId, plausibleCeiling, plausibleCeiling, Long.MAX_VALUE, Long.MAX_VALUE)

    /**
     * A command of exactly [wire] encoded bytes — copied from [ProposePayloadBudgetTest] so both
     * suites sit the propose on the same edge. Found by walking down from `wire - 1` rather than
     * computed: since #2160 the raw→wire relation is a CBOR byte-string header stepping 1/2/3/5 with
     * the length, and a test that modelled it would agree with a model of the codec rather than with
     * the codec.
     */
    private fun commandOfWireSize(wire: Int): ByteArray {
        for (raw in (wire - 1) downTo maxOf(0, wire - 8)) {
            val candidate = ByteArray(raw) { if (it % 2 == 0) 0x7F else 0 }
            if (wireBytes(candidate) == wire) return candidate
        }
        error("no command encodes to exactly $wire wire bytes")
    }

    /**
     * A `ClientIdentity.Durable` id long enough to outrun a flat 256 B reserve even on a young log.
     *
     * 160 characters — a tenant-scoped token wrapping a uuid and a routing path. It was 96 until
     * #2160's short frame tags took 55 B off every `AppendEntries`: at 96 the narrowest envelope
     * around it fell to 216 B, inside the flat reserve, and the behaviour arm below stopped reddening
     * on the flat-reserve engine it exists to catch — green, and measuring nothing, with no test
     * saying so. The arm now asserts that precondition itself, so the next envelope change reds the
     * rig instead of quietly retiring the arm.
     */
    private val durableId = (
        "tenant-7f3a9c21:client-0f8e1d4b-6a52-4c9e-b1d7-3e8a5f2c0946:shard-11-writer:" +
            "route/eu-west-2/az-c/rack-17/host-0042/process-3/lane-writer"
        ).padEnd(160, 'z')

    /**
     * The behaviour: at the limit the engine publishes, nothing it mints exceeds the transport it was
     * told about, and the leader keeps its term.
     *
     * ### What proves the rig fired
     *
     * `awaitCommit(1L)` — the leader's §5.4.2 election no-op reaching every voter *at this budget*.
     * It is the precondition, asserted rather than assumed: it proves replication genuinely flows
     * through this transport with this ceiling, so [InMemoryRaftNetwork.overBudget] being empty
     * afterwards is a statement about the propose's own frame and not about a cluster that never sent
     * anything. The list is asserted empty and then cleared, so nothing before the propose can
     * contribute to it.
     *
     * ### Both assertions are fix-agnostic
     *
     * Neither says the propose must succeed, and neither says it must fail — a repaired engine may
     * commit this command or refuse it with a typed [PayloadTooLarge], and both are verdicts a caller
     * can act on. What must not happen is the third outcome, which is what this reddened on before
     * the fix: accepted, minted into a 1046 B frame against a 1024 B budget, retried eight times, and
     * paid for with the leader's term.
     */
    @Test
    fun aDurableClientIdAtThePublishedLimitNeverMintsAnOverBudgetFrame() = raftRunTest {
        val ids = (1..3).map { NodeId("v$it") }
        val cluster = ClusterConfig(voters = ids.toSet())
        // ONE config, shared by all three nodes: its seeded `Random` is a single stream, so each
        // node draws a different election timeout and a leader can actually win. A per-node
        // `fastRaftConfig()` gives every node the same seed, hence identical timeouts and a
        // perpetual split vote (`AlreadyVoted` forever) — see `raftSim`, which shares one this way.
        val config = fastRaftConfig()
        val sim = RaftSimulation(
            nodeIds = ids,
            scope = this,
            nodeScope = backgroundScope,
            maxPayloadBytes = budget,
            nodeFactory = { _, transport, storage, childScope ->
                childScope.raftNode(
                    cluster,
                    transport,
                    storage,
                    config,
                    ClientIdentity.Durable(ClientId(durableId), issuedThrough = 0L),
                )
            },
        )
        val leader = awaitLeader(sim)
        sim.awaitCommit(1L)
        assertTrue(
            sim.network.overBudget.isEmpty(),
            "rig: replication must already flow at this budget, or the emptiness asserted below " +
                "would hold for a cluster that never sent a frame — ${sim.network.overBudget}",
        )
        sim.network.overBudget.clear()
        val narrowest = envelopeOverhead(durableId, index = 1, term = 1, round = 0, requestId = 1)
        assertTrue(
            narrowest > headerBudget,
            "rig: even the narrowest envelope around this ${durableId.length}-character id must outgrow the " +
                "flat $headerBudget B reserve, or an engine that charged only the flat reserve would fit this " +
                "command too and the arm could not tell it from the fix — it costs $narrowest B",
        )

        val command = commandOfWireSize(budget - headerBudget)
        assertEquals(
            budget - headerBudget,
            wireBytes(command),
            "premise: the command must sit exactly ON the published limit, not under it",
        )
        val outcome = runCatchingCancellable { leader.propose(command, requestId = 1L) }
        sim.settle()

        assertAll(
            {
                assertTrue(
                    sim.network.overBudget.isEmpty(),
                    "the engine must never mint a frame larger than the transport it was told " +
                        "about; the ${durableId.length}-character ClientId ate past the reserve: " +
                        "${sim.network.overBudget}",
                )
            },
            {
                assertTrue(
                    outcome.exceptionOrNull() !is LeadershipLostException,
                    "and a propose must end in a verdict the caller can act on, not in the leader " +
                        "losing its term to its own undeliverable frames: ${outcome.exceptionOrNull()}",
                )
            },
        )
    }

    /**
     * The arithmetic: what the engine holds back is at least what the widest envelope it can produce
     * actually costs, and never less than the published floor.
     *
     * The needed figure is an **independent construction** — built here out of [RaftMessage] and
     * [LogEntry] — rather than a re-derivation of the engine's own expression. A reference computed
     * the way the subject computes it asserts `x == x`.
     *
     * The floor half is the other direction, and it is what "published conservatively" means: the
     * enforcement may be *stricter* than [headerBudget] promised, never laxer, so no caller that
     * sized against the old published number is newly surprised by a frame being carried when it
     * expected a refusal.
     */
    @Test
    fun theChargedReserveCoversTheWorstCaseEnvelopeItStandsFor() = raftRunTest {
        val ids = (1..3).map { NodeId("v$it") }
        val cluster = ClusterConfig(voters = ids.toSet())
        val config = fastRaftConfig()
        val sim = RaftSimulation(
            nodeIds = ids,
            scope = this,
            nodeScope = backgroundScope,
            maxPayloadBytes = budget,
            nodeFactory = { _, transport, storage, childScope ->
                childScope.raftNode(
                    cluster,
                    transport,
                    storage,
                    config,
                    ClientIdentity.Durable(ClientId(durableId), issuedThrough = 0L),
                )
            },
        )
        val leader = awaitLeader(sim)
        // A command far past any plausible limit, so the refusal reports the engine's own arithmetic
        // rather than being sized against a number this test picked.
        val refusal = assertFailsWith<PayloadTooLarge> { leader.propose(ByteArray(budget), requestId = 1L) }
        val needed = worstCaseOverhead(durableId)

        assertAll(
            {
                assertTrue(
                    refusal.reservedBytes >= needed,
                    "the reserve the engine charges (${refusal.reservedBytes} B) must cover the " +
                        "widest envelope it can mint around a ${durableId.length}-character " +
                        "ClientId ($needed B)",
                )
            },
            {
                assertTrue(
                    refusal.reservedBytes >= headerBudget,
                    "and must never undercut the published floor: ${refusal.reservedBytes} B " +
                        "< $headerBudget B",
                )
            },
            {
                assertEquals(
                    budget,
                    refusal.budgetBytes + refusal.reservedBytes,
                    "the limit and the reserve partition the transport's whole budget",
                )
            },
        )
    }

    /**
     * The property the fix's cheapness rests on: the envelope's cost does not depend on the command's
     * size, so the engine's probe may encode an **empty** command and add the command's own measured
     * cost — `O(|clientId|)` rather than a second `O(payload)` encode.
     *
     * True because CBOR is definite in structure and indefinite in array length here: every enclosing
     * map/array header is a function of element *count*, and the only payload-sized header is the
     * command's own byte-string header, which the gate measures separately. Asserted rather than reasoned, across
     * three payload sizes and both a short and a long id, because if it ever stops holding the probe
     * silently under-measures and the bound goes quietly unsound again.
     */
    @Test
    fun theEnvelopeOverheadIsAdditiveInTheCommand() {
        val checks: List<() -> Unit> = listOf("a", durableId).flatMap { id ->
            listOf(0, 1, 100, 5_000).map { size ->
                {
                    val command = ByteArray(size) { 0x7F }
                    val overhead = worstCaseOverhead(id)
                    val frame = frameBytes(
                        id, plausibleCeiling, plausibleCeiling, Long.MAX_VALUE, Long.MAX_VALUE, command,
                    )
                    assertEquals(
                        overhead + wireBytes(command),
                        frame,
                        "id=${id.length} chars, command=$size B: the envelope must cost the same " +
                            "whatever the command's size, or the empty-command probe under-measures",
                    )
                }
            }
        }
        assertAll(*checks.toTypedArray())
    }

    /**
     * The premise the engine's **probe** rests on: every incarnation of an auto id encodes to the
     * same width, so a probe captured once at construction stands for an id that may be re-minted
     * later.
     *
     * `RaftEngine.clientIdProbe` is captured from `myClientId` at construction and never refreshed —
     * deliberately, because `myClientId` is a `var` mutated on the actor loop and the propose gate
     * runs on the caller's coroutine, so re-reading it would be a data race. That is sound only
     * because *width* is invariant, and width invariance has two halves:
     *
     * - **Durable** — the id is never reassigned at all. `RaftEngine.detectCollision` throws
     *   `ClientIdCollisionException` rather than re-minting, pinned by
     *   [RaftEngineDedupIntegrationTest].
     * - **Auto** — the id *is* re-minted, as `"auto:" + selfId + "-" + 16 hex` over an immutable
     *   `selfId`. Nothing pinned that the hex tail is fixed-width, and it is fixed-width only
     *   because `ClientId.auto` calls `padStart(2, '0')` on each of eight bytes. **Dropping that
     *   `padStart` is a plausible tidy-up that would silently break this fix**: a byte below `0x10`
     *   would render as one character, so a re-mint could come out *wider* than the probe captured,
     *   the reserve would under-measure, and #2156's wedge would return with every test still green.
     *   `DedupKey.autoFamily` would misparse too, but only by luck of the seed — it is not a
     *   dependable red.
     *
     * Measured in the probe's own units (the envelope overhead) rather than in characters, since
     * that is the quantity the fix actually depends on. 256 seeds: a dropped `padStart` makes about
     * 40% of ids short, so a single short draw is essentially certain to appear.
     *
     * This is a **different** premise from
     * [aFlatReserveIsStillInsufficientAtThePlausibilityCeiling], which guards the envelope's *size*.
     * That one going green would mean the fix is unnecessary; this one going red means the fix is
     * unsound.
     */
    @Test
    fun everyAutoIncarnationEncodesToTheSameEnvelopeWidth() {
        val nodeId = NodeId("dc1-rack2-host3")
        val widths = (1..256).map { seed ->
            worstCaseOverhead(ClientId.auto(nodeId, Random(seed)).value)
        }
        assertEquals(
            1,
            widths.toSet().size,
            "an auto id must encode to one width on every incarnation, or RaftEngine's " +
                "construction-time probe under-measures a later re-mint (#2156): saw " +
                "${widths.toSet().sorted()}",
        )
    }

    /** A `PeerId` that kuilt makes by itself is a UUID, and most apps use it as their `NodeId`. So "the limit less 256" is right for them. */
    @Test
    fun theFlatReserveCoversTheAutoIdOfAUuid() {
        val id = ClientId.auto(NodeId(freshPeerId().value), Random(1)).value
        assertEquals(58, id.length)
        assertTrue(worstCaseOverhead(id) <= headerBudget, "${worstCaseOverhead(id)} B")
    }

    /**
     * The premise the measured enforcement exists for — kept under a test so it cannot quietly stop
     * being true.
     *
     * If this ever reds, the envelope shrank (a dropped field, say) far enough that a flat
     * [headerBudget] covers it again at the top of the admitted range, and
     * `checkProposeFitsTransport`'s measurement could be reconsidered — so the red is an instruction
     * to revisit #2156, not a defect.
     *
     * **It has moved once, and this arm was re-scoped rather than deleted.** #2160's byte-string
     * framing did not move it — the overhead is `frame(empty) − wire(empty)`, and that change moves
     * both terms by the same byte. #2160's short frame tags did: they took 55 B off every
     * `AppendEntries`, so `ClientId.auto`'s **shortest possible** form, `"auto:" + a one-character
     * NodeId + "-" + 16 hex`, fell from 268 B to 213 B at the ceiling (217 B since #4572) — inside the flat reserve. That
     * was this arm's id, and it was the sharpest statement of the refutation, because no
     * consumer-supplied value was involved. It no longer refutes anything.
     *
     * What still holds is the weaker, and still sufficient, statement: **an id the API admits can
     * outgrow the flat reserve**, so no flat number is a bound. Both kinds do. A durable id is
     * whatever the consumer persists, and an auto id is `"auto:" + NodeId + "-" + 16 hex`, whose
     * `NodeId` is the consumer's too — the flat reserve now covers an auto id only for a `NodeId` of
     * at most 39 characters at the ceiling. The arm pins one of each past it: this suite's own
     * durable id, and the auto id a Kubernetes StatefulSet's DNS name produces.
     */
    @Test
    fun aFlatReserveIsStillInsufficientAtThePlausibilityCeiling() {
        val statefulSetAutoId = ClientId.auto(NodeId("raft-2.raft-headless.consensus.svc.cluster.local:7000"), Random(1)).value
        assertAll(
            {
                assertTrue(
                    worstCaseOverhead(durableId) > headerBudget,
                    "a ${durableId.length}-character durable ClientId costs ${worstCaseOverhead(durableId)} B " +
                        "at the plausibility ceiling, and the flat reserve is $headerBudget B — if this is no " +
                        "longer true, the measured enforcement in checkProposeFitsTransport can be reconsidered (#2156)",
                )
            },
            {
                assertTrue(
                    worstCaseOverhead(statefulSetAutoId) > headerBudget,
                    "the ${statefulSetAutoId.length}-character auto id minted for a StatefulSet NodeId costs " +
                        "${worstCaseOverhead(statefulSetAutoId)} B at the ceiling against a $headerBudget B flat " +
                        "reserve — the library's own id, outgrowing it for an ordinary NodeId",
                )
            },
        )
    }
}
