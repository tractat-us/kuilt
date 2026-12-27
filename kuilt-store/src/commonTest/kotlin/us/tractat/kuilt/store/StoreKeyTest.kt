package us.tractat.kuilt.store

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Which names a [StoreKey] accepts. The answer is the same for every store and every platform, so a
 * name that passes over an [InMemoryDurableStore] in a test cannot be refused by a file store later (#2514).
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
