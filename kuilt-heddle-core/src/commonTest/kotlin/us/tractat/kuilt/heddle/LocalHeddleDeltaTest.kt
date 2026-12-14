package us.tractat.kuilt.heddle

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import us.tractat.kuilt.heddle.Topology.Group
import us.tractat.kuilt.heddle.Topology.Lane
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [LocalHeddleDelta]'s format and its refusals (#4162). The contract over random histories is
 * [LocalHeddleDeltaPropertyTest]'s; here the encoding is pinned by goldens, a newer format and a
 * mismatched full copy are refused by name, and the size a delta saves is measured.
 */
class LocalHeddleDeltaTest {

    private val policy = LocalPolicy(defaultReservation = 1L)
    private val pair = Topology("root", listOf(Lane("a"), Lane("b")))
    private val a = pair.groupId("a")
    private val b = pair.groupId("b")
    private val three = Topology(
        "root",
        listOf(Lane("a"), Lane("b", Weight.of(2)), Lane("c"), Group("t", Weight.ONE, emptyList(), template = Topology.ChildTemplate(Weight.ONE))),
    )
    private val c = three.groupId("c")

    private fun decoded(text: String): LocalHeddleSnapshot =
        assertIs<RestoreResult.Restored>(LocalHeddle.decode(text, Json), "decode").snapshot

    private fun encode(snapshot: LocalHeddleSnapshot): String = Json.encodeToString(LocalHeddleSnapshot.serializer(), snapshot)

    private fun encode(delta: LocalHeddleDelta): String = Json.encodeToString(LocalHeddleDelta.serializer(), delta)

    /**
     * The golden scenario: [GOLDEN_FORMAT_1]'s engine restored under epoch 1, then one lease
     * completed and the other extended; a reload that reweights `b`, moving its lease onto a new
     * edge, adds lane `c` and a group `t` with a template; a child `p` attached under `t`, served
     * and detached, so the detach's swap forgets its edge; and one pick. Every part of the snapshot
     * moves, and the ledger and the wake memory lose keys as well as gaining them.
     */
    private fun goldenScenario(): LocalHeddle {
        val h = LocalHeddle.restore(decoded(GOLDEN_FORMAT_1), policy, epoch = 1L)
        h.complete(LeaseId(0L, 50L), actualCost = 1L, waiting = setOf(b))
        h.extend(LeaseId(0L, 51L), amount = 2L, waiting = setOf(a, b))
        h.apply(three, generation = 1L)
        h.attach(listOf("t"), "p", generation = 2L)
        val p = three.attachedChildId(listOf("t"), "p")
        h.complete(h.lease(setOf(p), startedAt = 200L).id, actualCost = 1L, waiting = emptySet())
        h.detach(listOf("t"), "p")
        h.lease(setOf(a, b, c), startedAt = 300L)
        return h
    }

    /**
     * The delta this release writes is pinned: the scenario's delta against [GOLDEN_FORMAT_1]
     * encodes to [GOLDEN_DELTA_FORMAT_1] byte for byte. It moves when the engine's run of the
     * scenario moves, as [GOLDEN_FORMAT_1_RICH] does; the bytes a release must keep reading are
     * pinned by [aGoldenDeltaDecodesAgainstItsFullCopy], which is never edited to pass.
     */
    @Test
    fun theScenarioWritesTheGoldenDelta() {
        val h = goldenScenario()
        val text = encode(h.persistSince(decoded(GOLDEN_FORMAT_1)))
        assertAll(
            { assertEquals(GOLDEN_DELTA_FORMAT_1, text, "delta format 1 changed; the encoding is now:\n$text\n") },
            { assertEquals(decoded(GOLDEN_DELTA_FORMAT_1_RESULT), h.persist(), "the scenario's own state is the golden's result") },
        )
    }

