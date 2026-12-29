package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * The statements that change a persona after its inception: endorsement, revocation, amendment,
 * retirement and abandoned. Each refusal sits beside a control of the same shape that decodes, so a
 * decoder refusing everything fails.
 *
 * The golden vectors were computed by an independent Python script from the layout rules (the
 * plan's § Plan decisions and the codec's KDoc), `hashlib.sha256` for the hashes, and never from the
 * encoder under test. Every device-signed vector shares one causal block: dot `(G, 2)`, prev
 * `0x44…`, and a context of `(EVEN, 0, 0x33…)` then `(G, 1, 0x44…)`, sorted by point.
 */
class PersonaStatementsTest {
    // wire vectors: persona statements
    @Test
    fun endorsementGoldenVector() = runTest {
        val statement = Endorsement.signed(PERSONA, DEVICE_CAUSAL, OTHER_KEY, SEALING_KEY, DeviceRank.Trusted, listOf(FIXED_G))
        val decoded = assertGolden(statement, ENDORSE_LAYOUT, "c67be4bdb761a4c6d1948cc0d68dfaab5089d2b2c6d2159dd549f01d1d764476", GENERATOR_COMPRESSED_HEX)
        val endorsement = assertIs<Endorsement>(decoded)
        assertAll(
            { assertEquals(OTHER_KEY, endorsement.key) },
            { assertEquals(SEALING_KEY, endorsement.sealingKey) },
            { assertEquals(DeviceRank.Trusted, endorsement.rank) },
        )
    }

    @Test
    fun revocationGoldenVector() = runTest {
        // keep is given out of order and sorted by point: EVEN (0x02…) before THIRD (0x03…).
        val statement = Revocation.signed(PERSONA, DEVICE_CAUSAL, OTHER_KEY, listOf(THIRD_KEY, EVEN_KEY), listOf(FIXED_G))
        val decoded = assertGolden(statement, REVOKE_LAYOUT, "1adbf805a6f785ba13f3dbfaa40d5478e2b97aa2b2d364c4d894494e9d846473", GENERATOR_COMPRESSED_HEX)
        val revocation = assertIs<Revocation>(decoded)
        assertAll(
            { assertEquals(OTHER_KEY, revocation.key) },
            { assertEquals(listOf(EVEN_KEY, THIRD_KEY), revocation.keep) },
        )
    }

    @Test
    fun recoverySignedRevocationGoldenVector() = runTest {
        // A recovery method has no counter: causal tag 0x02, the signer, and a context; no dot, no prev.
        val causal = CausalFields.Recovery(EVEN_KEY, listOf(ContextEntry(GENERATOR_KEY.replica, 2, hash(0x55))))
        val statement = Revocation.signed(PERSONA, causal, GENERATOR_KEY, emptyList(), listOf(FIXED_EVEN))
        val decoded = assertGolden(
            statement,
            "00146b75696c742f706572736f6e612d7265766f6b6501" + PERSONA_FIELD +
                "000102" + "0021" + EVEN_POINT_HEX + "0049" + GENERATOR_COMPRESSED_HEX + "0000000000000002" + "55".repeat(32) +
                "0021" + GENERATOR_COMPRESSED_HEX + "0000",
            "16bdfa66a3dc718bac9198883cd4ef6947cc427fd98fd272837baeea5d58cd89",
            EVEN_POINT_HEX,
        )
        val revocation = assertIs<Revocation>(decoded)
        assertAll(
            { assertIs<CausalFields.Recovery>(revocation.causal) },
            { assertEquals(causal, revocation.causal) },
            { assertEquals(EVEN_KEY, revocation.proposer) },
            { assertEquals(GENERATOR_KEY, revocation.key) },
            { assertEquals(emptyList(), revocation.keep) },
        )
    }

    @Test
    fun amendmentGoldenVector() = runTest {
        // One role byte per commitment; entries sort by their bytes, so the role byte leads.
        val added = listOf(AmendedCommitment(CommitmentRole.Witness, commitment(0x01)), AmendedCommitment(CommitmentRole.Recovery, commitment(0x99)))
        val removed = listOf(AmendedCommitment(CommitmentRole.Witness, commitment(0x77)))
        val statement = Amendment.signed(PERSONA, DEVICE_CAUSAL, added, removed, listOf(FIXED_G))
        val decoded = assertGolden(statement, AMEND_LAYOUT, "68f575de726218707e74aadaa3be7259affd8e63d33a9c45b38f8da76ef5f2d3", GENERATOR_COMPRESSED_HEX)
        val amendment = assertIs<Amendment>(decoded)
        assertAll(
            { assertEquals(added.reversed(), amendment.added) },
            { assertEquals(removed, amendment.removed) },
        )
    }

    @Test
    fun retirementGoldenVector() = runTest {
        val statement = Retirement.signed(PERSONA, DEVICE_CAUSAL, listOf(FIXED_G))
        assertIs<Retirement>(
            assertGolden(statement, RETIRE_LAYOUT, "21af620a8b53fabbcaef0b2d23675da296c34c68e226f628e1f8369b7684db1f", GENERATOR_COMPRESSED_HEX),
        )
    }

