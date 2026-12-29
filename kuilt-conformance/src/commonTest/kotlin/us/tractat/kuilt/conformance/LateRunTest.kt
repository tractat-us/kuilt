package us.tractat.kuilt.conformance

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/** [wrongAfterACrossing] lets one late run pass at one end, and nothing else. */
class LateRunTest {
    private val sent = List(5) { "$it" }

    @Test
    fun oneRunFromTheStartMayComeLate() = passes(firstLinks = true, "01234", "10234", "20134", "23014", "23401", "12340", "40123")

    @Test
    fun overAnOldLinkTheRunMayStartLater() = passes(firstLinks = false, "01234", "20134", "02134", "03124", "01342")

    @Test
    fun nothingElseMay() = assertAll(
        *listOf("", "0123", "1234", "2013", "012344", "001234", "001122", "201344", "20314", "21034", "43210", "2x134", "0123x").map { heard ->
            { assertEquals(false, isFine(heard, firstLinks = false), heard) }
        }.toTypedArray(),
    )

    @Test
    fun betweenStrangersTheRunStartsAtTheFirstFrame() = assertAll(
        { assertEquals(false, isFine("02134", firstLinks = true)) },
        { assertEquals(true, isFine("02134", firstLinks = false)) },
    )

    @Test
    fun oneOfTheTwoEndsHasThemInOrder() {
        val late = "20134".map { "$it" }
        assertAll(
            { assertEquals(null, wrongAfterACrossing(listOf(sent, late), sent, firstLinks = true)) },
            { assertEquals(null, wrongAfterACrossing(listOf(late, sent), sent, firstLinks = true)) },
            { assertEquals(false, wrongAfterACrossing(listOf(late, late), sent, firstLinks = true) == null) },
        )
    }

    private fun passes(firstLinks: Boolean, vararg heard: String) =
        assertAll(*heard.map { { assertEquals(true, isFine(it, firstLinks), it) } }.toTypedArray())

    private fun isFine(heard: String, firstLinks: Boolean): Boolean =
        wrongAfterACrossing(listOf(sent, heard.map { "$it" }), sent, firstLinks) == null
}