    /**
     * Delta format 1's bytes keep their meaning: [GOLDEN_DELTA_FORMAT_1] applied to its full copy,
     * [GOLDEN_FORMAT_1], is the snapshot [GOLDEN_DELTA_FORMAT_1_RESULT], and the engine restored from
     * it runs. The rig: the golden changes each part of the snapshot, and removes keys as well as
     * putting them, so each part's encoding is read here.
     */
    @Test
    fun aGoldenDeltaDecodesAgainstItsFullCopy() {
        val full = decoded(GOLDEN_FORMAT_1)
        val delta = Json.decodeFromString(LocalHeddleDelta.serializer(), GOLDEN_DELTA_FORMAT_1).state
        val out = LocalHeddle.decodeDelta(full, GOLDEN_DELTA_FORMAT_1, Json)
        val rebuilt = assertIs<RestoreResult.Restored>(out, "decodeDelta: $out").snapshot
        assertAll(
            { assertEquals(GOLDEN_DELTA_FORMAT_1_RESULT, encode(rebuilt)) },
            { assertEquals(DeltaBaseFormat1(epoch = 0L, digest = GOLDEN_FORMAT_1_DIGEST), delta.base, "the rig: it names its full copy") },
            { assertTrue(delta.ledger != LedgerDeltaFormat1(), "the rig: the ledger moved") },
            { assertTrue(delta.allocatorMemory.served.remove.isNotEmpty(), "the rig: a key the full copy held is removed") },
            { assertTrue(delta.ledger.forgotten != null, "the rig: the forgotten fold moved") },
            { assertTrue(delta.allocatorMemory != MemoryDeltaFormat1(), "the rig: the wake memory moved") },
            { assertTrue(delta.leases.put.isNotEmpty() && delta.leases.remove.isNotEmpty(), "the rig: leases opened and closed") },
            { assertTrue(delta.lastApplied != null, "the rig: the topology moved") },
            { assertEquals(2, LocalHeddle.restore(rebuilt, policy, epoch = 2L).persist().leases.size) },
        )
    }

    /** The same delta in CBOR, both ways: the JSON golden's delta encodes to [GOLDEN_DELTA_FORMAT_1_CBOR], and that decodes to it. */
    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun theGoldenDeltaInCbor() {
        val full = decoded(GOLDEN_FORMAT_1)
        val delta = Json.decodeFromString(LocalHeddleDelta.serializer(), GOLDEN_DELTA_FORMAT_1)
        val hex = hexOf(Cbor.encodeToByteArray(LocalHeddleDelta.serializer(), delta))
        assertAll(
            { assertEquals(GOLDEN_DELTA_FORMAT_1_CBOR, hex, "delta format 1 changed in CBOR; the encoding is now:\n$hex\n") },
            { assertEquals(LocalHeddle.decodeDelta(full, GOLDEN_DELTA_FORMAT_1, Json), LocalHeddle.decodeDelta(full, bytesOf(GOLDEN_DELTA_FORMAT_1_CBOR), Cbor)) },
        )
    }

    /** A delta of a format this release does not read is refused by name, before its state is read. */
    @Test
    fun aNewerDeltaFormatIsRefusedByName() {
        val full = decoded(GOLDEN_FORMAT_1)
        check(GOLDEN_DELTA_FORMAT_1.startsWith("[1,")) { "the rig: the golden is format 1" }
        assertAll(
            {
                assertEquals(
                    RestoreResult.UnsupportedVersion(2, listOf(1)),
                    LocalHeddle.decodeDelta(full, "[2," + GOLDEN_DELTA_FORMAT_1.removePrefix("[1,"), Json),
                )
            },
            { assertEquals(RestoreResult.UnsupportedVersion(2, listOf(1)), LocalHeddle.decodeDelta(full, "[2,\"anything\"]", Json)) },
            { assertEquals(listOf(1), LocalHeddleDelta.SUPPORTED_FORMAT_VERSIONS) },
        )
    }

