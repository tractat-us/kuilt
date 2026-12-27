package us.tractat.kuilt.warp

import us.tractat.kuilt.warp.test.WasmKernelFixtures
import kotlin.test.Test
import kotlin.test.assertFailsWith

class Wasm3PaddedSectionTest {

    /**
     * [WasmKernelFixtures.TABLE_NO_MAX] with its type section's size written in five bytes, the last
     * setting bit 32. wasm3 drops that bit and accepts the module; the other engines refuse it.
     */
    @Test
    fun aTableHiddenBehindAPaddedSectionSizeIsRefused() {
        val plain = WasmKernelFixtures.TABLE_NO_MAX
        val size = plain[SIZE_AT].toInt()
        val padded = byteArrayOf((size or 0x80).toByte(), 0x80.toByte(), 0x80.toByte(), 0x80.toByte(), 0x10)
        assertFailsWith<WasmLoadException> {
            Wasm3WasmRuntime().load(plain.copyOfRange(0, SIZE_AT) + padded + plain.copyOfRange(SIZE_AT + 1, plain.size))
        }
    }

    private companion object {
        /** After the 8-byte header and the type section's id. */
        const val SIZE_AT = 9
    }
}