    @Test
    fun abandonedGoldenVector() = runTest {
        val abandoned = StatementHash(countingBytes(0xa0, 32))
        val statement = Abandoned.signed(PERSONA, DEVICE_CAUSAL, abandoned, listOf(FIXED_G))
        val decoded = assertGolden(statement, ABANDON_LAYOUT, "d1da62b3d6199afc10f08326e8bbea2685f62958f7d7fdc92639f163b4976c4c", GENERATOR_COMPRESSED_HEX)
        assertEquals(abandoned, assertIs<Abandoned>(decoded).abandoned)
    }

    // not wire vectors: made up for a test, or broken on purpose
    @Test
    fun prevIsEmptyExactlyAtSeqOne() = runTest {
        val key = DeviceKey.generate()
        val point = StatementCodec.key(key.id)
        val prev = hash(0x44)
        val self = point + seq(1) + prev.bytes

        // Each arm's device-signed causal fields written by hand, so a disagreeing pair can be built.
        val seqOneNoPrev = listOf(byteArrayOf(0x01), point + seq(1), byteArrayOf(), byteArrayOf())
        val seqOneWithPrev = listOf(byteArrayOf(0x01), point + seq(1), prev.bytes, byteArrayOf())
        val seqTwoNoPrev = listOf(byteArrayOf(0x01), point + seq(2), byteArrayOf(), self)
        val seqTwoWithPrev = listOf(byteArrayOf(0x01), point + seq(2), prev.bytes, self)
        val verdicts = ARMS.flatMap { (tag, arm) ->
            listOf(
                Triple(tag, "seq 1, no prev", resigned(key, tag, seqOneNoPrev, arm)),
                Triple(tag, "seq 1 with prev", resigned(key, tag, seqOneWithPrev, arm)),
                Triple(tag, "seq 2, no prev", resigned(key, tag, seqTwoNoPrev, arm)),
                Triple(tag, "seq 2 with prev", resigned(key, tag, seqTwoWithPrev, arm)),
            )
        }.map { (tag, what, wire) -> Triple(tag, what, PersonaStatement.decode(wire)) }
        assertAll(
            { assertEquals(4 * ARMS.size, verdicts.size) },
            *verdicts.map { (tag, what, decoded) ->
                {
                    val accepted = what == "seq 1, no prev" || what == "seq 2 with prev"
                    assertEquals(accepted, decoded != null, "$tag $what")
                }
            }.toTypedArray(),
        )
    }

    @Test
    fun deviceContextMustNameTheProposersPreviousSeq() = runTest {
        val key = DeviceKey.generate()
        val signer = key.asStatementSigner()
        val prev = hash(0x44)
        val elsewhere = ContextEntry(EVEN_KEY.replica, 4, hash(0x33))
        fun at(seq: Long, prev: StatementHash?, vararg entries: ContextEntry) = CausalFields.Device(Dot(key.id.replica, seq), prev, entries.toList())

        suspend fun retire(causal: CausalFields) = Retirement.signed(PERSONA, causal, listOf(signer))
        val good = retire(at(3, prev, ContextEntry(key.id.replica, 2, prev), elsewhere))
        val first = retire(at(1, null, elsewhere))
        val point = StatementCodec.key(key.id)

        // The same statement with its own context entry changed, written by hand and signed properly.
        suspend fun withSelf(seq: Long, self: ContextEntry?): PersonaStatement? {
            val context = PersonaStatementCodec.context(listOfNotNull(elsewhere, self).sortedWith(ContextEntry.ORDER))
            val causal = listOf(byteArrayOf(0x01), point + seq(seq), if (seq == 1L) byteArrayOf() else prev.bytes, context)
            return PersonaStatement.decode(resigned(key, Retirement.TAG, causal, emptyList()))
        }
        val control = withSelf(3, ContextEntry(key.id.replica, 2, prev))
        val refusals = listOf(
            "its previous statement missing" to withSelf(3, null),
            "an older seq of its own" to withSelf(3, ContextEntry(key.id.replica, 1, prev)),
            "its own seq" to withSelf(3, ContextEntry(key.id.replica, 3, prev)),
            "a hash that is not prev" to withSelf(3, ContextEntry(key.id.replica, 2, hash(0x45))),
            "its own first statement, at seq 1" to withSelf(1, ContextEntry(key.id.replica, 1, prev)),
        )
        // The builder refuses what decode refuses.
        val built = listOf(
            refusesArgument { retire(at(3, prev, elsewhere)) },
            refusesArgument { retire(at(3, prev, ContextEntry(key.id.replica, 2, hash(0x45)))) },
            refusesArgument { retire(at(1, null, ContextEntry(key.id.replica, 1, prev))) },
        )
        assertAll(
            { assertEquals(listOf(ContextEntry(key.id.replica, 2, prev), elsewhere).sortedWith(ContextEntry.ORDER), good.causal.context) },
            { assertNotNull(PersonaStatement.decode(good.wire)) },
            { assertNotNull(PersonaStatement.decode(first.wire)) },
            { assertNotNull(control, "the control, written by hand") },
            *refusals.map { (what, decoded) -> { assertNull(decoded, what) } }.toTypedArray(),
            { assertEquals(listOf(true, true, true), built) },
        )
    }