    /**
     * Applied to a full copy it was not taken against, a delta that removes what that copy lacks,
     * or puts what it already holds, is refused as corrupt, and so is a malformed envelope. The
     * control: the same bytes against their own full copy restore.
     */
    @Test
    fun aMismatchedFullCopyOrAMalformedEnvelopeIsCorrupt() {
        val full = decoded(GOLDEN_FORMAT_1)
        val rebuilt = (LocalHeddle.decodeDelta(full, GOLDEN_DELTA_FORMAT_1, Json) as RestoreResult.Restored).snapshot
        val againstItsResult = LocalHeddle.decodeDelta(rebuilt, GOLDEN_DELTA_FORMAT_1, Json)
        val pastState = GOLDEN_DELTA_FORMAT_1.dropLast(1) + ",1]"
        assertAll(
            { assertIs<RestoreResult.Restored>(LocalHeddle.decodeDelta(full, GOLDEN_DELTA_FORMAT_1, Json), "the control") },
            { assertTrue(againstItsResult is RestoreResult.Corrupt && "another full copy" in againstItsResult.reason, "got $againstItsResult") },
            {
                val out = LocalHeddle.decodeDelta(full, pastState, Json)
                assertTrue(out is RestoreResult.Corrupt && "past its state" in out.reason, "got $out")
            },
            {
                val out = LocalHeddle.decodeDelta(full, "[1]", Json)
                assertTrue(out is RestoreResult.Corrupt && "a delta of format 1 has no state" in out.reason, "got $out")
            },
        )
    }

    /**
     * The digest a delta names its full copy by is pinned: [GOLDEN_FORMAT_1]'s, on every target. A
     * change to it is a change to what every stored delta names, and needs a new delta format.
     */
    @Test
    fun theGoldenFullCopyHasAPinnedDigest() {
        val full = decoded(GOLDEN_FORMAT_1)
        assertAll(
            { assertEquals(GOLDEN_FORMAT_1_DIGEST, full.digest, "the digest is now ${full.digest}") },
            { assertEquals(full.digest, decoded(encode(full)).digest, "a full copy read back from storage names itself alike") },
            { assertTrue(full.digest != decoded(GOLDEN_DELTA_FORMAT_1_RESULT).digest, "another snapshot, another digest") },
        )
    }

    /**
     * A delta paired with a full copy it was not taken against is refused, as the reviews of #4162
     * found it was not before deltas named their base: the engine's previous full copy, its full
     * copy from before a restart, and, for an empty delta, another engine's. Each control applies.
     */
    @Test
    fun aDeltaAgainstAnotherFullCopyIsRefused() {
        val h = LocalHeddle.bootWhole(pair, policy, epoch = 0L)
        h.reconcileCapacity(2L)
        val previous = h.persist()
        h.lease(setOf(a, b), startedAt = 1L)
        val latest = h.persist()
        h.lease(setOf(a, b), startedAt = 2L)
        val delta = encode(h.persistSince(latest))

        val restarted = LocalHeddle.restore(latest, policy, epoch = 1L)
        val afterRestart = restarted.persist()
        restarted.lease(setOf(a, b), startedAt = 3L)
        val crossRestart = encode(restarted.persistSince(afterRestart))

        val empty = encode(h.persistSince(h.persist()))
        val other = Topology("other", listOf(Lane("x"), Lane("y")))
        val stranger = LocalHeddle.bootWhole(other, policy, epoch = 0L).also { e ->
            e.reconcileCapacity(3L)
            repeat(3) { e.lease(setOf(other.groupId("x"), other.groupId("y")), startedAt = it.toLong()) }
        }.persist()

        fun refused(out: RestoreResult) = out is RestoreResult.Corrupt && "another full copy" in out.reason
        assertAll(
            { assertIs<RestoreResult.Restored>(LocalHeddle.decodeDelta(latest, delta, Json), "the control: its own full copy") },
            { assertTrue(refused(LocalHeddle.decodeDelta(previous, delta, Json)), "the previous full copy") },
            { assertIs<RestoreResult.Restored>(LocalHeddle.decodeDelta(afterRestart, crossRestart, Json), "the control: after the restart") },
            {
                val out = LocalHeddle.decodeDelta(latest, crossRestart, Json)
                assertTrue(out is RestoreResult.Corrupt && "epoch 1" in out.reason, "the full copy from before the restart: $out")
            },
            { assertIs<RestoreResult.Restored>(LocalHeddle.decodeDelta(h.persist(), empty, Json), "the control: the empty delta's own") },
            { assertTrue(refused(LocalHeddle.decodeDelta(stranger, empty, Json)), "an empty delta onto another engine") },
            { assertTrue(refused(LocalHeddle.decodeDelta(latest, empty, Json)), "an empty delta onto an earlier full copy") },
        )
    }

