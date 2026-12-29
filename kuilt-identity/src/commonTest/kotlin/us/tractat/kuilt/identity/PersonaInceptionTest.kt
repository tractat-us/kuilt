package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * A persona's first statement, its causal fields, and the strictness of its decode. Every refusal
 * sits beside a control of the same shape that is accepted, so a decoder refusing everything fails.
 */
class PersonaInceptionTest {
    @Test
    fun inceptionRoundTripsAndRefusesEveryTamperedField() = runTest {
        val first = DeviceKey.generate()
        val salt = countingBytes(0x40, Inception.SALT_SIZE)
        val inception = Inception.incept(
            first.asStatementSigner(),
            SEALING_KEY,
            recoveryCommitments = listOf(Commitment.of(OTHER_KEY, salt)),
            salt = salt,
        )
        val decoded = assertIs<Inception>(PersonaStatement.decode(inception.wire))
        val fields = assertNotNull(Layout.decode(inception.layout, Inception.TAG, Inception.VERSION, Inception.FIELD_COUNT))
        val signatures = inception.signatures

        // Each field changed in place: a bit flipped, and a byte added. Neither may leave a statement
        // that still carries the first key's valid signature.
        val tampered = fields.indices.flatMap { index ->
            val field = fields[index]
            val flipped = if (field.isEmpty()) null else fields.withField(index, field.withLowBitFlipped(field.size - 1))
            val grown = fields.withField(index, field + 0x00)
            listOfNotNull(flipped?.let { "field $index flipped" to it }, "field $index grown" to grown)
        }
        val verdicts = tampered.map { (what, changed) ->
            val wire = PersonaStatementCodec.wire(Layout.encode(Inception.TAG, Inception.VERSION, changed), signatures)
            what to PersonaStatement.decode(wire)?.verifiedSigners(KeyScheme.P256).orEmpty()
        }
        val untouched = decoded.verifiedSigners(KeyScheme.P256)
        assertAll(
            { assertEquals(inception, decoded) },
            { assertContentEquals(inception.wire, decoded.wire) },
            { assertEquals(inception.hash, decoded.hash) },
            { assertEquals(first.id, decoded.firstKey) },
            { assertEquals(first.id, decoded.proposer) },
            { assertEquals(SEALING_KEY, decoded.firstSealingKey) },
            { assertEquals(listOf(Commitment.of(OTHER_KEY, salt)), decoded.recoveryCommitments) },
            { assertContentEquals(salt, decoded.salt) },
            { assertEquals(inception.persona, decoded.persona) },
            // The control: the untouched statement verifies, so an empty set below is the tamper's doing.
            { assertEquals(setOf(first.id), untouched) },
            { assertEquals(2 * Inception.FIELD_COUNT - EMPTY_FIELDS, verdicts.size) },
            *verdicts.map { (what, signers) -> { assertTrue(signers.isEmpty(), "$what still verifies as $signers") } }.toTypedArray(),
        )
    }

    @Test
    fun decodeIsTotalOverEveryOneByteChangeAndEveryTruncation() = runTest {
        val salt = countingBytes(0x40, Inception.SALT_SIZE)
        val wire = Inception.incept(
            DeviceKey.generate().asStatementSigner(),
            SEALING_KEY,
            recoveryCommitments = listOf(Commitment.of(OTHER_KEY, salt)),
            salt = salt,
        ).wire
        // Every byte inverted, and every prefix: decode answers a statement or null, and never throws.
        var decoded = 0
        var refused = 0
        val variants = wire.indices.map { i -> wire.copyOf().also { it[i] = (it[i].toInt() xor 0xFF).toByte() } } +
            (0 until wire.size).map { wire.copyOfRange(0, it) }
        for (variant in variants) if (PersonaStatement.decode(variant) == null) refused++ else decoded++
        assertAll(
            { assertEquals(2 * wire.size, decoded + refused) },
            // The rig reached both arms: some changes leave a well-formed statement, most do not.
            { assertTrue(decoded > 0, "no variant decoded") },
            { assertTrue(refused > decoded, "only $refused of ${decoded + refused} refused") },
        )
    }