    @Test
    fun recoverySignedContextHasNoProposerRule() = runTest {
        // A recovery method keeps no counter, so its context need not name any statement of its own.
        val recovery = DeviceKey.generate()
        val causal = CausalFields.Recovery(recovery.id, listOf(ContextEntry(GENERATOR_KEY.replica, 2, hash(0x55))))
        val revocation = Revocation.signed(PERSONA, causal, GENERATOR_KEY, emptyList(), listOf(recovery.asStatementSigner()))
        val decoded = assertIs<Revocation>(PersonaStatement.decode(revocation.wire))
        val verified = decoded.verifiedSigners(KeyScheme.P256)
        assertAll(
            { assertEquals(revocation, decoded) },
            { assertEquals(setOf(recovery.id), verified) },
        )
    }

    @Test
    fun recoverySignedProposerIsTheLayoutsSigner() = runTest {
        val recovery = DeviceKey.generate()
        val other = DeviceKey.generate()
        val stranger = DeviceKey.generate()
        val context = listOf(ContextEntry(GENERATOR_KEY.replica, 2, hash(0x55)))
        val causal = CausalFields.Recovery(recovery.id, context)
        val revocation = Revocation.signed(PERSONA, causal, stranger.id, emptyList(), listOf(recovery.asStatementSigner()))
        val decoded = assertIs<Revocation>(PersonaStatement.decode(revocation.wire))
        // A garbage signature by another key, listed first: the copy that once kept the hash and lost its proposer.
        val garbage = StatementSignature(stranger.id, SignatureKind.P256, ByteArray(64) { 7 })
        val relisted = PersonaStatement.decode(PersonaStatementCodec.wire(revocation.layout, listOf(garbage) + revocation.signatures))
        // A co-signer listed first is refused the same way, though its signature is good.
        val coSigned = Revocation.signed(PERSONA, causal, stranger.id, emptyList(), listOf(recovery.asStatementSigner(), other.asStatementSigner()))
        val swapped = PersonaStatement.decode(PersonaStatementCodec.wire(coSigned.layout, coSigned.signatures.reversed()))
        // The same body under another recovery key is another statement.
        val byOther = Revocation.signed(PERSONA, CausalFields.Recovery(other.id, context), stranger.id, emptyList(), listOf(other.asStatementSigner()))
        val misnamed = refusesArgument { Revocation.signed(PERSONA, causal, stranger.id, emptyList(), listOf(other.asStatementSigner())) }
        val verified = decoded.verifiedSigners(KeyScheme.P256)
        assertAll(
            { assertEquals(recovery.id, decoded.proposer) },
            { assertEquals(recovery.id, assertIs<CausalFields.Recovery>(decoded.causal).signer) },
            { assertEquals(setOf(recovery.id), verified) },
            { assertNull(relisted, "a list led by a key the layout does not name") },
            { assertNull(swapped, "a co-signer listed first") },
            { assertTrue(byOther.hash != revocation.hash, "two recovery keys, one body, one hash") },
            { assertEquals(other.id, byOther.proposer) },
            { assertTrue(misnamed, "the builder refuses a first signer the layout does not name") },
        )
    }

    @Test
    fun abandonedMustBeProposedByTheAbandonedLayoutsProposer() = runTest {
        val proposer = DeviceKey.generate()
        val stranger = DeviceKey.generate()
        val added = listOf(AmendedCommitment(CommitmentRole.Recovery, commitment(0x11)))
        val amendment = Amendment.signed(PERSONA, firstDot(proposer), added, emptyList(), listOf(proposer.asStatementSigner()))
        val next = CausalFields.Device(Dot(proposer.id.replica, 2), amendment.hash, listOf(ContextEntry(proposer.id.replica, 1, amendment.hash)))
        val byProposer = Abandoned.signed(PERSONA, next, amendment.hash, listOf(proposer.asStatementSigner()))
        val byStranger = Abandoned.signed(PERSONA, firstDot(stranger), amendment.hash, listOf(stranger.asStatementSigner()))
        val elsewhere = Abandoned.signed(PERSONA, next, hash(0x77), listOf(proposer.asStatementSigner()))
        val retirement = Retirement.signed(PERSONA, firstDot(proposer), listOf(proposer.asStatementSigner()))
        val onRetirement = Abandoned.signed(PERSONA, next, retirement.hash, listOf(proposer.asStatementSigner()))
        val otherPersona = PersonaId.of(hash(0x01))
        val foreignAmendment = Amendment.signed(otherPersona, firstDot(proposer), added, emptyList(), listOf(proposer.asStatementSigner()))
        val onForeign = Abandoned.signed(PERSONA, next, foreignAmendment.hash, listOf(proposer.asStatementSigner()))
        // Decoding alone cannot tell: a stranger's abandon is a well-formed statement.
        val strangerDecoded = assertIs<Abandoned>(PersonaStatement.decode(byStranger.wire))
        assertAll(
            { assertTrue(byProposer.abandons(amendment), "the control: the amendment's own proposer") },
            { assertTrue(assertIs<Abandoned>(PersonaStatement.decode(byProposer.wire)).abandons(amendment)) },
            { assertFalse(strangerDecoded.abandons(amendment), "a key that did not propose it") },
            { assertFalse(elsewhere.abandons(amendment), "naming another layout") },
            { assertFalse(onRetirement.abandons(retirement), "a statement that is not an amendment") },
            { assertFalse(onForeign.abandons(foreignAmendment), "another persona's amendment") },
        )
    }

