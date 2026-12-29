package us.tractat.kuilt.core

import kotlinx.coroutines.flow.MutableStateFlow
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a peer's sources come to, as they come, grow and go. */
class ArrivalTallyTest {
    private val bob = PeerId("bob")
    private val here = MutableStateFlow(setOf(PeerId("alice"), bob))
    private val tally = ArrivalTally<String>(here)

    private fun read(vararg sources: Pair<String, Long?>) = tally.read(bob) { mapOf(*sources) }

    @Test
    fun itIsTheSumOfItsSources() = assertEquals(listOf<Long?>(12, 20), listOf(read("a" to 10, "b" to 2), read("a" to 15, "b" to 5)))

    @Test
    fun aSourceThatGoesTakesNothingWithIt() =
        assertEquals(listOf<Long?>(12, 12, 13), listOf(read("a" to 10, "b" to 2), read("b" to 2), read("b" to 3)))

    @Test
    fun aSourceThatReplacesAnotherIsAddedFromZero() = assertEquals(listOf<Long?>(10, 13), listOf(read("a" to 10), read("b" to 3)))

    @Test
    fun aSourceThatStartsAgainIsAddedFromZero() = assertEquals(listOf<Long?>(10, 13, 14), listOf(read("a" to 10), read("a" to 3), read("a" to 4)))

    @Test
    fun aSourceThatCannotTellIsLeftOut() =
        assertAll(
            { assertEquals(null, read("a" to null)) },
            { assertEquals(5, read("a" to null, "b" to 5)) },
            { assertEquals(null, read("a" to null), "no other is left") },
            { assertEquals(null, read()) },
        )

    @Test
    fun aPeerThatIsNotHereHasNone() {
        here.value = setOf(PeerId("alice"))
        assertEquals(null, read("a" to 10))
    }

    @Test
    fun aPeerThatHasLeftStartsAgain() {
        read("a" to 10)
        here.value = setOf(PeerId("alice"))
        val away = read("a" to 11)
        here.value = setOf(PeerId("alice"), bob)
        assertAll(
            { assertEquals(null, away) },
            { assertEquals(3, read("b" to 3)) },
        )
    }
}
