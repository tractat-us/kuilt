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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fixed bytes of versions 2 and 3 of [PersonaStoreLayout], which every later version must read. Each
 * store is written out field by field, never derived from the encoder; the statements inside are
 * opaque wire forms a [FakeKeyScheme] signed once. Each vector is decoded and re-encoded: a version 3
 * vector to the same bytes, a version 2 one to the version 3 bytes of the same store, since the
 * encoder writes only the current version. Each has a negative control: the same bytes under the
 * next version byte decode to `null`.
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
            { assertContentEquals(HELD_V3.hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones), "written back as version 3") },
            { assertContentEquals(HELD_V3.hexToByteArray(), PersonaStoreLayout.encode(assertNotNull(PersonaStoreLayout.decode(HELD_V3.hexToByteArray())).records, emptyList())) },
            { assertNull(PersonaStoreLayout.decode(nextVersion(HELD_V3)), "control") },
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
                val again = PersonaStoreLayout.encode(decoded.records, decoded.tombstones)
                assertEquals(record.recovery, PersonaStoreLayout.decode(again)?.records?.single()?.recovery, "written back as version 3, without it")
                assertFalse("c0ffee" in again.toHexString(), "its credential id is gone")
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
        val decoded = assertNotNull(PersonaStoreLayout.decode(bytes.hexToByteArray()))
        val record = decoded.records.single()
        assertAll(
            { assertEquals(listOf(M1_POINT, M2_POINT), record.recovery.map { it.method.compressedPoint().toHexString() }) },
            { assertEquals(listOf(null, "c0ffee"), record.recovery.map { (it as? RecordedRecovery.Passkey)?.credentialId?.toHexString() }) },
            { assertEquals(listOf(null, "a.example"), record.recovery.map { (it as? RecordedRecovery.Passkey)?.rpId }) },
            { assertTrue(record.recovery.first() is RecordedRecovery.P256, "control: the method with neither field is P-256") },
            { assertContentEquals(bytes.hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones)) },
            { assertNull(PersonaStoreLayout.decode(nextVersion(bytes)), "control") },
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
                { assertContentEquals(clearing(V3).hexToByteArray(), PersonaStoreLayout.encode(clearing.records, clearing.tombstones, clearing = true)) },
            )
        }
        assertAll(
            *(marks(V2) + marks(V3)).toTypedArray(),
            { assertContentEquals(wiping(V3).hexToByteArray(), PersonaStoreLayout.wiping()) },
            { assertNull(PersonaStoreLayout.decode(nextVersion(wiping(V3))), "control") },
            { assertNull(PersonaStoreLayout.decode(nextVersion(clearing(V3))), "control") },
        )
    }

    private companion object {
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

        fun u32(value: Int): String = value.toUInt().toString(16).padStart(8, '0')

        fun u16(value: Int): String = value.toUInt().toString(16).padStart(4, '0')

        fun ascii(value: String): String = value.encodeToByteArray().toHexString()

        fun statement(wire: String): String = u32(wire.length / 2) + wire

        /** One held record of persona A, first generation, nothing else, in version [version]. */
        fun held(version: String): String = MAGIC + version + "00" + u32(1) +
            ascii(DEVICE_ID) + ascii(HANDLE_1) + u32(1) +
            u32(0) +
            u32(1) + statement(A_INCEPTION) +
            u32(0) +
            "00" +
            u32(0) +
            u32(0)

        val HELD: String = held(V2)
        val HELD_V3: String = held(V3)

        /**
         * Persona A being forgotten in its second generation, with two recovery methods, and B's
         * tombstone. Version 3 follows each method's credential id with its rpId: `0x00` for none
         * (the first method), or `0x01`, a 2-byte length and the UTF-8 bytes ([rpId] for the second).
         */
        fun forgetting(version: String, rpId: String?): String {
            fun rp(value: String?): String = when {
                version == V2 -> ""
                value == null -> "00"
                else -> "01" + u16(value.encodeToByteArray().size) + ascii(value)
            }
            return MAGIC + version + "00" + u32(1) +
                ascii(DEVICE_ID) + ascii(HANDLE_2) + u32(2) +
                u32(1) + ascii(HANDLE_1) +
                u32(1) + statement(A_INCEPTION) +
                u32(0) +
                "01" +
                u32(2) + M1_POINT + "00" + rp(null) + M2_POINT + "01" + u32(3) + "c0ffee" + rp(rpId) +
                u32(1) + u32(2) + statement(B_INCEPTION) + statement(B_RETIREMENT)
        }

        val FORGETTING: String = forgetting(V2, rpId = null)

        /** A forgetAll under way, in version [version]: no records, no tombstones. */
        fun wiping(version: String): String = MAGIC + version + "01" + u32(0) + u32(0)

        /** A forgetPersonas under way, with persona A marked, in version [version]. */
        fun clearing(version: String): String = MAGIC + version + "02" + u32(1) +
            ascii(DEVICE_ID) + ascii(HANDLE_1) + u32(1) +
            u32(0) +
            u32(1) + statement(A_INCEPTION) +
            u32(0) +
            "01" +
            u32(0) +
            u32(0)

        fun nextVersion(hex: String): ByteArray = hex.hexToByteArray().also { it[3] = (it[3] + 1).toByte() }
    }
}
