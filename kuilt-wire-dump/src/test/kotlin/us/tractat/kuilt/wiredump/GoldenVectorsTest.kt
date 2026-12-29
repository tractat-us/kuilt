package us.tractat.kuilt.wiredump

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which literals of a source are wire vectors. */
class GoldenVectorsTest {

    @Test
    fun everyKindOfLiteralBetweenTheLinesIsAVector() = assertEquals(
        listOf("bf63666d74", "-1469598103934665603", "0xcbf29ce4", "3", "true", "'K'", "a \\\"quoted\\\" 5", "one", "two"),
        vectors(
            """
            val before = 7
            // wire vectors: all
            /* no "comment" 9 */ val v3 = "bf63" + // nor "this"
                "666d74"
            f(-1_469_598_103_934_665_603L, 0xCBF29CE4uL, 3, x - y, true, 'K', "a \"quoted\" 5", TQ
                one
                  two
            TQ)
            // end of wire vectors
            val after = 8
            """,
        ).groups["all"],
    )

    @Test
    fun aGroupEndsAtTheNextLineOrWithTheFile() {
        val groups = vectors("// wire vectors: one\nf(1)\n// wire vectors: two\nf(2)\n// not wire vectors: only inputs\nf(3)").groups
        assertEquals(mapOf("one" to listOf("1"), "two" to listOf("2")), groups)
    }

    @Test
    fun aLongHexStringOutsideOfEveryStretchIsUnregistered() {
        val hex = "00112233445566778899"
        assertEquals(listOf(hex, hex), vectors("f(\"$hex\")\n// wire vectors: a\nf(\"$hex\")\n// end of wire vectors\nf(\"0011\", \"$hex\")").unregistered)
        assertEquals(emptyList(), vectors("// not wire vectors: a key\nf(\"$hex\")").unregistered)
    }

    @Test
    fun aLineWithoutANameAndANameUsedTwiceAreMistakes() {
        assertEquals(1, vectors("// not wire vectors:\n").mistakes.size)
        assertEquals(1, vectors("// wire vectors: a\n// wire vectors: a\n").mistakes.size)
        assertEquals(emptyList(), vectors("// wire vectors: a\n// end of wire vectors\n").mistakes)
    }

    @Test
    fun aGroupMayGainLiteralsAnywhereAndLoseOrSwapNone() {
        fun lost(vararg now: String) = GoldenVectors.lost(listOf("3", "5", "3"), now.toList())
        assertEquals(emptyList(), lost("1", "3", "4", "5", "3", "9"))
        assertEquals(listOf("5"), lost("3", "15", "3"))
        assertEquals(listOf("3"), lost("3", "3", "5"), "another order")
    }

    /** A long vector must not cost a stack frame for each character. */
    @Test
    fun aVeryLongLiteralIsRead() =
        assertTrue(vectors("// wire vectors: a\nf(\"${"ab".repeat(200_000)}\")").groups.getValue("a").single().length == 400_000)

    private fun vectors(text: String) = GoldenVectors(text.trimIndent().replace("TQ", "\"\"\""))
}