    @Test
    fun unknownRankByteIsRefused() = runTest {
        val key = DeviceKey.generate()
        val causal = listOf(byteArrayOf(0x01), StatementCodec.key(key.id) + seq(1), byteArrayOf(), byteArrayOf())
        suspend fun withRank(rank: ByteArray) =
            PersonaStatement.decode(resigned(key, Endorsement.TAG, causal, listOf(StatementCodec.key(OTHER_KEY), SEALING_KEY.compressedPoint(), rank)))
        val trusted = withRank(byteArrayOf(0x01))
        val ordinary = withRank(byteArrayOf(0x02))
        val refusals = listOf(
            "rank 0x00" to withRank(byteArrayOf(0x00)),
            "rank 0x03" to withRank(byteArrayOf(0x03)),
            "rank 0xff" to withRank(byteArrayOf(0xFF.toByte())),
            "no rank" to withRank(byteArrayOf()),
            "two rank bytes" to withRank(byteArrayOf(0x01, 0x01)),
        )
        assertAll(
            { assertEquals(DeviceRank.Trusted, assertIs<Endorsement>(trusted).rank) },
            { assertEquals(DeviceRank.Ordinary, assertIs<Endorsement>(ordinary).rank) },
            *refusals.map { (what, decoded) -> { assertNull(decoded, what) } }.toTypedArray(),
        )
    }

    @Test
    fun unknownRoleByteIsRefused() = runTest {
        val key = DeviceKey.generate()
        val causal = listOf(byteArrayOf(0x01), StatementCodec.key(key.id) + seq(1), byteArrayOf(), byteArrayOf())
        suspend fun withAdded(added: ByteArray) = PersonaStatement.decode(resigned(key, Amendment.TAG, causal, listOf(added, byteArrayOf())))
        val c = "11".repeat(32)
        val recovery = withAdded("01$c".hexToByteArray())
        val witness = withAdded("02$c".hexToByteArray())
        // One commitment under both roles is two entries, in order.
        val both = withAdded("01${c}02$c".hexToByteArray())
        val refusals = listOf(
            "role 0x00" to withAdded("00$c".hexToByteArray()),
            "role 0x03" to withAdded("03$c".hexToByteArray()),
            "a short entry" to withAdded("01$c".dropLast(2).hexToByteArray()),
            "out of order" to withAdded("02${c}01$c".hexToByteArray()),
            "a repeat" to withAdded("01${c}01$c".hexToByteArray()),
        )
        assertAll(
            { assertEquals(CommitmentRole.Recovery, assertIs<Amendment>(recovery).added.single().role) },
            { assertEquals(CommitmentRole.Witness, assertIs<Amendment>(witness).added.single().role) },
            { assertEquals(2, assertIs<Amendment>(both).added.size) },
            *refusals.map { (what, decoded) -> { assertNull(decoded, what) } }.toTypedArray(),
        )
    }

    @Test
    fun anEntryBothAddedAndRemovedIsRefused() = runTest {
        val key = DeviceKey.generate()
        val causal = listOf(byteArrayOf(0x01), StatementCodec.key(key.id) + seq(1), byteArrayOf(), byteArrayOf())
        suspend fun amend(added: String, removed: String) =
            PersonaStatement.decode(resigned(key, Amendment.TAG, causal, listOf(added.hexToByteArray(), removed.hexToByteArray())))
        val c = "11".repeat(32)
        val d = "22".repeat(32)
        val distinct = amend("01$c", "01$d")
        // One commitment moved from recovery to witness is two different entries.
        val moved = amend("02$c", "01$c")
        val overlap = amend("01$c", "01$c")
        val overlapAmongOthers = amend("01${c}02$d", "02$d")
        val entry = AmendedCommitment(CommitmentRole.Recovery, commitment(0x11))
        val built = refusesArgument { Amendment.signed(PERSONA, firstDot(key), listOf(entry), listOf(entry), listOf(key.asStatementSigner())) }
        assertAll(
            { assertIs<Amendment>(distinct) },
            { assertIs<Amendment>(moved) },
            { assertNull(overlap, "one entry added and removed") },
            { assertNull(overlapAmongOthers, "a shared entry beside others") },
            { assertTrue(built, "the builder refuses it too") },
        )
    }

