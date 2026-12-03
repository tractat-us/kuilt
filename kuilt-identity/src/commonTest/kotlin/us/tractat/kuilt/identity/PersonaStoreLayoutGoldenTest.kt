@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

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
 * Fixed bytes of version 2 of [PersonaStoreLayout], which every later version must read. Each store is
 * written out field by field, never derived from the encoder; the statements inside are opaque wire
 * forms a [FakeKeyScheme] signed once. Each vector is decoded, re-encoded to the same bytes, and has a
 * negative control: the same bytes under the next version byte decode to `null`.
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
            { assertContentEquals(HELD.hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones)) },
            { assertNull(PersonaStoreLayout.decode(nextVersion(HELD)), "control") },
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
            { assertEquals(listOf(M1_POINT, M2_POINT), record.recovery.map { it.method.compressedPoint().toHexString() }) },
            { assertEquals(listOf(null, "c0ffee"), record.recovery.map { it.credentialId?.toHexString() }) },
            { assertEquals(listOf(B_ID), decoded.tombstones.map { it.persona.value }) },
            { assertEquals(2, decoded.tombstones.single().statements.size) },
            { assertContentEquals(FORGETTING.hexToByteArray(), PersonaStoreLayout.encode(decoded.records, decoded.tombstones)) },
            { assertNull(PersonaStoreLayout.decode(nextVersion(FORGETTING)), "control") },
        )
    }

    @Test
    fun theTwoMarksReadBack() {
        val wiping = assertNotNull(PersonaStoreLayout.decode(WIPING.hexToByteArray()))
        val clearing = assertNotNull(PersonaStoreLayout.decode(CLEARING.hexToByteArray()))
        assertAll(
            { assertTrue(wiping.wiping && !wiping.clearing && wiping.records.isEmpty() && wiping.tombstones.isEmpty()) },
            { assertContentEquals(WIPING.hexToByteArray(), PersonaStoreLayout.wiping()) },
            { assertTrue(clearing.clearing && !clearing.wiping) },
            { assertEquals(listOf(A_ID), clearing.records.map { it.persona.value }) },
            { assertTrue(clearing.records.single().forgetting) },
            { assertContentEquals(CLEARING.hexToByteArray(), PersonaStoreLayout.encode(clearing.records, clearing.tombstones, clearing = true)) },
            { assertNull(PersonaStoreLayout.decode(nextVersion(WIPING)), "control") },
            { assertNull(PersonaStoreLayout.decode(nextVersion(CLEARING)), "control") },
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

        fun u32(value: Int): String = value.toUInt().toString(16).padStart(8, '0')

        fun ascii(value: String): String = value.encodeToByteArray().toHexString()

        fun statement(wire: String): String = u32(wire.length / 2) + wire

        /** One held record of persona A, first generation, nothing else. */
        val HELD: String = MAGIC + V2 + "00" + u32(1) +
            ascii(DEVICE_ID) + ascii(HANDLE_1) + u32(1) +
            u32(0) +
            u32(1) + statement(A_INCEPTION) +
            u32(0) +
            "00" +
            u32(0) +
            u32(0)

        /** Persona A being forgotten in its second generation, with two recovery methods, and B's tombstone. */
        val FORGETTING: String = MAGIC + V2 + "00" + u32(1) +
            ascii(DEVICE_ID) + ascii(HANDLE_2) + u32(2) +
            u32(1) + ascii(HANDLE_1) +
            u32(1) + statement(A_INCEPTION) +
            u32(0) +
            "01" +
            u32(2) + M1_POINT + "00" + M2_POINT + "01" + u32(3) + "c0ffee" +
            u32(1) + u32(2) + statement(B_INCEPTION) + statement(B_RETIREMENT)

        /** A forgetAll under way: no records, no tombstones. */
        val WIPING: String = MAGIC + V2 + "01" + u32(0) + u32(0)

        /** A forgetPersonas under way, with persona A marked. */
        val CLEARING: String = MAGIC + V2 + "02" + u32(1) +
            ascii(DEVICE_ID) + ascii(HANDLE_1) + u32(1) +
            u32(0) +
            u32(1) + statement(A_INCEPTION) +
            u32(0) +
            "01" +
            u32(0) +
            u32(0)

        fun nextVersion(hex: String): ByteArray = hex.hexToByteArray().also { it[3] = 3 }
    }
}