    /**
     * An inception does not commit its own first key as a recovery method, so the device and
     * recovery roles stay disjoint (ruling on #4019, option a). Refused at create, where the salt is
     * drawn inside, at the pinned-salt build, and at decode of a layout the first key signed itself.
     * Each refusal has a control of the same shape, one commitment swapped for another key's, that
     * is accepted.
     */
    @Test
    fun anInceptionCommittingItsOwnFirstKeyIsRefusedAtCreateAndAtDecode() = runTest {
        val first = DeviceKey.generate()
        val signer = first.asStatementSigner()
        val salt = countingBytes(0x40, Inception.SALT_SIZE)
        val own = Commitment.of(first.id, salt)
        val other = Commitment.of(OTHER_KEY, salt)
        val control = Inception.incept(signer, SEALING_KEY, listOf(other), salt)
        val fields = assertNotNull(Layout.decode(control.layout, Inception.TAG, Inception.VERSION, Inception.FIELD_COUNT))

        // The control's layout with its commitments replaced, signed by the first key itself.
        suspend fun signedWith(commitments: List<Commitment>): ByteArray {
            val layout = Layout.encode(
                Inception.TAG,
                Inception.VERSION,
                fields.withField(Inception.RECOVERY, PersonaStatementCodec.commitments(commitments.sorted())),
            )
            return PersonaStatementCodec.wire(layout, listOf(signer.sign(layout)))
        }
        val otherOnly = signedWith(listOf(other))
        val ownOnly = signedWith(listOf(own))
        val ownAmongOthers = signedWith(listOf(own, other))

        val created = Inception.create(signer, SEALING_KEY, listOf(CommittedKey(OTHER_KEY, SignatureKind.P256, "")))
        val createdOwn = refusalOf {
            Inception.create(signer, SEALING_KEY, listOf(CommittedKey(OTHER_KEY, SignatureKind.P256, ""), CommittedKey(first.id, SignatureKind.P256, "")))
        }
        val inceptedOwn = refusalOf { Inception.incept(signer, SEALING_KEY, listOf(own), salt) }
        assertAll(
            { assertContentEquals(control.layout, otherOnly.copyOfRange(0, control.layout.size), "the rig: the control re-signs the same layout") },
            { assertNotNull(PersonaStatement.decode(otherOnly), "control: another key's commitment decodes") },
            { assertNull(PersonaStatement.decode(ownOnly), "the first key committed alone") },
            { assertNull(PersonaStatement.decode(ownAmongOthers), "the first key committed beside another") },
            { assertEquals(listOf(Commitment.of(OTHER_KEY, created.salt)), created.recoveryCommitments, "control: create commits another key") },
            { assertTrue("first key" in assertNotNull(createdOwn, "create committing the first key").message.orEmpty(), createdOwn?.message) },
            { assertTrue("first key" in assertNotNull(inceptedOwn, "incept committing the first key").message.orEmpty(), inceptedOwn?.message) },
        )
    }

    @Test
    fun inceptionCausalFieldsAreTheFirstKeysFirstDot() = runTest {
        val first = DeviceKey.generate()
        val inception = Inception.incept(first.asStatementSigner(), SEALING_KEY, emptyList(), countingBytes(0, 16))
        val causal = inception.causal
        assertAll(
            { assertEquals(Dot(first.id.replica, 1), causal.dot) },
            { assertNull(causal.prev) },
            { assertEquals(emptyList(), causal.context) },
            { assertEquals(ReplicaId(first.id.value), first.id.replica) },
            { assertEquals(PersonaId.of(inception.hash), inception.persona) },
        )
    }

