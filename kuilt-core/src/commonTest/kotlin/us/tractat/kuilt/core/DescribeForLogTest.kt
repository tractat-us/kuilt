@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a log line says of a failure whose message a peer may have written (#4628). */
class DescribeForLogTest {
    @Test
    fun aShortMessageIsKeptWithItsClass() {
        assertEquals("IllegalArgumentException: 33 bytes, expected 32", IllegalArgumentException("33 bytes, expected 32").describeForLog())
        assertEquals("IllegalStateException", IllegalStateException().describeForLog())
    }

    @Test
    fun aLongMessageIsCutAndSaysHowLongItWas() {
        assertEquals("IllegalStateException: " + "x".repeat(200), IllegalStateException("x".repeat(200)).describeForLog())
        assertEquals(
            "IllegalStateException: " + "x".repeat(200) + "… (200000 characters)",
            IllegalStateException("x".repeat(200_000)).describeForLog(),
        )
    }

    @Test
    fun whatWouldBreakOrRearrangeTheLineIsEscaped() {
        // A line feed, a carriage return, a tab, NUL, an escape, NEL, Unicode's line separator and a right-to-left override.
        val message = listOf(0x0A, 0x0D, 0x09, 0x00, 0x1B, 0x85, 0x2028, 0x202E).joinToString("|") { it.toChar().toString() }

        assertEquals(
            "IllegalStateException: \\n|\\r|\\t|\\u0000|\\u001b|\\u0085|\\u2028|\\u202e",
            IllegalStateException(message).describeForLog(),
        )
    }

    @Test
    fun aMessageInAnyLanguageIsKeptAndNoCharacterIsCutInHalf() {
        assertEquals("IllegalStateException: Zürich 東京 😀", IllegalStateException("Zürich 東京 😀").describeForLog())
        assertEquals(
            "IllegalStateException: " + "x".repeat(199) + "… (201 characters)",
            IllegalStateException("x".repeat(199) + "😀").describeForLog(),
        )
    }

    /** On every target: the frames are the platform's own, and the messages are the cut and escaped ones. */
    @Test
    fun aTraceKeepsItsFramesAndHoldsEveryMessageCutAndEscaped() {
        val peers = "a\nforged line " + "x".repeat(5_000)
        val failure = IllegalStateException("wrapped: $peers", IllegalArgumentException(peers))
        failure.addSuppressed(UnsupportedOperationException("suppressed\nforged too"))

        val trace = failure.describeTraceForLog()

        assertEquals(emptyList(), trace.lines().filter { it.startsWith("forged") }, "lines the peer wrote")
        assertTrue("x".repeat(201) !in trace, "a message is not cut")
        listOf("wrapped: a\\nforged line", "IllegalArgumentException: a\\nforged line", "suppressed\\nforged too").forEach {
            assertTrue(it in trace, "`$it` is missing from:\n$trace")
        }
        assertTrue(trace.lines().size > 3, "no frames in:\n$trace")
    }

    @Test
    fun aTraceWhoseMessagesAreHarmlessIsLeftAsItIs() {
        val failure = IllegalStateException("bad argument", IllegalArgumentException("a"))

        assertEquals(failure.stackTraceToString(), failure.describeTraceForLog())
    }

    @Test
    fun aTraceWhoseCausesLoopEnds() {
        val outer = IllegalStateException("outer\nforged")
        outer.addSuppressed(IllegalArgumentException("inner", outer))

        assertTrue(outer.describeTraceForLog().lines().none { it.startsWith("forged") })
    }
}