    @Test
    fun abandonedIsNeverRecoverySigned() = runTest {
        val key = DeviceKey.generate()
        // Named as the recovery signer, so every refusal below is the abandon's own and not the proposer check.
        val recovery = CausalFields.Recovery(key.id, listOf(ContextEntry(GENERATOR_KEY.replica, 2, hash(0x55))))
        val arm = listOf(ByteArray(32) { 0x66 })
        val device = PersonaStatement.decode(resigned(key, Abandoned.TAG, PersonaStatementCodec.causal(firstDot(key)), arm))
        val recoverySigned = PersonaStatement.decode(resigned(key, Abandoned.TAG, PersonaStatementCodec.causal(recovery), arm))
        // The same recovery causal fields under another tag decode: the refusal is the abandon's own.
        val recoveryRetirement = PersonaStatement.decode(resigned(key, Retirement.TAG, PersonaStatementCodec.causal(recovery), emptyList()))
        val built = refusesArgument { Abandoned.signed(PERSONA, recovery, hash(0x66), listOf(key.asStatementSigner())) }
        assertAll(
            { assertIs<CausalFields.Device>(assertIs<Abandoned>(device).causal) },
            { assertIs<Retirement>(recoveryRetirement) },
            { assertNull(recoverySigned, "a recovery-signed abandon") },
            { assertTrue(built, "the builder refuses it too") },
        )
    }

    @Test
    fun constructorsRefuseWhatDecodeRefuses() = runTest {
        // The invariants live in the types, so a path that is neither sign nor decode cannot skip them.
        val key = DeviceKey.generate()
        val other = DeviceKey.generate()
        val causal = CausalFields.Device(Dot(key.id.replica, 2), hash(0x44), listOf(ContextEntry(key.id.replica, 1, hash(0x44))))
        val envelope = ScopedEnvelope.sign(Retirement.TAG, PERSONA, causal, emptyList(), listOf(key.asStatementSigner()))
        val layout = envelope.layout()
        val own = envelope.signatures
        val foreign = StatementSignature(other.id, SignatureKind.P256, ByteArray(64) { 7 })
        val noPrevEntry = CausalFields.Device(Dot(key.id.replica, 2), hash(0x44), emptyList())
        val recovery = CausalFields.Recovery(other.id, emptyList())
        val a = AmendedCommitment(CommitmentRole.Recovery, commitment(0x11))
        val b = AmendedCommitment(CommitmentRole.Witness, commitment(0x11))
        assertAll(
            // Controls: the same constructors accept well-formed arguments.
            { ScopedEnvelope(PERSONA, causal, layout, own) },
            { ScopedEnvelope(PERSONA, recovery, layout, listOf(foreign)) },
            { Revocation(envelope, OTHER_KEY, listOf(EVEN_KEY, THIRD_KEY)) },
            { Amendment(envelope, listOf(a, b), emptyList()) },
            { Amendment(envelope, listOf(a), listOf(b)) },
            // The envelope.
            { assertFailsWith<IllegalArgumentException>("no signatures") { ScopedEnvelope(PERSONA, causal, layout, emptyList()) } },
            { assertFailsWith<IllegalArgumentException>("a co-signer first") { ScopedEnvelope(PERSONA, causal, layout, listOf(foreign) + own) } },
            { assertFailsWith<IllegalArgumentException>("not the recovery signer") { ScopedEnvelope(PERSONA, recovery, layout, own) } },
            { assertFailsWith<IllegalArgumentException>("no previous statement in context") { ScopedEnvelope(PERSONA, noPrevEntry, layout, own) } },
            // keep.
            { assertFailsWith<IllegalArgumentException>("keep unsorted") { Revocation(envelope, OTHER_KEY, listOf(THIRD_KEY, EVEN_KEY)) } },
            { assertFailsWith<IllegalArgumentException>("keep repeated") { Revocation(envelope, OTHER_KEY, listOf(EVEN_KEY, EVEN_KEY)) } },
            // The amendment's lists.
            { assertFailsWith<IllegalArgumentException>("added unsorted") { Amendment(envelope, listOf(b, a), emptyList()) } },
            { assertFailsWith<IllegalArgumentException>("removed repeated") { Amendment(envelope, emptyList(), listOf(a, a)) } },
            { assertFailsWith<IllegalArgumentException>("added and removed") { Amendment(envelope, listOf(a), listOf(a)) } },
        )
    }

    @Test
    fun keepIsSortedWithoutRepeats() = runTest {
        val key = DeviceKey.generate()
        val causal = listOf(byteArrayOf(0x01), StatementCodec.key(key.id) + seq(1), byteArrayOf(), byteArrayOf())
        suspend fun withKeep(keep: String) =
            PersonaStatement.decode(resigned(key, Revocation.TAG, causal, listOf(StatementCodec.key(OTHER_KEY), keep.hexToByteArray())))
        val even = EVEN_POINT_HEX
        val third = "03" + "78".repeat(32)
        val sorted = withKeep(even + third)
        val empty = withKeep("")
        val refusals = listOf(
            "unsorted" to withKeep(third + even),
            "a repeat" to withKeep(even + even),
            "a short key" to withKeep(even.dropLast(2)),
            "not a compressed point" to withKeep("04" + even.drop(2)),
        )
        assertAll(
            { assertEquals(listOf(EVEN_KEY, THIRD_KEY), assertIs<Revocation>(sorted).keep) },
            { assertEquals(emptyList(), assertIs<Revocation>(empty).keep) },
            *refusals.map { (what, decoded) -> { assertNull(decoded, what) } }.toTypedArray(),
        )
    }

