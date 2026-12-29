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
        assertEquals(10, silence.at(now = 10, heardAtNow = 0, pingWaits = false))
        assertEquals(10, silence.at(now = 25, heardAtNow = 0, pingWaits = true))
        assertEquals(20, silence.at(now = 35, heardAtNow = 0, pingWaits = false))
    }

    @Test
    fun theExcuseEnds() {
        silence.at(now = 0, heardAtNow = 0, pingWaits = false)
        val waits = (1..4).map { silence.at(now = it * 60L, heardAtNow = 0, pingWaits = true) }
        assertEquals(listOf(0L, 20L, 80L, 140L), waits)
    }

    @Test
    fun aSignOfLifeStartsTheExcuseAgain() {
        silence.at(now = 0, heardAtNow = 0, pingWaits = false)
        silence.at(now = 100, heardAtNow = 0, pingWaits = true)
        assertAll(
            { assertEquals(0, silence.at(now = 200, heardAtNow = 150, pingWaits = true), "only what came after the sign can be excused") },
            { assertEquals(0, silence.at(now = 250, heardAtNow = 150, pingWaits = true)) },
            { assertEquals(10, silence.at(now = 260, heardAtNow = 150, pingWaits = true)) },
        )
    }
}
