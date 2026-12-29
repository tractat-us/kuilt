@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

// not wire vectors: made up for a test, or broken on purpose

/**
 * Fixed bytes of versions 2 to 6 of [PersonaStoreLayout], which every later version must read.
 * Each store is written out field by field, never derived from the encoder; the statements inside are
 * opaque wire forms a [FakeKeyScheme] signed once. Each vector is decoded and re-encoded: a version 5
 * or 6 vector to the same bytes, an older one to the version 5 bytes of the same store, since the
 * encoder writes version 6 only for a store holding an agent cutoff. Each has a negative control: the
 * same bytes under a version byte past 6 decode to `null`.
 */
class PersonaStoreLayoutGoldenTest {
    @Test
    fun aHeldRecordReadsBack() = runTest {
        val decoded = assertNotNull(PersonaStoreLayout.decode(HELD.hexToByteArray()))
        val record = decoded.records.single()
        val reopened = PersonaStore.open(InMemoryDurableStore().also { it.write(PersonaStore.DEFAULT_STORE_KEY, HELD.hexToByteArray()) }, InMemoryDeviceKeyStore(), FakeKeyScheme(Random(0)))
        assertAll(
            { assertEquals(A_ID, record.persona.value) },
            { assertEquals(DEVICE_ID, record.localDeviceId) },
            { assertEquals(HANDLE_1, record.current.value) },
            { assertEquals(1, record.generation) },
            { assertEquals(emptyList(), record.former) },
            { assertEquals(emptyList(), record.held) },
            { assertFalse(record.forgetting) },
            { assertEquals(emptyList(), record.recovery) },
            { assertEquals(emptyList(), decoded.tombstones) },
            { assertFalse(decoded.wiping || decoded.clearing) },
            { assertContentEquals(HELD_V5.hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones), "written back as version 5") },
            { assertContentEquals(HELD_V5.hexToByteArray(), PersonaStoreLayout.encode(assertNotNull(PersonaStoreLayout.decode(HELD_V3.hexToByteArray())).records, emptyList())) },
            { assertContentEquals(HELD_V5.hexToByteArray(), PersonaStoreLayout.encode(assertNotNull(PersonaStoreLayout.decode(HELD_V4.hexToByteArray())).records, emptyList())) },
            { assertContentEquals(HELD_V5.hexToByteArray(), PersonaStoreLayout.encode(assertNotNull(PersonaStoreLayout.decode(HELD_V5.hexToByteArray())).records, emptyList())) },
            { assertEquals(emptyList(), assertNotNull(PersonaStoreLayout.decode(HELD_V3.hexToByteArray())).pending, "version 3 has no pending mints") },
            { assertEquals(emptyList(), assertNotNull(PersonaStoreLayout.decode(HELD_V4.hexToByteArray())).records.single().delegations, "version 4 has no delegations") },
            { assertNull(PersonaStoreLayout.decode(nextVersion(HELD_V5)), "control") },
            { assertEquals(A_ID, reopened.graph(record.persona)?.persona?.value, "a store opens over them, its statements checking out") },
        )
    }

    @Test
    fun aRecordBeingForgottenWithRecoveryAndATombstoneReadBack() {
        val decoded = assertNotNull(PersonaStoreLayout.decode(FORGETTING.hexToByteArray()))
        val record = decoded.records.single()
        assertAll(
            { assertEquals(A_ID, record.persona.value) },
            { assertEquals(HANDLE_2, record.current.value) },
            { assertEquals(2, record.generation) },
            { assertEquals(listOf(HANDLE_1), record.former.map { it.value }) },
            { assertTrue(record.forgetting) },
            {
                assertEquals(
                    listOf(RecordedRecovery.P256(DidKey.ofCompressedPoint(M1_POINT.hexToByteArray()))),
                    record.recovery,
                    "version 2 keeps no rpId, so its passkey, the method with a credential id, is skipped, and only it",
                )
            },
            { assertEquals(listOf(B_ID), decoded.tombstones.map { it.persona.value }) },
            { assertEquals(2, decoded.tombstones.single().statements.size) },
            {
                assertContentEquals(
                    forgetting(V5, rpId = null, withPasskey = false).hexToByteArray(),
                    PersonaStoreLayout.encode(decoded.records, decoded.tombstones),
                    "written back as version 5, byte for byte, without it",
                )
            },
        )
    }

    /**
     * Version 3 as earlier builds wrote it, a passkey's credential id and no rpId (#4155): that method,
     * and only it, is skipped, so the store still opens and every other record reads back. No
     * [RecordedRecovery] holds a passkey without its rpId (#3958).
     */
    @Test
    fun aVersion3PasskeyWithoutItsRpIdIsSkipped() {
        val decoded = assertNotNull(PersonaStoreLayout.decode(forgetting(V3, rpId = null).hexToByteArray()), "the store still opens")
        val record = decoded.records.single()
        assertAll(
            { assertEquals(listOf(M1_POINT), record.recovery.map { it.method.compressedPoint().toHexString() }, "the passkey is skipped") },
            { assertTrue(record.recovery.firstOrNull() is RecordedRecovery.P256, "and the P-256 method beside it is kept") },
            { assertEquals(listOf(B_ID), decoded.tombstones.map { it.persona.value }, "as is everything after it") },
        )
    }

    /** Version 3's recovery index keeps a passkey's rpId (#4105): the second method is a passkey under "a.example". */
    @Test
    fun aRecoveryPasskeysRpIdReadsBack() {
        val bytes = forgetting(V3, rpId = "a.example")
        val v4 = forgetting(V4, rpId = "a.example")
        val v5 = forgetting(V5, rpId = "a.example")
        val decoded = assertNotNull(PersonaStoreLayout.decode(bytes.hexToByteArray()))
        val record = decoded.records.single()
        assertAll(
            { assertEquals(listOf(M1_POINT, M2_POINT), record.recovery.map { it.method.compressedPoint().toHexString() }) },
            { assertEquals(listOf(null, "c0ffee"), record.recovery.map { (it as? RecordedRecovery.Passkey)?.credentialId?.toHexString() }) },
            { assertEquals(listOf(null, "a.example"), record.recovery.map { (it as? RecordedRecovery.Passkey)?.rpId }) },
            { assertTrue(record.recovery.first() is RecordedRecovery.P256, "control: the method with neither field is P-256") },
            { assertContentEquals(v5.hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones), "written back as version 5") },
            { assertContentEquals(v5.hexToByteArray(), PersonaStoreLayout.encode(assertNotNull(PersonaStoreLayout.decode(v4.hexToByteArray())).records, decoded.tombstones)) },
            { assertContentEquals(v5.hexToByteArray(), PersonaStoreLayout.encode(assertNotNull(PersonaStoreLayout.decode(v5.hexToByteArray())).records, decoded.tombstones)) },
            { assertNull(PersonaStoreLayout.decode(nextVersion(v5)), "control") },
        )
    }

    /**
     * Version 4 keeps a mint's plan while it is under way (#3958): the key's handle, the salt, and the
     * methods in the order the mint's sources gave them, a passkey's rpId and credential id included.
     */
    @Test
    fun aPendingMintReadsBack() {
        val bytes = pendingMint()
        val v4 = assertNotNull(PersonaStoreLayout.decode(pendingMint(version = V4).hexToByteArray()))
        val decoded = assertNotNull(PersonaStoreLayout.decode(bytes.hexToByteArray()))
        val mint = decoded.pending.single()
        val passkey = RecordedRecovery.Passkey(DidKey.ofCompressedPoint(M2_POINT.hexToByteArray()), "a.example", "c0ffee".hexToByteArray())
        val p256 = RecordedRecovery.P256(DidKey.ofCompressedPoint(M1_POINT.hexToByteArray()))
        assertAll(
            { assertEquals(HANDLE_3, mint.handle.value) },
            { assertEquals(SALT, mint.plan.salt.toHexString()) },
            { assertEquals(listOf<RecordedRecovery>(passkey, p256), mint.plan.methods, "in the order given") },
            { assertEquals(listOf(A_ID), decoded.records.map { it.persona.value }, "beside the records") },
            { assertContentEquals(bytes.hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones, pending = decoded.pending)) },
            { assertContentEquals(bytes.hexToByteArray(), PersonaStoreLayout.encode(v4.records, v4.tombstones, pending = v4.pending), "version 4, written back as version 5") },
            { assertNull(PersonaStoreLayout.decode(nextVersion(bytes)), "control") },
        )
    }

    /**
     * Version 5 keeps the delegations a persona's device signed (#4258), in each record after its
     * recovery index: a count, then each delegation's wire after its length, in the order signed. Each
     * here is persona A's to B, with a constant signature: the layout does not check signatures.
     */
    @Test
    fun aRecordsDelegationsReadBack() {
        val bytes = withDelegations(delegation(id = ID_1), delegation(id = ID_2))
        val decoded = assertNotNull(PersonaStoreLayout.decode(bytes.hexToByteArray()))
        val delegations = decoded.records.single().delegations
        assertAll(
            { assertEquals(listOf(ID_1, ID_2), delegations.map { it.id.toHexString() }, "in the order written") },
            { assertEquals(listOf(A_ID, A_ID), delegations.map { it.issuer.persona.value }) },
            { assertEquals(listOf(B_ID, B_ID), delegations.map { it.subject.persona.value }) },
            { assertEquals(listOf("board:write"), delegations.first().scopes.map { it.value }) },
            { assertContentEquals(bytes.hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones)) },
            { assertContentEquals(withDelegations(delegation(id = ID_2), delegation(id = ID_1)).hexToByteArray(), PersonaStoreLayout.encode(decoded.records.map { it.reversed() }, emptyList()), "never re-sorted") },
            { assertNull(PersonaStoreLayout.decode(nextVersion(bytes)), "control") },
        )
    }

    /**
     * A damaged delegation is no store at all: another persona's, the same one twice, a pass in its
     * place, one cut short, and any delegation in version 4, which has none.
     */
    @Test
    fun aDamagedDelegationDoesNotDecode() {
        val good = delegation(id = ID_1)
        val damaged = mapOf(
            "another persona's" to withDelegations(delegation(issuer = B_HASH, subject = A_HASH, id = ID_1)),
            "the same one twice" to withDelegations(good, good),
            "a pass" to withDelegations(delegation(id = ID_1, scope = "02")),
            "cut short" to (MAGIC + V5 + "00" + u32(1) + A_RECORD + u32(1) + u32(good.length / 2) + good.dropLast(2)),
            "in version 4" to withDelegations(good).replaceRange(6, 8, V4),
        )
        assertAll(
            { assertNotNull(PersonaStoreLayout.decode(withDelegations(good).hexToByteArray()), "control: the good vector decodes") },
            { assertEquals(2, PersonaStoreLayout.decode(withDelegations(good, delegation(id = ID_2)).hexToByteArray())?.records?.single()?.delegations?.size, "control: two decode") },
            { assertEquals(damaged.keys, damaged.filterValues { PersonaStoreLayout.decode(it.hexToByteArray()) == null }.keys) },
        )
    }

    /**
     * Version 6: persona A's record with two agent cutoffs, B's and C's, in hash order. It reads back
     * and writes back byte for byte; the same record without them writes version 5, so a build from
     * before the cut-off can open a store that never revoked an agent.
     */
    @Test
    fun aRecordsAgentCutoffsReadBack() {
        val bytes = withCutoffs(cutoff(B_HASH, "0000018bcfe56801"), cutoff(C_HASH, "0000018bd01c5680"))
        val decoded = assertNotNull(PersonaStoreLayout.decode(bytes.hexToByteArray()))
        val record = decoded.records.single()
        val withoutCutoffs = PersonaStoreLayout.Record(
            record.localDeviceId, record.current, record.generation, record.former, record.judged, record.held,
            record.forgetting, record.recovery, record.delegations,
        )
        assertAll(
            { assertEquals(listOf(B_ID to 1_700_000_000_001L, C_ID to 1_700_003_600_000L), record.agentCutoffs.map { it.key.value to it.value }) },
            { assertContentEquals(bytes.hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones), "written back as version 6") },
            { assertContentEquals(HELD_V5.hexToByteArray(), PersonaStoreLayout.encode(listOf(withoutCutoffs), emptyList()), "with none, version 5") },
            { assertNull(PersonaStoreLayout.decode(nextVersion(bytes)), "control") },
        )
    }

    /** Damaged cutoffs are no store at all: out of order, an agent twice, the persona's own, one cut short. */
    @Test
    fun damagedAgentCutoffsDoNotDecode() {
        val b = cutoff(B_HASH, "0000018bcfe56801")
        val c = cutoff(C_HASH, "0000018bd01c5680")
        val damaged = mapOf(
            "out of order" to withCutoffs(c, b),
            "an agent twice" to withCutoffs(b, b),
            "the persona's own" to withCutoffs(cutoff(A_HASH, "0000018bcfe56801")),
            "cut short" to (MAGIC + "06" + "00" + u32(1) + A_RECORD + u32(0) + u32(2) + b + u32(0) + u32(0)),
        )
        assertAll(
            { assertNotNull(PersonaStoreLayout.decode(withCutoffs(b, c).hexToByteArray()), "control: the good vector decodes") },
            { assertEquals(damaged.keys, damaged.filterValues { PersonaStoreLayout.decode(it.hexToByteArray()) == null }.keys) },
        )
    }

    private fun PersonaStoreLayout.Record.reversed(): PersonaStoreLayout.Record =
        PersonaStoreLayout.Record(localDeviceId, current, generation, former, judged, held, forgetting, recovery, delegations.reversed())

    /**
     * A damaged pending mint is no store at all: one on a key a record holds, two out of handle order,
     * two on one key, one while a forgetAll is under way, one with no methods, one with a method twice,
     * one with a passkey's credential id and no rpId (no build writes that there), one whose salt is
     * cut short, and a pending mint in version 3, which has none.
     */
    @Test
    fun aDamagedPendingMintDoesNotDecode() {
        val m1 = M1_POINT + "00" + "00"
        val one = u32(1) + m1
        val damaged = mapOf(
            "a record's key" to pendingMint(handle = HANDLE_1),
            "out of order" to pendingMints(HANDLE_4 to one, HANDLE_3 to one),
            "one key twice" to pendingMints(HANDLE_3 to one, HANDLE_3 to one),
            "while wiping" to MAGIC + V4 + "01" + u32(0) + u32(0) + u32(1) + ascii(HANDLE_3) + SALT + one,
            "no methods" to pendingMint(methods = u32(0)),
            "a method twice" to pendingMint(methods = u32(2) + m1 + m1),
            "a credential id and no rpId" to pendingMint(methods = u32(1) + M2_POINT + "01" + u32(3) + "c0ffee" + "00"),
            "a short salt" to MAGIC + V4 + "00" + u32(0) + u32(0) + u32(1) + ascii(HANDLE_3) + SALT.take(30),
            "in version 3" to pendingMint(version = V4).replaceRange(6, 8, V3),
        )
        assertAll(
            { assertNotNull(PersonaStoreLayout.decode(pendingMint().hexToByteArray()), "control: the good vector decodes") },
            { assertNotNull(PersonaStoreLayout.decode(pendingMint(methods = one).hexToByteArray()), "control: one P-256 method decodes") },
            { assertEquals(2, PersonaStoreLayout.decode(pendingMints(HANDLE_3 to one, HANDLE_4 to one).hexToByteArray())?.pending?.size, "control: two sorted mints decode") },
            { assertNotNull(PersonaStoreLayout.decode(wiping(V4).hexToByteArray()), "control: wiping with no pending mint decodes") },
            { assertNotNull(PersonaStoreLayout.decode(pendingMint(version = V4).hexToByteArray()), "control: the good vector decodes in version 4") },
            { assertEquals(damaged.keys, damaged.filterValues { PersonaStoreLayout.decode(it.hexToByteArray()) == null }.keys) },
        )
    }

    /**
     * [PersonaStoreLayout.encode] refuses to write the two pending mints [PersonaStoreLayout.decode]
     * refuses to read, one on a key a record holds and two on one key: written, either would lock
     * every persona on the device out at the next open.
     */
    @Test
    fun aPendingMintDecodeRefusesIsNeverWritten() {
        val decoded = assertNotNull(PersonaStoreLayout.decode(pendingMint().hexToByteArray()))
        val mint = decoded.pending.single()
        val onARecordsKey = PersonaStoreLayout.PendingMint(PersonaKeyHandle(HANDLE_1), mint.plan)
        assertAll(
            { assertContentEquals(pendingMint().hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones, pending = listOf(mint)), "control: the good vector writes back") },
            { assertFailsWith<IllegalStateException>("on a record's key") { PersonaStoreLayout.encode(decoded.records, decoded.tombstones, pending = listOf(onARecordsKey)) } },
            { assertFailsWith<IllegalStateException>("one key twice") { PersonaStoreLayout.encode(decoded.records, decoded.tombstones, pending = listOf(mint, mint)) } },
        )
    }

    /**
     * A damaged rpId is no store at all, never a passkey read as a P-256 method: an empty one, one
     * past 255 bytes, one that is not UTF-8, a flag other than 0 or 1, or one cut short. Each is the
     * good vector with one field changed, and a store refuses to open over it.
     */
    @Test
    fun aDamagedRpIdDoesNotDecode() = runTest {
        val field = "01" + u16(9) + ascii("a.example")
        val good = forgetting(V3, rpId = "a.example")
        val prefix = good.substringBefore(field)
        val suffix = good.substringAfter(field)
        val damaged = mapOf(
            "empty" to prefix + "01" + u16(0) + suffix,
            "past 255 bytes" to prefix + "01" + u16(256) + "61".repeat(256) + suffix,
            "not UTF-8" to prefix + "01" + u16(2) + "c328" + suffix,
            "flag 2" to prefix + "02" + u16(9) + ascii("a.example") + suffix,
            "cut short" to prefix + "01" + u16(9) + ascii("a.exam"),
        )
        val opened = damaged.mapValues { (_, hex) ->
            val durable = InMemoryDurableStore().also { it.write(PersonaStore.DEFAULT_STORE_KEY, hex.hexToByteArray()) }
            try {
                PersonaStore.open(durable, InMemoryDeviceKeyStore(), FakeKeyScheme(Random(0)))
                null
            } catch (refused: IllegalStateException) {
                currentCoroutineContext().ensureActive()
                refused
            }
        }
        assertAll(
            { assertNotNull(PersonaStoreLayout.decode(good.hexToByteArray()), "control: the good vector decodes") },
            { assertEquals(damaged.keys, damaged.filterValues { PersonaStoreLayout.decode(it.hexToByteArray()) == null }.keys, "each damaged vector is not a store") },
            { assertTrue(opened.values.all { it != null }, "and opening over it throws: $opened") },
        )
    }

    @Test
    fun theTwoMarksReadBack() {
        fun marks(version: String): List<() -> Unit> {
            val wiping = assertNotNull(PersonaStoreLayout.decode(wiping(version).hexToByteArray()))
            val clearing = assertNotNull(PersonaStoreLayout.decode(clearing(version).hexToByteArray()))
            return listOf(
                { assertTrue(wiping.wiping && !wiping.clearing && wiping.records.isEmpty() && wiping.tombstones.isEmpty()) },
                { assertTrue(clearing.clearing && !clearing.wiping) },
                { assertEquals(listOf(A_ID), clearing.records.map { it.persona.value }) },
                { assertTrue(clearing.records.single().forgetting) },
                { assertContentEquals(clearing(V5).hexToByteArray(), PersonaStoreLayout.encode(clearing.records, clearing.tombstones, clearing = true)) },
            )
        }
        assertAll(
            *(marks(V2) + marks(V3) + marks(V4) + marks(V5)).toTypedArray(),
            { assertContentEquals(wiping(V5).hexToByteArray(), PersonaStoreLayout.wiping(emptyList())) },
            { assertNull(PersonaStoreLayout.decode(nextVersion(wiping(V5))), "control") },
            { assertNull(PersonaStoreLayout.decode(nextVersion(clearing(V5))), "control") },
        )
    }

    private companion object {
        // wire vectors: the stored personas
        const val A_ID = "persona:zGwDYe4bWdSqF7sacV4wadPoz92FvpfN7WyvRdQRouK6H"
        const val B_ID = "persona:z6c6SzQf6GkscYNQsswHHsnu95UbN39cnXEoCD4ySgaCG"
        const val DEVICE_ID = "0123456789abcdef0123456789abcdef"
        const val HANDLE_1 = "11111111111111111111111111111111"
        const val HANDLE_2 = "22222222222222222222222222222222"
        const val M1_POINT = "02500c8076c1c9c99e0525d26e196821387f9ff210548d9a5f44121a5fa9a28103"
        const val M2_POINT = "027aba52114614b95ed03a061a1ed0ea6f46c297b5cc7b56982b2d8c1702911670"

        /** Persona A's inception, the one statement of its graph. */
        const val A_INCEPTION =
            "000d6b75696c742f706572736f6e61010001010029024dc375c5bb6c50e58995e4323fd1d2273959b20e2ccfa8d85cad20d7cd6c21c9" +
                "0000000000000001000000000021024dc375c5bb6c50e58995e4323fd1d2273959b20e2ccfa8d85cad20d7cd6c21c900210290dce6" +
                "ff90a9ea3cac1fbdadb50daf0f934704c92123c9f617a5c3e9c84e241a000000101a2ac523b005b1a4614893e06d33b6a00000000102" +
                "4dc375c5bb6c50e58995e4323fd1d2273959b20e2ccfa8d85cad20d7cd6c21c90100400f1cb39ded3657e4e39f1e9d1b00bd5f22cf" +
                "b057b3ddb9bcfb01146b7b1f2067b7e19699e12f82c1d0b515c6bfb19a8c410c5e87a3cc281d9407f2ca15e0f44f"

        /** Persona B's inception and retirement, in hash order: its tombstone. */
        const val B_INCEPTION =
            "000d6b75696c742f706572736f6e6101000101002902e9ecbb0b533a94ca5effa024028e652aa1f9a2520e20e946f704480944a6d40a" +
                "000000000000000100000000002102e9ecbb0b533a94ca5effa024028e652aa1f9a2520e20e946f704480944a6d40a0021026a6584" +
                "704cd61f77bd789a346c494a0b325ddfe2de608578c0c91db163adf00300000010b3e050d80610d1483d6236e9b726ea0000000001" +
                "02e9ecbb0b533a94ca5effa024028e652aa1f9a2520e20e946f704480944a6d40a01004002a8302d1eee11dee8fbd1beff25a0ef24" +
                "7ac3e86169864c0f57e9b53ed5170268bebb7ed2da1cc8d579c146947ce5479aacc221d30680831a2f02f08af51321"
        const val B_RETIREMENT =
            "00146b75696c742f706572736f6e612d7265746972650100205347ec529c078cc4d12d4d74296e997f3d4bc92ff1c6b4abfe28136615" +
                "6c6d99000101002902e9ecbb0b533a94ca5effa024028e652aa1f9a2520e20e946f704480944a6d40a0000000000000002002053" +
                "47ec529c078cc4d12d4d74296e997f3d4bc92ff1c6b4abfe281366156c6d99004902e9ecbb0b533a94ca5effa024028e652aa1f9a2" +
                "520e20e946f704480944a6d40a00000000000000015347ec529c078cc4d12d4d74296e997f3d4bc92ff1c6b4abfe281366156c6d99" +
                "000102e9ecbb0b533a94ca5effa024028e652aa1f9a2520e20e946f704480944a6d40a0100400f517393b21111515f6645a12dccaf" +
                "c6c5e4bf76ff08c5c9fac94513e2ada6d25715f75a0967f8ac0b20fd3e6e17e5f2c37955083310dd352c64f2bfe8987b16"

        const val MAGIC = "4b5053"
        const val V2 = "02"
        const val V3 = "03"
        const val V4 = "04"
        const val V5 = "05"
        const val HANDLE_3 = "33333333333333333333333333333333"
        const val HANDLE_4 = "44444444444444444444444444444444"
        const val SALT = "000102030405060708090a0b0c0d0e0f"

        /** The inception hashes persona A's and B's ids name. */
        const val A_HASH = "ecc2da52e5977590c4005fd012e5c5fa9fb9495bb85049ff0d450ada20fd897a"
        const val B_HASH = "5347ec529c078cc4d12d4d74296e997f3d4bc92ff1c6b4abfe281366156c6d99"
        const val ID_1 = "01010101010101010101010101010101"
        const val ID_2 = "02020202020202020202020202020202"

        /** What versions 4 and 5 write after the tombstones: their pending mints, none here. */
        fun noPending(version: String): String = if (version >= V4) u32(0) else ""

        /** What version 5 writes at the end of a record: its delegations, none here. */
        fun noDelegations(version: String): String = if (version >= V5) u32(0) else ""

        /**
         * A delegation's wire, the `kuilt/grant` v2 layout written field by field as `DelegationTest`
         * documents it, then a constant 64-byte signature: [issuer]'s persona, signing with M1, delegates
         * `board:write` to [subject]'s for an hour. [scope] replaces the scope field; `02` makes it a pass.
         */
        fun delegation(issuer: String = A_HASH, subject: String = B_HASH, id: String, scope: String = "03" + "0b" + ascii("board:write")): String =
            "000b" + ascii("kuilt/grant") + "02" +
                "0042" + "02" + M1_POINT + issuer +
                "0021" + "02" + subject +
                u16(scope.length / 2) + scope +
                "0008" + "0000018bcfe56800" +
                "0008" + "0000018bd01c5680" +
                "0010" + id +
                "0000" +
                "5a".repeat(64)

        /** A third inception hash, after A's and B's in byte order. */
        const val C_HASH = "f0f1f2f3f4f5f6f7f8f9fafbfcfdfeffe0e1e2e3e4e5e6e7e8e9eaebecedeeef"
        val C_ID: String = PersonaId.of(StatementHash(C_HASH.hexToByteArray())).value

        /** One agent cutoff as version 6 writes it: the agent's inception hash, then the 8-byte cutoff. */
        fun cutoff(hash: String, cutoffHex: String): String = hash + cutoffHex

        /** Version 6 with persona A's record holding no delegations and [cutoffs] as written. */
        fun withCutoffs(vararg cutoffs: String): String =
            MAGIC + "06" + "00" + u32(1) + A_RECORD + u32(0) + u32(cutoffs.size) + cutoffs.joinToString("") + u32(0) + u32(0)

        /** Version 5 with persona A's record holding [wires] as its delegations, in that order. */
        fun withDelegations(vararg wires: String): String =
            MAGIC + V5 + "00" + u32(1) + A_RECORD + u32(wires.size) + wires.joinToString("") { statement(it) } + u32(0) + u32(0)

        fun u32(value: Int): String = value.toUInt().toString(16).padStart(8, '0')

        fun u16(value: Int): String = value.toUInt().toString(16).padStart(4, '0')

        fun ascii(value: String): String = value.encodeToByteArray().toHexString()

        fun statement(wire: String): String = u32(wire.length / 2) + wire

        /** Persona A's record, held, first generation, with no recovery methods: the same bytes in versions 2 to 4; version 5 adds [noDelegations]. */
        val A_RECORD: String = ascii(DEVICE_ID) + ascii(HANDLE_1) + u32(1) +
            u32(0) +
            u32(1) + statement(A_INCEPTION) +
            u32(0) +
            "00" +
            u32(0)

        /** One held record of persona A, first generation, nothing else, in version [version]. */
        fun held(version: String): String = MAGIC + version + "00" + u32(1) + A_RECORD + noDelegations(version) + u32(0) + noPending(version)

        val HELD: String = held(V2)
        val HELD_V3: String = held(V3)
        val HELD_V4: String = held(V4)
        val HELD_V5: String = held(V5)

        /**
         * Version 4 with persona A's record and one pending mint on another key: its handle, its
         * 16-byte salt, and two methods in the order its sources gave them, a passkey under
         * "a.example" with its credential id and then a P-256 method. [methods] replaces the methods
         * part, count included, for the damaged vectors.
         */
        fun pendingMint(
            handle: String = HANDLE_3,
            methods: String = u32(2) + M2_POINT + "01" + u32(3) + "c0ffee" + "01" + u16(9) + ascii("a.example") + M1_POINT + "00" + "00",
            version: String = V5,
        ): String = MAGIC + version + "00" + u32(1) + A_RECORD + noDelegations(version) + u32(0) + u32(1) + ascii(handle) + SALT + methods

        /** Version 5 with persona A's record and one pending mint per pair, a handle and its methods part, in the order given. */
        fun pendingMints(vararg mints: Pair<String, String>): String =
            MAGIC + V5 + "00" + u32(1) + A_RECORD + noDelegations(V5) + u32(0) + u32(mints.size) + mints.joinToString("") { (handle, methods) -> ascii(handle) + SALT + methods }

        /**
         * Persona A being forgotten in its second generation, with two recovery methods, and B's
         * tombstone. Version 3 follows each method's credential id with its rpId: `0x00` for none
         * (the first method), or `0x01`, a 2-byte length and the UTF-8 bytes ([rpId] for the second).
         */
        fun forgetting(version: String, rpId: String?, withPasskey: Boolean = true): String {
            fun rp(value: String?): String = when {
                version == V2 -> ""
                value == null -> "00"
                else -> "01" + u16(value.encodeToByteArray().size) + ascii(value)
            }
            val methods = if (withPasskey) {
                u32(2) + M1_POINT + "00" + rp(null) + M2_POINT + "01" + u32(3) + "c0ffee" + rp(rpId)
            } else {
                u32(1) + M1_POINT + "00" + rp(null)
            }
            return MAGIC + version + "00" + u32(1) +
                ascii(DEVICE_ID) + ascii(HANDLE_2) + u32(2) +
                u32(1) + ascii(HANDLE_1) +
                u32(1) + statement(A_INCEPTION) +
                u32(0) +
                "01" +
                methods +
                noDelegations(version) +
                u32(1) + u32(2) + statement(B_INCEPTION) + statement(B_RETIREMENT) +
                noPending(version)
        }

        val FORGETTING: String = forgetting(V2, rpId = null)

        /** A forgetAll under way, in version [version]: no records, no tombstones. */
        fun wiping(version: String): String = MAGIC + version + "01" + u32(0) + u32(0) + noPending(version)

        /** A forgetPersonas under way, with persona A marked, in version [version]. */
        fun clearing(version: String): String = MAGIC + version + "02" + u32(1) +
            ascii(DEVICE_ID) + ascii(HANDLE_1) + u32(1) +
            u32(0) +
            u32(1) + statement(A_INCEPTION) +
            u32(0) +
            "01" +
            u32(0) +
            noDelegations(version) +
            u32(0) +
            noPending(version)

        /** [hex] under the version after the newest this build reads, 6. */
        fun nextVersion(hex: String): ByteArray = hex.hexToByteArray().also { it[3] = 0x07 }
    }
}