    @Test
    fun coSignerTakesNoDot() = runTest {
        val proposer = DeviceKey.generate()
        val coSigner = DeviceKey.generate()
        val causal = CausalFields.Device(Dot(proposer.id.replica, 2), hash(0x44), listOf(ContextEntry(proposer.id.replica, 1, hash(0x44))))
        val added = listOf(AmendedCommitment(CommitmentRole.Recovery, commitment(0x11)))
        val alone = Amendment.signed(PERSONA, causal, added, emptyList(), listOf(proposer.asStatementSigner()))
        val both = Amendment.signed(PERSONA, causal, added, emptyList(), listOf(proposer.asStatementSigner(), coSigner.asStatementSigner()))
        val decoded = assertIs<Amendment>(PersonaStatement.decode(both.wire))
        // The co-signer listed first would make it the proposer of a dot that is not its own.
        val swapped = PersonaStatementCodec.wire(both.layout, both.signatures.reversed())
        val verified = decoded.verifiedSigners(KeyScheme.P256)
        val coSignerFirst = refusesArgument {
            Amendment.signed(PERSONA, causal, added, emptyList(), listOf(coSigner.asStatementSigner(), proposer.asStatementSigner()))
        }
        val listedTwice = refusesArgument {
            Amendment.signed(PERSONA, causal, added, emptyList(), listOf(proposer.asStatementSigner(), proposer.asStatementSigner()))
        }
        assertAll(
            // A co-signer adds a signature and nothing to the layout: same bytes, same hash, the proposer's dot.
            { assertContentEquals(alone.layout, both.layout) },
            { assertEquals(alone.hash, both.hash) },
            { assertEquals(Dot(proposer.id.replica, 2), assertIs<CausalFields.Device>(decoded.causal).dot) },
            { assertEquals(listOf(proposer.id, coSigner.id), decoded.signatures.map { it.signer }) },
            { assertEquals(setOf(proposer.id, coSigner.id), verified) },
            { assertFalse(both.layout.toHexString().contains(coSigner.id.compressedPoint().toHexString()), "the co-signer is named in the layout") },
            { assertNull(PersonaStatement.decode(swapped)) },
            { assertTrue(coSignerFirst, "a co-signer listed first, at the proposer's dot") },
            { assertTrue(listedTwice, "one signer listed twice") },
        )
    }

    @Test
    fun everyArmRefusesEveryTamperedField() = runTest {
        val key = DeviceKey.generate()
        val signer = listOf(key.asStatementSigner())
        val causal = CausalFields.Device(Dot(key.id.replica, 2), hash(0x44), listOf(ContextEntry(key.id.replica, 1, hash(0x44)), ContextEntry(EVEN_KEY.replica, 3, hash(0x33))))
        val statements = listOf(
            Endorsement.signed(PERSONA, causal, OTHER_KEY, SEALING_KEY, DeviceRank.Ordinary, signer),
            Revocation.signed(PERSONA, causal, OTHER_KEY, listOf(EVEN_KEY), signer),
            Amendment.signed(PERSONA, causal, listOf(AmendedCommitment(CommitmentRole.Witness, commitment(0x11))), listOf(AmendedCommitment(CommitmentRole.Recovery, commitment(0x22))), signer),
            Retirement.signed(PERSONA, causal, signer),
            Abandoned.signed(PERSONA, causal, hash(0x66), signer),
        )
        val verdicts = statements.flatMap { statement ->
            val tag = assertNotNull(Layout.tagOrNull(statement.layout))
            val count = assertNotNull(fieldCount(statement.layout))
            val fields = assertNotNull(Layout.decode(statement.layout, tag, 1, count))
            fields.indices.flatMap { index ->
                val field = fields[index]
                val flipped = if (field.isEmpty()) null else fields.withField(index, field.withLowBitFlipped(field.size - 1))
                val grown = fields.withField(index, field + 0x00)
                listOfNotNull(flipped, grown).map { changed ->
                    val wire = PersonaStatementCodec.wire(Layout.encode(tag, 1, changed), statement.signatures)
                    "$tag field $index" to PersonaStatement.decode(wire)?.verifiedSigners(KeyScheme.P256).orEmpty()
                }
            }
        }
        // The control: each untouched statement verifies, so an empty set below is the tamper's doing.
        val untouched = statements.map { it.verifiedSigners(KeyScheme.P256) }
        assertAll(
            *statements.map { s -> { assertEquals(s, PersonaStatement.decode(s.wire)) } }.toTypedArray(),
            { assertEquals(List(statements.size) { setOf(key.id) }, untouched) },
            { assertTrue(verdicts.size > 40, "only ${verdicts.size} tampers") },
            *verdicts.map { (what, signers) -> { assertTrue(signers.isEmpty(), "$what still verifies as $signers") } }.toTypedArray(),
        )
    }