    @Test
    fun reservedFieldMustBeEmpty() = runTest {
        val first = DeviceKey.generate()
        val inception = Inception.incept(first.asStatementSigner(), SEALING_KEY, emptyList(), countingBytes(0, 16))
        val fields = assertNotNull(Layout.decode(inception.layout, Inception.TAG, Inception.VERSION, Inception.FIELD_COUNT))
        val signer = first.asStatementSigner()

        // The same statement with a reserved field, properly signed by the first key.
        val reserved = Layout.encode(Inception.TAG, Inception.VERSION, fields.withField(Inception.FIELD_COUNT - 1, byteArrayOf(0x01)))
        val reservedWire = PersonaStatementCodec.wire(reserved, listOf(signer.sign(reserved)))
        // The control: re-signing the untouched layout the same way decodes.
        val controlWire = PersonaStatementCodec.wire(inception.layout, listOf(signer.sign(inception.layout)))
        assertAll(
            { assertNotNull(PersonaStatement.decode(controlWire)) },
            { assertNull(PersonaStatement.decode(reservedWire)) },
        )
    }

    @Test
    fun dotReplicaMustBeTheProposer() = runTest {
        val first = DeviceKey.generate()
        val thief = DeviceKey.generate()
        val inception = Inception.incept(first.asStatementSigner(), SEALING_KEY, emptyList(), countingBytes(0, 16))
        val fields = assertNotNull(Layout.decode(inception.layout, Inception.TAG, Inception.VERSION, Inception.FIELD_COUNT))

        // The same layout, proposed by another key that signs it properly.
        val stolen = PersonaStatementCodec.wire(inception.layout, listOf(thief.asStatementSigner().sign(inception.layout)))
        // A dot naming another key while the first key and the signer agree.
        val otherDot = fields.withField(1, StatementCodec.key(thief.id) + fields[1].copyOfRange(33, 41))
        val otherDotLayout = Layout.encode(Inception.TAG, Inception.VERSION, otherDot)
        val otherDotWire = PersonaStatementCodec.wire(otherDotLayout, listOf(first.asStatementSigner().sign(otherDotLayout)))
        // The first key named as another while the dot and the signer agree.
        val otherFirst = fields.withField(4, StatementCodec.key(thief.id))
        val otherFirstLayout = Layout.encode(Inception.TAG, Inception.VERSION, otherFirst)
        val otherFirstWire = PersonaStatementCodec.wire(otherFirstLayout, listOf(first.asStatementSigner().sign(otherFirstLayout)))
        // A signer claiming the first key while signing as another cannot build one either.
        val misnamed = assertFailsWith<IllegalArgumentException> {
            Inception.incept(thief.asStatementSigner().claiming(first.id), SEALING_KEY, emptyList(), countingBytes(0, 16))
        }
        assertAll(
            { assertNotNull(PersonaStatement.decode(inception.wire)) },
            { assertNull(PersonaStatement.decode(stolen), "proposed by a key that is not the dot's") },
            { assertNull(PersonaStatement.decode(otherDotWire), "a dot naming another key") },
            { assertNull(PersonaStatement.decode(otherFirstWire), "a first key that is not the dot's") },
            { assertTrue("proposer" in misnamed.message.orEmpty()) },
        )
    }

    @Test
    fun inceptionDotMustBeSeqOneWithEmptyPrevAndContext() = runTest {
        val first = DeviceKey.generate()
        val signer = first.asStatementSigner()
        val inception = Inception.incept(signer, SEALING_KEY, emptyList(), countingBytes(0, 16))
        val fields = assertNotNull(Layout.decode(inception.layout, Inception.TAG, Inception.VERSION, Inception.FIELD_COUNT))
        val point = StatementCodec.key(first.id)
        val entry = point + ByteArray(8).also { it[7] = 1 } + ByteArray(32) { 0x11 }

        suspend fun resigned(changed: List<ByteArray>): ByteArray {
            val layout = Layout.encode(Inception.TAG, Inception.VERSION, changed)
            return PersonaStatementCodec.wire(layout, listOf(signer.sign(layout)))
        }
        val seqTwo = resigned(fields.withField(1, point + ByteArray(8).also { it[7] = 2 }).withField(2, ByteArray(32) { 0x11 }))
        val withPrev = resigned(fields.withField(2, ByteArray(32) { 0x11 }))
        val withContext = resigned(fields.withField(3, entry))
        // Ten fields like the control, so only the causal arm differs: the recovery tag, the first key
        // as its signer, an empty context, and a fourth field the recovery arm has no room for.
        val recovery = resigned(listOf(byteArrayOf(0x02), point, byteArrayOf(), byteArrayOf()) + fields.drop(4))
        val control = resigned(fields)
        assertAll(
            { assertNotNull(PersonaStatement.decode(control)) },
            { assertNull(PersonaStatement.decode(seqTwo), "seq 2") },
            { assertNull(PersonaStatement.decode(withPrev), "a prev at seq 1") },
            { assertNull(PersonaStatement.decode(withContext), "a context") },
            { assertNull(PersonaStatement.decode(recovery), "recovery-signed") },
        )
    }

