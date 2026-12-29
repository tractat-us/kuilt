package us.tractat.kuilt.liveness

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/** What [Silence] holds against a peer. */
class SilenceTest {
    private val silence = Silence(longestExcuse = 100.milliseconds)

    @Test
    fun theTimeWithAPingWaitingHereDoesNotCount() {
        assertEquals(10, silence.at(now = 10, heardAtNow = 0, pingWaits = false, canTell = true))
        assertEquals(10, silence.at(now = 25, heardAtNow = 0, pingWaits = true, canTell = true))
        assertEquals(20, silence.at(now = 35, heardAtNow = 0, pingWaits = false, canTell = false))
    }

    /** Its answer is still to come. */
    @Test
    fun itStartsAgainOnceThePingHasGone() {
        silence.at(now = 10, heardAtNow = 0, pingWaits = false, canTell = true)
        silence.at(now = 25, heardAtNow = 0, pingWaits = true, canTell = true)
        assertAll(
            { assertEquals(0, silence.at(now = 35, heardAtNow = 0, pingWaits = false, canTell = true)) },
            { assertEquals(10, silence.at(now = 45, heardAtNow = 0, pingWaits = false, canTell = true)) },
        )
    }

    /** While this end sends all the time, the next ping waits as well. The last one is still unanswered. */
    @Test
    fun onlyOneWaitIsExcusedUntilTheNextSignOfLife() {
        silence.at(now = 0, heardAtNow = 0, pingWaits = false, canTell = true)
        silence.at(now = 10, heardAtNow = 0, pingWaits = true, canTell = true)
        val out = silence.at(now = 20, heardAtNow = 0, pingWaits = false, canTell = true)
        val waitsAgain = listOf(30L, 40L).map { silence.at(now = it, heardAtNow = 0, pingWaits = true, canTell = true) }
        val outAgain = silence.at(now = 50, heardAtNow = 0, pingWaits = false, canTell = true)
        silence.at(now = 60, heardAtNow = 55, pingWaits = false, canTell = true)
        val afterASign = silence.at(now = 70, heardAtNow = 55, pingWaits = true, canTell = true)
        assertAll(
            { assertEquals(0, out) },
            { assertEquals(listOf(10L, 20L), waitsAgain) },
            { assertEquals(30, outAgain, "nor does the silence start again when the second one gets out") },
            { assertEquals(5, afterASign, "the 5 before the ping waited") },
        )
    }

    @Test
    fun theExcuseEnds() {
        silence.at(now = 0, heardAtNow = 0, pingWaits = false, canTell = true)
        val waits = (1..4).map { silence.at(now = it * 60L, heardAtNow = 0, pingWaits = true, canTell = true) }
        assertEquals(listOf(0L, 20L, 80L, 140L), waits)
    }

    @Test
    fun aSignOfLifeStartsTheExcuseAgain() {
        silence.at(now = 0, heardAtNow = 0, pingWaits = false, canTell = true)
        silence.at(now = 100, heardAtNow = 0, pingWaits = true, canTell = true)
        assertAll(
            { assertEquals(0, silence.at(now = 200, heardAtNow = 150, pingWaits = true, canTell = true), "only what came after the sign can be excused") },
            { assertEquals(0, silence.at(now = 250, heardAtNow = 150, pingWaits = true, canTell = true)) },
            { assertEquals(10, silence.at(now = 260, heardAtNow = 150, pingWaits = true, canTell = true)) },
        )
    }
}
