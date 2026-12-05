@file:OptIn(TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The gate's answer to a device under every state of the host's persona cache, against every kind
 * of device that knocks (#4070, step 3). The ProVerif models always give the host its cache, and only
 * know "proven as P" and "refused", so two defects outside that frame passed them: a gate built
 * without the host's cache, and a failed claim answered as an accept. This matrix runs the real gate
 * over both dimensions instead.
 *
 * The world is one persona P: its first key, which endorsed the device, and a revocation of the
 * device by that first key. The host states:
 * - **absent**: a gate built without the host's cache, while the host's own cache holds the
 *   revocation. The column exists only to red: on this head no public path builds such a gate, so
 *   [cachelessGates] is empty and the column has no cells. `DeviceProofGateConstructionTest`
 *   (jvmTest) is what keeps it empty, since common code cannot list constructors.
 * - **cold**: the host has heard nothing of P.
 * - **warm**: the host admitted a device of P and has not heard the revocation.
 * - **stale**: the host has also heard the revocation as news, so what the device presents is
 *   behind what the host holds.
 * - **evicted**: warm, then a second persona admitted past a bound of 1, which evicts P: warm
 *   turned back to cold. P held no revocation, so nothing the host heard was forgotten.
 * - **held**: stale, then the same second persona past the bound; P holds a standing revocation, so
 *   it is never evicted and the revocation stays (#4109). Before that rule this state was evicted's,
 *   and the revoked device withholding the revocation was accepted.
 * - **pinned**: held's history, but the host issued P a pass first, so P is never evicted and the
 *   revocation stays.
 *
 * What the device presents: P's first key with P's graph, and with nothing; the revoked device
 * withholding the revocation, presenting it, and presenting nothing; a stranger claiming P with P's
 * graph; the device claiming no persona.
 *
 * A warm cache is not simply stricter than a cold one. A device whose persona the server holds
 * presents nothing, and the cache decides, so warm accepts what cold refuses there by design. What
 * holds is narrower: every difference from cold is either a revocation the cache holds and the frame
 * lacks, refused, or a graph the cache supplied to an empty frame, accepted.
 *
 * The verdict a server acts on is [answer]'s: [DeviceProofGate.verify], then, for a proof that
 * claims a persona, [DeviceProofGate.judgePersona]. A claim is accepted only as the persona
 * [PersonaVerdict.Proven] names. That function and [cachelessGates] are all that know this head's API.
 */
class DeviceProofGateCacheMatrixTest {
    @Test
    fun everyCellAnswersAsTheTableSays() = runTest {
        val matrix = matrix()
        assertAll(
            *matrix.cells.map { cell ->
                { assertEquals(expected(cell.state, cell.row, matrix.world.p), cell.outcome, "${cell.state} × ${cell.row}: ${cell.raw}") }
            }.toTypedArray(),
        )
    }

    @Test
    fun aRevocationTheHostHoldsIsNeverWithheldIntoAProof() = runTest {
        // Whatever the gate itself was built on: the host heard it, so no gate on this host proves P.
        val matrix = matrix()
        val withheld = matrix.cells.filter { it.row == Row.RevokedWithholds || it.row == Row.RevokedPresentsNothing }
        val heard = withheld.filter { it.hostHoldsRevocation }
        assertAll(
            { assertTrue(heard.map { it.state }.containsAll(listOf(State.Stale, State.Held, State.Pinned)), "the rig: the host holds it in stale, held and pinned, held ${heard.map { it.state }}") },
            *heard.map { cell ->
                { assertNotEquals(Outcome.AcceptedAs(matrix.world.p), cell.outcome, "${cell.state} × ${cell.row}: ${cell.raw}") }
            }.toTypedArray(),
        )
    }

    @Test
    fun aFailedClaimIsNeverAnAccept() = runTest {
        // Not as P, and not as the bare key either: the device asked to be P's, and is not. Refused
        // by the judge, so the claim was judged, not turned away before it.
        val failed = matrix().cells.filter { it.row == Row.FailedClaim || it.row == Row.RevokedPresents }
        assertAll(
            { assertEquals(2 * (State.entries.size - 1) + 2 * cachelessCount, failed.size, "the rig: every state ran both failing rows") },
            *failed.map { cell ->
                { assertEquals(JUDGE_REFUSED, cell.outcome, "${cell.state} × ${cell.row}: ${cell.raw}") }
            }.toTypedArray(),
        )
    }

    @Test
    fun cacheStatesDifferOnlyWhereTheCacheHoldsWhatTheDeviceWithheld() = runTest {
        val matrix = matrix()
        val unexplained = matrix.cells.filter { cell -> !cell.gateCacheHoldsWhatTheFrameLacks && cell.differsFromCold(matrix) }
        val explained = matrix.cells.filter { it.gateCacheHoldsWhatTheFrameLacks }
        assertAll(
            { assertEquals(setOf(State.Warm, State.Stale, State.Held, State.Pinned), explained.map { it.state }.toSet(), "the rig: every warm cache holds something some frame lacks") },
            { assertTrue(explained.any { it.differsFromCold(matrix) }, "the rig: somewhere the cache does change a verdict") },
            { assertEquals(emptyList(), unexplained.map { "${it.state} × ${it.row}: ${it.raw}" }, "differ from cold with nothing withheld") },
        )
    }

    @Test
    fun everyDifferenceFromColdIsARevocationRefusedOrAGraphSupplied() = runTest {
        val matrix = matrix()
        val revocation = matrix.world.revocation.hash
        val p = matrix.world.p
        fun Cell.revocationRefused(): Boolean =
            outcome == JUDGE_REFUSED && gateGraph?.statements?.any { it.hash == revocation } == true && frame.none { it.hash == revocation }
        fun Cell.graphSupplied(): Boolean = outcome == Outcome.AcceptedAs(p) && frame.isEmpty() && gateGraph != null
        val differences = matrix.cells.filter { it.differsFromCold(matrix) }
        val other = differences.filterNot { it.revocationRefused() || it.graphSupplied() }
        assertAll(
            { assertTrue(differences.any { it.revocationRefused() }, "the rig: a cached revocation refused somewhere") },
            { assertTrue(differences.any { it.graphSupplied() }, "the rig: a cached graph accepted an empty frame somewhere") },
            { assertEquals(emptyList(), other.map { "${it.state} × ${it.row}: ${it.raw}, cold ${matrix.at(State.Cold, it.row).raw}" }, "a difference from cold that is neither") },
        )
    }

    @Test
    fun theRigReachesEveryHostState() = runTest {
        val matrix = matrix()
        val revocation = matrix.world.revocation.hash
        fun State.graph(): PersonaGraph? = matrix.caches.getValue(this).graph(matrix.world.p)
        fun State.holds(): Boolean? = graph()?.statements?.any { it.hash == revocation }
        assertAll(
            { assertNull(State.Cold.graph(), "cold holds nothing of P") },
            { assertEquals(false, State.Warm.holds(), "warm holds P without the revocation") },
            { assertEquals(true, State.Stale.holds(), "stale holds the revocation") },
            { assertNull(State.Evicted.graph(), "evicted forgot P") },
            { assertEquals(1, matrix.caches.getValue(State.Evicted).evictions, "and an eviction did it") },
            { assertEquals(true, State.Held.holds(), "held kept the revocation") },
            { assertNotNull(matrix.caches.getValue(State.Held).graph(matrix.world.q.persona), "past the bound, beside Q") },
            { assertEquals(0, matrix.caches.getValue(State.Held).evictions, "with no eviction") },
            { assertEquals(true, State.Pinned.holds(), "pinned kept the revocation") },
            { assertNotNull(matrix.caches.getValue(State.Pinned).graph(matrix.world.q.persona), "past the bound, beside Q") },
            { assertEquals(0, matrix.caches.getValue(State.Pinned).evictions, "with no eviction") },
            { assertTrue(matrix.world.graph.none { it is Revocation }, "the withholding frame lacks the revocation") },
            { assertTrue(matrix.world.whole.any { it.hash == revocation }, "the presenting frame carries it") },
            { assertEquals(State.entries.size - 1 + cachelessCount, matrix.cells.count { it.row == Row.NoClaim }, "every gate answered") },
        )
    }

    /** What the host knows of P when the device knocks. [warm] when the gate's cache holds P. */
    private enum class State(val warm: Boolean) {
        Absent(false),
        Cold(false),
        Warm(true),
        Stale(true),
        Evicted(false),
        Held(true),
        Pinned(true),
    }

    /** Who knocks, claiming P or not, presenting which of P's statements. */
    private enum class Row {
        ValidKey,
        KnownPresentsNothing,
        RevokedWithholds,
        RevokedPresents,
        RevokedPresentsNothing,
        FailedClaim,
        NoClaim,
    }

    /** Where a refusal came from: [DeviceProofGate.verify], or [DeviceProofGate.judgePersona]. */
    private enum class Stage { Verify, Judge }

    /** What a server makes of a device: accepted as a persona, or as itself (`null`), or refused. */
    private sealed interface Outcome {
        data class AcceptedAs(val persona: PersonaId?) : Outcome

        data class Refused(val at: Stage) : Outcome
    }

    /** [outcome], with [raw], the gate's own verdicts, kept for the failure message. */
    private class Answer(val outcome: Outcome, val raw: String)

    private class Cell(
        val state: State,
        val row: Row,
        val answer: Answer,
        /** The persona statements the device sent after its proof. */
        val frame: List<PersonaStatement>,
        /** The graph of P in the cache the gate reads, or `null` when it holds none or has no cache. */
        val gateGraph: PersonaGraph?,
        /** Whether the host's own cache, the one its rooms keep, holds the revocation. */
        val hostHoldsRevocation: Boolean,
    ) {
        val outcome: Outcome get() = answer.outcome
        val raw: String get() = answer.raw

        /**
         * Whether the gate's cache holds a statement of P the frame lacks. A proof that claims no
         * persona has no frame to withhold from: nothing of P is judged.
         */
        val gateCacheHoldsWhatTheFrameLacks: Boolean
            get() = row != Row.NoClaim && gateGraph?.let { g -> (g.statements + g.held).any { s -> frame.none { it.hash == s.hash } } } == true

        fun differsFromCold(matrix: Matrix): Boolean = outcome != matrix.at(State.Cold, row).outcome
    }

    private class Matrix(val world: World, val caches: Map<State, PersonaCache>, val cells: List<Cell>) {
        fun at(state: State, row: Row): Cell = cells.single { it.state == state && it.row == row }
    }

    /** P's statements: [graph] is what every device presents, [whole] adds the revocation. */
    private class World(val inception: Inception, val endorsement: Endorsement, val revocation: Revocation, val q: Inception) {
        val p: PersonaId get() = inception.persona
        val graph: List<PersonaStatement> get() = listOf(inception, endorsement)
        val whole: List<PersonaStatement> get() = graph + revocation
    }

    /**
     * The verdict table. P's first key with P's graph, and a bare key, always pass. An empty frame
     * passes only where the gate's cache holds P, and for the revoked device only where it holds P
     * without the revocation. A withheld revocation passes only where the gate never heard it.
     */
    private fun expected(state: State, row: Row, p: PersonaId): Outcome = when (row) {
        Row.ValidKey -> Outcome.AcceptedAs(p)
        Row.KnownPresentsNothing -> if (state.warm) Outcome.AcceptedAs(p) else JUDGE_REFUSED
        Row.RevokedWithholds -> if (state == State.Stale || state == State.Held || state == State.Pinned || state == State.Absent) JUDGE_REFUSED else Outcome.AcceptedAs(p)
        Row.RevokedPresentsNothing -> if (state == State.Warm) Outcome.AcceptedAs(p) else JUDGE_REFUSED
        Row.RevokedPresents, Row.FailedClaim -> JUDGE_REFUSED
        Row.NoClaim -> Outcome.AcceptedAs(null)
    }

    private suspend fun TestScope.matrix(): Matrix {
        val server = fakeKeyStore(SERVER)
        val wall = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(T + testScheduler.currentTime)
        }
        val nonces = ProofNonces.create(1.seconds, ProofNonces.DEFAULT_CAPACITY, testScheduler.timeSource, wall)
        val world = world()
        val caches = State.entries.filter { it != State.Absent }.associateWith { state ->
            PersonaCache.inMemory(bound = 1, server.keyScheme).also { prepare(it, state, world) }
        }
        val stale = caches.getValue(State.Stale)
        val gates: List<Triple<State, DeviceProofGate, PersonaCache?>> =
            caches.map { (state, cache) -> Triple(state, DeviceProofGate(server, RevocationList.inMemory(), cache, setOf(AUDIENCE), nonces, ROOM), cache) } +
                cachelessGates.map { Triple(State.Absent, it(server, nonces), null) }
        val cells = gates.flatMap { (state, gate, gateCache) ->
            Row.entries.map { row ->
                val frame = frame(row, world)
                val proof = proof(row, world.p, nonces.issue())
                val hostCache = gateCache ?: stale
                val hostHolds = hostCache.graph(world.p)?.statements?.any { it.hash == world.revocation.hash } == true
                val answer = answer(gate, proof, frame, wall.now().toEpochMilliseconds())
                Cell(state, row, answer, frame, gateCache?.graph(world.p), hostHolds)
            }
        }
        return Matrix(world, caches, cells)
    }

    /** Brings [cache] to [state], as a host does by admitting devices and hearing news. */
    private suspend fun prepare(cache: PersonaCache, state: State, world: World) {
        suspend fun admitP() = assertNotNull(cache.merge(world.p, world.graph, presenterAdmitted = true, now = 0), "the rig: P is cached")
        suspend fun hearRevocation() = assertNotNull(cache.merge(world.p, listOf(world.revocation), presenterAdmitted = false, now = 0), "the rig: the news merged")
        suspend fun admitQ() = assertNotNull(cache.merge(world.q.persona, listOf(world.q), presenterAdmitted = true, now = 0), "the rig: Q is cached")
        when (state) {
            State.Absent, State.Cold -> Unit
            State.Warm -> admitP()
            State.Stale -> {
                admitP()
                hearRevocation()
            }
            State.Evicted -> {
                admitP()
                admitQ()
            }
            State.Held -> {
                admitP()
                hearRevocation()
                admitQ()
            }
            State.Pinned -> {
                cache.recordPassIssuedTo(world.p, Grant.NO_EXPIRY)
                admitP()
                hearRevocation()
                admitQ()
            }
        }
    }

    private suspend fun world(): World {
        val first = Graphs.key(P_FIRST)
        val inception = Graphs.incept(P_FIRST)
        val p = inception.persona
        val endorsement = Graphs.endorse(p, first, Graphs.device(first, inception), DEVICE_KEY)
        val revocation = Graphs.revoke(p, first, Graphs.device(first, endorsement), DEVICE_KEY)
        return World(inception, endorsement, revocation, Graphs.incept(Q_FIRST))
    }

    private fun frame(row: Row, world: World): List<PersonaStatement> = when (row) {
        Row.ValidKey, Row.RevokedWithholds, Row.FailedClaim -> world.graph
        Row.RevokedPresents -> world.whole
        Row.KnownPresentsNothing, Row.RevokedPresentsNothing, Row.NoClaim -> emptyList()
    }

    private suspend fun proof(row: Row, p: PersonaId, nonce: ByteArray): ByteArray {
        val signer = when (row) {
            Row.ValidKey, Row.KnownPresentsNothing -> Graphs.key(P_FIRST)
            Row.FailedClaim -> fakeDeviceKey(STRANGER)
            Row.RevokedWithholds, Row.RevokedPresents, Row.RevokedPresentsNothing, Row.NoClaim -> fakeDeviceKey(DEVICE)
        }
        val proof = if (row == Row.NoClaim) DeviceProof.sign(signer, AUDIENCE, RESOURCE, nonce) else DeviceProof.sign(signer, AUDIENCE, RESOURCE, nonce, p)
        return proof.wire
    }

    // ---- What knows this head's API. A positive control on another head changes only these. ----

    /**
     * Every public way to build a gate without the host's [PersonaCache]: none, on this head. This
     * column is fed by hand, so it reds only once someone lists a cacheless path here;
     * `DeviceProofGateConstructionTest` is what finds one. #4067's pre-review head `93eac13ffe` lists
     * `{ server, nonces -> DeviceProofGate(server, RevocationList.inMemory(), setOf(AUDIENCE), nonces, ROOM) }`.
     */
    private val cachelessGates: List<(DeviceKeyStore, ProofNonces) -> DeviceProofGate> = emptyList()

    private val cachelessCount: Int get() = cachelessGates.size

    /** What a server makes of [proof] and the persona statements [frame] sent after it. */
    private suspend fun answer(gate: DeviceProofGate, proof: ByteArray, frame: List<PersonaStatement>, now: Long): Answer {
        val verdict = gate.verify(proof, null, RESOURCE, now)
        if (verdict !is DeviceProofVerdict.Proven) return Answer(Outcome.Refused(Stage.Verify), "$verdict")
        if (verdict.claimed == null) return Answer(Outcome.AcceptedAs(null), "$verdict")
        return when (val judged = gate.judgePersona(verdict, frame, now)) {
            is PersonaVerdict.Proven -> Answer(Outcome.AcceptedAs(judged.persona), "$verdict then $judged")
            is PersonaVerdict.Unproven, PersonaVerdict.TooLarge -> Answer(Outcome.Refused(Stage.Judge), "$verdict then $judged")
        }
    }

    private companion object {
        const val SERVER = 0
        const val DEVICE = 1
        const val STRANGER = 2
        val DEVICE_KEY = fakeDidKey(DEVICE)
        const val AUDIENCE = "https://boards.example"
        const val RESOURCE = "/board"
        const val ROOM = "board-1"
        const val P_FIRST = 21
        const val Q_FIRST = 31
        const val T = 1_700_000_000_000L

        /** Every refusal in the table: the claim reached [DeviceProofGate.judgePersona], and it said no. */
        val JUDGE_REFUSED: Outcome = Outcome.Refused(Stage.Judge)
    }
}