    @Test
    fun decodeIsTotalOverEveryOneByteChangeAndEveryTruncation() = runTest {
        val key = DeviceKey.generate()
        val signer = listOf(key.asStatementSigner())
        val causal = CausalFields.Device(Dot(key.id.replica, 2), hash(0x44), listOf(ContextEntry(key.id.replica, 1, hash(0x44))))
        val recovery = CausalFields.Recovery(key.id, listOf(ContextEntry(GENERATOR_KEY.replica, 2, hash(0x55))))
        val wires = listOf(
            Endorsement.signed(PERSONA, causal, OTHER_KEY, SEALING_KEY, DeviceRank.Trusted, signer).wire,
            Revocation.signed(PERSONA, recovery, OTHER_KEY, listOf(EVEN_KEY), signer).wire,
            Amendment.signed(PERSONA, causal, listOf(AmendedCommitment(CommitmentRole.Witness, commitment(0x11))), emptyList(), signer).wire,
            Retirement.signed(PERSONA, recovery, signer).wire,
            Abandoned.signed(PERSONA, causal, hash(0x66), signer).wire,
        )
        var decoded = 0
        var refused = 0
        for (wire in wires) {
            val variants = wire.indices.map { i -> wire.copyOf().also { it[i] = (it[i].toInt() xor 0xFF).toByte() } } +
                (0 until wire.size).map { wire.copyOfRange(0, it) }
            for (variant in variants) if (PersonaStatement.decode(variant) == null) refused++ else decoded++
        }
        assertAll(
            { assertEquals(2 * wires.sumOf { it.size }, decoded + refused) },
            { assertTrue(decoded > 0, "no variant decoded") },
            { assertTrue(refused > decoded, "only $refused of ${decoded + refused} refused") },
        )
    }

    @Test
    fun aTagDecodesOnlyAsItsOwnArm() = runTest {
        // A retirement's fields under the abandon tag lack the abandoned hash, so they are refused.
        val key = DeviceKey.generate()
        val retirement = Retirement.signed(PERSONA, firstDot(key), listOf(key.asStatementSigner()))
        val count = assertNotNull(fieldCount(retirement.layout))
        val fields = assertNotNull(Layout.decode(retirement.layout, Retirement.TAG, 1, count))
        val causal = fields.subList(1, 5)
        val asRetirement = PersonaStatement.decode(resigned(key, Retirement.TAG, causal, emptyList()))
        val asAbandoned = PersonaStatement.decode(resigned(key, Abandoned.TAG, causal, emptyList()))
        val asUnknown = PersonaStatement.decode(resigned(key, "kuilt/persona-unknown", causal, emptyList()))
        assertAll(
            { assertIs<Retirement>(asRetirement) },
            { assertNull(asAbandoned) },
            { assertNull(asUnknown) },
        )
    }

    private suspend fun assertGolden(statement: PersonaScopedStatement, layoutHex: String, hashHex: String, proposerHex: String): PersonaStatement {
        val decoded = assertNotNull(PersonaStatement.decode(statement.wire))
        val signerList = "0001" + proposerHex + "01" + "0040" + "5a".repeat(64)
        assertAll(
            { assertEquals(layoutHex, statement.layout.toHexString()) },
            { assertEquals(hashHex, statement.hash.bytes.toHexString()) },
            { assertEquals(layoutHex + signerList, statement.wire.toHexString()) },
            { assertEquals(statement, decoded) },
            { assertEquals(statement.hash, decoded.hash) },
            { assertEquals(PERSONA, assertIs<PersonaScopedStatement>(decoded).persona) },
            { assertEquals(statement.causal, assertIs<PersonaScopedStatement>(decoded).causal) },
            { assertEquals(DidKey.ofCompressedPoint(proposerHex.hexToByteArray()), decoded.proposer) },
        )
        return decoded
    }