    @Test
    fun contextEntriesEncodeSortedWithHashes() {
        val entries = listOf(
            ContextEntry(GENERATOR_KEY.replica, 3, StatementHash(ByteArray(32) { 0x11 })),
            ContextEntry(EVEN_KEY.replica, 0, StatementHash(ByteArray(32) { 0x33 })),
        )
        val causal = CausalFields.Device(Dot(GENERATOR_KEY.replica, 4), StatementHash(ByteArray(32) { 0x44 }), entries)
        // wire vectors: the causal fields of a device
        val expected = listOf(
            "01", // device-signed
            GENERATOR_COMPRESSED_HEX + "0000000000000004", // dot
            "44".repeat(32), // prev
            // context: sorted by point bytes, so 0x02… before 0x03…; each point, seq, hash
            EVEN_POINT_HEX + "0000000000000000" + "33".repeat(32) +
                GENERATOR_COMPRESSED_HEX + "0000000000000003" + "11".repeat(32),
        )
        // not wire vectors: made up for a test, or broken on purpose
        assertAll(
            { assertEquals(expected, PersonaStatementCodec.causal(causal).map { it.toHexString() }) },
            { assertEquals(entries.reversed(), causal.context) },
        )
    }

    @Test
    fun decodeRefusesUnsortedOrDuplicateContextEntries() {
        val low = EVEN_POINT_HEX + "0000000000000002" + "33".repeat(32)
        val high = GENERATOR_COMPRESSED_HEX + "0000000000000003" + "11".repeat(32)
        // Two recovery-signed statements of one key, named at seq 0, differ by hash and sort by it.
        val recoveryA = EVEN_POINT_HEX + "0000000000000000" + "11".repeat(32)
        val recoveryB = EVEN_POINT_HEX + "0000000000000000" + "22".repeat(32)
        fun decoded(hex: String) = PersonaStatementCodec.contextOrNull(hex.hexToByteArray())
        assertAll(
            { assertEquals(2, decoded(low + high)?.size) },
            { assertEquals(2, decoded(recoveryA + recoveryB)?.size) },
            { assertEquals(3, decoded(recoveryA + recoveryB + low)?.size) },
            { assertEquals(0, decoded("")?.size) },
            { assertNull(decoded(high + low), "unsorted") },
            { assertNull(decoded(low + low), "a duplicate") },
            { assertNull(decoded(recoveryB + recoveryA), "recovery entries out of hash order") },
            { assertNull(decoded(low + EVEN_POINT_HEX + "0000000000000005" + "44".repeat(32)), "two seqs for one device") },
            { assertNull(decoded(low.dropLast(2)), "a short entry") },
            // 0x04 is assigned, to an uncompressed point, and unreadable here: refused as an unsupported algorithm.
            {
                val read = PersonaStatementCodec.readTotally { decoded("04" + low.drop(2)) }
                assertEquals(StatementRefusal.UnsupportedAlgorithm, (read as? PersonaStatementCodec.Read.Refused)?.reason, "a point that is not compressed")
            },
            { assertNull(decoded(EVEN_POINT_HEX + "8000000000000000" + "11".repeat(32)), "a negative seq") },
        )
    }