    /** Nothing changed since the full copy: the delta holds only its base, the epoch and the capacity, and applies as the identity. */
    @Test
    fun anEmptyDeltaIsTheIdentity() {
        val h = LocalHeddle.restore(decoded(GOLDEN_FORMAT_1), policy, epoch = 1L)
        val full = h.persist()
        val delta = h.persistSince(full)
        assertAll(
            { assertEquals("""[1,{"base":{"epoch":1,"digest":${full.digest}},"epoch":1,"totalSlots":2}]""", encode(delta)) },
            { assertEquals(full, delta.applyTo(full)) },
            { assertEquals(full, LocalHeddle.decodeDelta(full, encode(delta), Json).let { (it as RestoreResult.Restored).snapshot }) },
        )
    }

    /**
     * What a delta saves, on a tree of a realistic size: eight groups of six lanes, every lane
     * served, four slots and a lease open under each. The full copy is measured against the delta
     * one acquire makes, and against the delta after ten more calls. The numbers are printed for
     * the record; the assertion is only that one call's delta is a small fraction of the whole.
     */
    @Test
    fun aDeltaIsSmallBesideTheFullCopy() {
        val tree = Topology("root", (1..8).map { g -> Group("g$g", Weight.of(1L + g % 3), (1..6).map { l -> Lane("l$l", Weight.of(1L + l % 2)) }) })
        val leaves = (1..8).flatMap { g -> (1..6).map { l -> tree.groupId("g$g", "l$l") } }
        val h = LocalHeddle.bootWhole(tree, LocalPolicy(defaultReservation = 2L), epoch = 0L)
        h.reconcileCapacity(4L)
        var clock = 0L
        repeat(3) { leaves.forEach { leaf -> h.complete(h.lease(setOf(leaf), reservation = 2L, startedAt = clock++).id, 2L, waiting = emptySet()) } }
        val open = (0 until 4).map { h.lease(leaves.toSet(), reservation = 2L, startedAt = clock++) }
        check(open.size == 4)

        val full = h.persist()
        val fullBytes = encode(full).length
        val picked = h.lease(leaves.toSet(), reservation = 2L, startedAt = clock++)
        val oneCall = encode(h.persistSince(full)).length
        repeat(5) {
            val lease = h.lease(leaves.toSet(), reservation = 2L, startedAt = clock++)
            h.complete(lease.id, 3L, waiting = leaves.toSet())
        }
        val elevenCalls = encode(h.persistSince(full)).length
        println("DELTA-SIZE full=$fullBytes oneCall=$oneCall elevenCalls=$elevenCalls picked=${picked.leaf.value}")
        assertAll(
            { assertTrue(fullBytes > 20_000, "the rig: a full copy of realistic size, was $fullBytes") },
            { assertTrue(oneCall * 10 < fullBytes, "one call's delta, $oneCall, is under a tenth of the full copy, $fullBytes") },
            { assertTrue(elevenCalls < fullBytes, "eleven calls' delta, $elevenCalls, is under the full copy, $fullBytes") },
        )
    }

    private fun hexOf(bytes: ByteArray): String = bytes.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun bytesOf(hex: String): ByteArray = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
}