    private companion object {
        // wire vectors: the bytes of the persona statements
        val PERSONA: PersonaId = PersonaId.of(StatementHash(countingBytes(0x80, 32)))
        const val PERSONA_FIELD: String = "0020808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f"

        const val EVEN_POINT_HEX: String = "02" + "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
        val EVEN_KEY: DidKey = DidKey.ofCompressedPoint(EVEN_POINT_HEX.hexToByteArray())
        val OTHER_KEY: DidKey = DidKey.ofCompressedPoint(("02" + "77".repeat(32)).hexToByteArray())
        val THIRD_KEY: DidKey = DidKey.ofCompressedPoint(("03" + "78".repeat(32)).hexToByteArray())
        val SEALING_KEY = PersonaSealingKey(("02" + "5a".repeat(32)).hexToByteArray())

        val FIXED_G: StatementSigner = FixedDeviceKey(GENERATOR_KEY, PLACEHOLDER_SIGNATURE).asStatementSigner()
        val FIXED_EVEN: StatementSigner = FixedDeviceKey(EVEN_KEY, PLACEHOLDER_SIGNATURE).asStatementSigner()

        val DEVICE_CAUSAL = CausalFields.Device(
            Dot(GENERATOR_KEY.replica, 2),
            hash(0x44),
            listOf(ContextEntry(GENERATOR_KEY.replica, 1, hash(0x44)), ContextEntry(EVEN_KEY.replica, 0, hash(0x33))),
        )

        /** The device-signed causal block every golden vector shares, as the Python script wrote it. */
        const val DEVICE_CAUSAL_HEX: String = "000101" +
            "0029036b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c2960000000000000002" +
            "00204444444444444444444444444444444444444444444444444444444444444444" +
            "0092020102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f2000000000000000003333333333333333333333333333333333333333333333333333333333333333" +
            "036b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c29600000000000000014444444444444444444444444444444444444444444444444444444444444444"

        const val ENDORSE_LAYOUT: String = "00156b75696c742f706572736f6e612d656e646f72736501" + PERSONA_FIELD + DEVICE_CAUSAL_HEX +
            "00210277777777777777777777777777777777777777777777777777777777777777770021025a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a000101"
        const val REVOKE_LAYOUT: String = "00146b75696c742f706572736f6e612d7265766f6b6501" + PERSONA_FIELD + DEVICE_CAUSAL_HEX +
            "0021027777777777777777777777777777777777777777777777777777777777777777" +
            "0042020102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20037878787878787878787878787878787878787878787878787878787878787878"
        const val AMEND_LAYOUT: String = "00136b75696c742f706572736f6e612d616d656e6401" + PERSONA_FIELD + DEVICE_CAUSAL_HEX +
            "0042019999999999999999999999999999999999999999999999999999999999999999020101010101010101010101010101010101010101010101010101010101010101" +
            "0021027777777777777777777777777777777777777777777777777777777777777777"
        const val RETIRE_LAYOUT: String = "00146b75696c742f706572736f6e612d72657469726501" + PERSONA_FIELD + DEVICE_CAUSAL_HEX
        const val ABANDON_LAYOUT: String = "00156b75696c742f706572736f6e612d6162616e646f6e01" + PERSONA_FIELD + DEVICE_CAUSAL_HEX +
            "0020a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf"
        // not wire vectors: made up for a test, or broken on purpose

        /** Each arm's tag with a well-formed set of its own fields, for statements built by hand. */
        val ARMS: List<Pair<String, List<ByteArray>>> = listOf(
            Endorsement.TAG to listOf(StatementCodec.key(OTHER_KEY), SEALING_KEY.compressedPoint(), byteArrayOf(0x01)),
            Revocation.TAG to listOf(StatementCodec.key(OTHER_KEY), byteArrayOf()),
            Amendment.TAG to listOf(byteArrayOf(), byteArrayOf()),
            Retirement.TAG to emptyList(),
            Abandoned.TAG to listOf(ByteArray(32) { 0x66 }),
        )

        fun hash(fill: Int): StatementHash = StatementHash(ByteArray(32) { fill.toByte() })

        /**
         * The only source of commitment bytes in these vectors: raw fills, never `Commitment.of`, so
         * a change to how a commitment is derived (or encoded) touches this helper and nothing else.
         */
        fun commitment(fill: Int): Commitment = Commitment(ByteArray(32) { fill.toByte() })

        fun seq(n: Long): ByteArray = StatementCodec.time(n)

        /** Whether [block] throws [IllegalArgumentException]: a builder refusing its arguments. Nothing here can suspend on a cancel. */
        suspend fun refusesArgument(block: suspend () -> Unit): Boolean = try {
            block()
            false
        } catch (_: IllegalArgumentException) {
            true
        }

        fun firstDot(key: DeviceKey): CausalFields.Device = CausalFields.Device(Dot(key.id.replica, 1), null, emptyList())

        /** How many fields [layout] has: one for the persona, the causal tag's count, then the arm's own. */
        fun fieldCount(layout: ByteArray): Int? {
            val tag = Layout.tagOrNull(layout) ?: return null
            val own = ARMS.firstOrNull { it.first == tag }?.second?.size ?: return null
            val causalTagAt = Layout.prefixLength(layout, 0)?.let { it + Layout.U16_SIZE + 32 + Layout.U16_SIZE } ?: return null
            val causal = when (layout[causalTagAt]) {
                PersonaStatementCodec.CAUSAL_DEVICE -> PersonaStatementCodec.DEVICE_CAUSAL_FIELDS
                PersonaStatementCodec.CAUSAL_RECOVERY -> PersonaStatementCodec.RECOVERY_CAUSAL_FIELDS
                else -> return null
            }
            return 1 + causal + own
        }

        /** [key]'s signature over a layout of [tag], [PERSONA], [causal] and [arm], as a wire. */
        suspend fun resigned(key: DeviceKey, tag: String, causal: List<ByteArray>, arm: List<ByteArray>): ByteArray {
            val layout = Layout.encode(tag, 1, listOf(PERSONA_FIELD.drop(4).hexToByteArray()) + causal + arm)
            return PersonaStatementCodec.wire(layout, listOf(key.asStatementSigner().sign(layout)))
        }
    }
}