    @Test
    fun recoverySignedLayoutNamesItsSigner() {
        val entry = ContextEntry(GENERATOR_KEY.replica, 2, StatementHash(ByteArray(32) { 0x11 }))
        val recovery = CausalFields.Recovery(EVEN_KEY, listOf(entry))
        val encoded = PersonaStatementCodec.causal(recovery)
        val decoded = assertIs<CausalFields.Recovery>(PersonaStatementCodec.causalOrNull(encoded))
        val device = CausalFields.Device(Dot(GENERATOR_KEY.replica, 1), null, emptyList())
        assertAll(
            // Computed in Python: the tag, the signer's 33-byte point, then the context.
            {
                assertEquals(
                    // wire vectors: the causal fields of a recovery key
                    listOf(
                        "02",
                        "020102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20",
                        "036b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296" +
                            "0000000000000002" + "11".repeat(32),
                    ),
                    encoded.map { it.toHexString() },
                )
            },
            // not wire vectors: made up for a test, or broken on purpose
            { assertEquals(EVEN_KEY, decoded.signer) },
            { assertEquals(listOf(entry), decoded.context) },
            { assertEquals(recovery, decoded) },
            { assertEquals(EVEN_KEY, PersonaStatementCodec.proposerOf(recovery)) },
            { assertEquals(GENERATOR_KEY, PersonaStatementCodec.proposerOf(device)) },
            // The old two-field form, with no signer, is refused.
            { assertNull(PersonaStatementCodec.causalOrNull(listOf(encoded[0], encoded[2])), "no signer") },
            { assertNull(PersonaStatementCodec.causalOrNull(encoded.withField(1, encoded[1].copyOf(32))), "a short signer") },
            {
                val uncompressed = ("04" + encoded[1].toHexString().drop(2)).hexToByteArray()
                val read = PersonaStatementCodec.readTotally { PersonaStatementCodec.causalOrNull(encoded.withField(1, uncompressed)) }
                assertEquals(StatementRefusal.UnsupportedAlgorithm, (read as? PersonaStatementCodec.Read.Refused)?.reason, "a signer led by 0x04")
            },
            // A device arm's four fields under the recovery tag are refused, and the reverse.
            { assertNull(PersonaStatementCodec.causalOrNull(encoded + listOf(byteArrayOf())), "a fourth field") },
            { assertNull(PersonaStatementCodec.causalOrNull(listOf(byteArrayOf(0x01)) + encoded.drop(1))) },
            { assertNull(PersonaStatementCodec.causalOrNull(listOf(byteArrayOf(0x03)) + encoded.drop(1))) },
        )
    }

    @Test
    fun aGarbageCopyCannotDropARecoverySignedStatement() {
        // A recovery-signed layout with one body field. Its proposer is the signer the layout names,
        // so every copy that shares its hash shares its proposer.
        val causal = CausalFields.Recovery(EVEN_KEY, emptyList())
        val layout = recoveryLayout(causal)
        val proposer = PersonaStatementCodec.proposerOf(causal)
        fun listed(signers: List<DidKey>): List<StatementSignature>? = PersonaStatementCodec.signaturesOrNull(
            PersonaStatementCodec.wire(layout, signers.map { StatementSignature(it, SignatureKind.P256, PLACEHOLDER_SIGNATURE) }),
            layout.size,
            proposer,
        )
        // Claiming another recovery key as proposer means writing that key into the layout, which
        // is another statement with another hash, not a copy of this one.
        val claimed = recoveryLayout(CausalFields.Recovery(OTHER_KEY, emptyList()))
        assertAll(
            { assertEquals(EVEN_KEY, proposer) },
            { assertEquals(listOf(EVEN_KEY), listed(listOf(EVEN_KEY))?.map { it.signer }) },
            { assertEquals(listOf(EVEN_KEY, OTHER_KEY), listed(listOf(EVEN_KEY, OTHER_KEY))?.map { it.signer }) },
            { assertNull(listed(listOf(OTHER_KEY)), "another recovery key listed as proposer") },
            { assertNull(listed(listOf(OTHER_KEY, EVEN_KEY)), "the layout's signer listed second") },
            { assertTrue(StatementHash.of(layout) != StatementHash.of(claimed), "another proposer is another statement") },
        )
    }

