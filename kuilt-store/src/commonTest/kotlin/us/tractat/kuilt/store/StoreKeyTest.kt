package us.tractat.kuilt.store

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Which names a [StoreKey] accepts: any well-formed text, on every platform (#2514). A file store can
 * still fail to write a name accepted here, because it is empty or too long for the filesystem.
 */
class StoreKeyTest {

    @Test
    fun aNameThatIsNotWellFormedTextIsRefusedWhereItIsWritten() {
        assertAll(
            { assertFailsWith<IllegalArgumentException>("a lone high surrogate") { StoreKey("a\uD800b") } },
            { assertFailsWith<IllegalArgumentException>("a lone low surrogate") { StoreKey("a\uDC00b") } },
            { assertFailsWith<IllegalArgumentException>("an emoji cut in half") { StoreKey("🧵".take(1)) } },
        )
    }

    @Test
    fun everyWellFormedNameIsAccepted() {
        val names = listOf("otel/spans.v1", "мир", "🧵", "a b%2F", "UPPER_case", "\u0000", "")
        assertAll(*names.map { name -> { assertEquals(name, StoreKey(name).name) } }.toTypedArray())
    }
}