    @Test
    fun twoRecoveryKeysSigningTheSameBodyGiveTwoHashes() {
        val context = listOf(ContextEntry(GENERATOR_KEY.replica, 2, StatementHash(ByteArray(32) { 0x11 })))
        fun hashBy(signer: DidKey): String = StatementHash.of(recoveryLayout(CausalFields.Recovery(signer, context))).bytesUnsafe().toHexString()
        assertAll(
            // wire vectors: two recovery keys, one statement
            // Computed in Python over the layout: tag, version 1, the causal fields, then the body.
            { assertEquals("b534f378e3c1eede7d7f81238cd57ac7b64b8d4a9daaaaa5a4e8189c1ab5997e", hashBy(EVEN_KEY)) },
            { assertEquals("833ae54d4319ea780c3cd6cd260d58bf18620abe91baa7ac6a67497d599ce0ca", hashBy(OTHER_KEY)) },
            // not wire vectors: made up for a test, or broken on purpose
        )
    }

    @Test
    fun deviceCausalRefusesAPrevThatDisagreesWithItsSeq() {
        val hash = StatementHash(ByteArray(32) { 0x11 })
        assertAll(
            { CausalFields.Device(Dot(GENERATOR_KEY.replica, 1), null, emptyList()) },
            { CausalFields.Device(Dot(GENERATOR_KEY.replica, 2), hash, emptyList()) },
            { assertFailsWith<IllegalArgumentException> { CausalFields.Device(Dot(GENERATOR_KEY.replica, 1), hash, emptyList()) } },
            { assertFailsWith<IllegalArgumentException> { CausalFields.Device(Dot(GENERATOR_KEY.replica, 2), null, emptyList()) } },
            { assertFailsWith<IllegalArgumentException> { CausalFields.Device(Dot(ReplicaId("not a key"), 1), null, emptyList()) } },
            { assertFailsWith<IllegalArgumentException> { ContextEntry(ReplicaId("not a key"), 1, hash) } },
            { assertFailsWith<IllegalArgumentException> { ContextEntry(GENERATOR_KEY.replica, -1, hash) } },
            {
                assertFailsWith<IllegalArgumentException> {
                    CausalFields.Recovery(
                        EVEN_KEY,
                        listOf(ContextEntry(GENERATOR_KEY.replica, 1, hash), ContextEntry(GENERATOR_KEY.replica, 1, hash)),
                    )
                }
            },
        )
    }

    private companion object {
        val SEALING_KEY = PersonaSealingKey(("02" + "5a".repeat(32)).hexToByteArray())

        // wire vectors: the key in the causal fields
        const val EVEN_POINT_HEX: String = "02" + "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"
        // not wire vectors: made up for a test, or broken on purpose
        val EVEN_KEY: DidKey = DidKey.ofCompressedPoint(EVEN_POINT_HEX.hexToByteArray())
        /** A statement body after the causal fields, the same in every layout that uses it. */
        val BODY: ByteArray = "c0ffee".hexToByteArray()

        /** A recovery-signed layout: [causal]'s fields, then [BODY]. */
        fun recoveryLayout(causal: CausalFields.Recovery): ByteArray =
            Layout.encode(Inception.TAG, Inception.VERSION, PersonaStatementCodec.causal(causal) + listOf(BODY))

        val OTHER_KEY: DidKey = DidKey.ofCompressedPoint(("02" + "77".repeat(32)).hexToByteArray())

        /** The inception's fields that are empty: prev, context and reserved, which cannot be flipped. */
        const val EMPTY_FIELDS = 3

        /** A signer that claims to be [claimed], and returns signatures naming its own key. */
        fun StatementSigner.claiming(claimed: DidKey): StatementSigner {
            val actual = this
            return object : StatementSigner {
                override val key: DidKey get() = claimed

                @IdentityInternalApi
                override suspend fun sign(layout: ByteArray): StatementSignature = actual.sign(layout)
            }
        }
    }
}
