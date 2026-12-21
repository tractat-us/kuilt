@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // virtual time

package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Android 12 and 13, which look up one service at a time on a connection and wait for ever for one that has gone. */
class LookupsTest {
    private val phone = service("phone")
    private val tablet = service("tablet")

    /** Refuses a second lookup while one is under way, as the real one does. */
    private class Line : LookupLine {
        var underWay: NsdService? = null
        private var answer: ((FoundPeer?) -> Unit)? = null
        var asked = 0

        override fun lookUp(service: NsdService, answer: (FoundPeer?) -> Unit) {
            asked++
            if (underWay != null) return answer(null)
            underWay = service
            this.answer = answer
        }

        fun answers(peer: FoundPeer?) {
            val waiting = checkNotNull(answer) { "nobody asked" }
            underWay = null
            answer = null
            waiting(peer)
        }
    }

    private val lines = mutableListOf<Line>()

    private fun lookups(most: Int = 4) = Lookups(most) { Line().also { lines += it } }

    /** The line that is looking up [service]. */
    private fun lineOf(service: NsdService) = lines.single { it.underWay == service }

    private class Following(val job: Job, private val got: List<FoundPeer?>) : List<FoundPeer?> by got

    private fun TestScope.following(lookups: Lookups, service: NsdService): Following {
        val got = mutableListOf<FoundPeer?>()
        return Following(backgroundScope.launch { lookups.follow(service).toList(got) }, got).also { runCurrent() }
    }

    private fun TestScope.settle(time: Duration = 1.seconds) {
        advanceTimeBy(time)
        runCurrent()
    }

    @Test
    fun aPeerThatNeverAnswersDoesNotHoldUpAnother() = runTest {
        val lookups = lookups()
        following(lookups, phone)
        val seen = following(lookups, tablet)
        lineOf(tablet).answers(peer("tablet"))
        settle()
        assertAll(
            { assertEquals(listOf<FoundPeer?>(peer("tablet")), seen.toList()) },
            { assertEquals(phone, lines.first().underWay, "the rig: it is still being waited for") },
        )
    }

    @Test
    fun aPeerIsAskedAgainSoThatItsNewPortAndItsSilenceAreNoticed() = runTest {
        val seen = following(lookups(), phone)
        lineOf(phone).answers(peer("phone"))
        settle(ASK_AGAIN)
        lineOf(phone).answers(peer("phone", port = 7001))
        settle(ASK_AGAIN + ANSWER_LIMIT)
        assertEquals(listOf(peer("phone"), peer("phone", port = 7001), null), seen.toList())
        // The same lookup, answered at last.
        lineOf(phone).answers(peer("phone", port = 7002))
        settle()
        assertAll(
            { assertEquals(peer("phone", port = 7002), seen.last()) },
            { assertEquals(1, lines.size, "a line whose lookup is over serves the next") },
        )
    }

    @Test
    fun aLookupNobodyWaitsForIsTakenOverByTheNextToAsk() = runTest {
        val lookups = lookups()
        following(lookups, phone).job.cancelAndJoin()
        val again = listOf(following(lookups, phone), following(lookups, phone))
        assertEquals(1, lines.sumOf { it.asked })
        lineOf(phone).answers(peer("phone"))
        settle()
        assertEquals(List(2) { listOf<FoundPeer?>(peer("phone")) }, again.map { it.toList() })
    }

    @Test
    fun whenEveryLineIsStuckTheNextOneWaitsForOne() = runTest {
        val lookups = lookups(most = 2)
        listOf(service("gone-1"), service("gone-2")).forEach { following(lookups, it).job.cancelAndJoin() }
        val seen = following(lookups, phone)
        settle(10.seconds)
        assertAll(
            { assertEquals(2, lines.size) },
            { assertEquals(listOf<FoundPeer?>(null), seen.toList()) },
        )
        lineOf(service("gone-1")).answers(null)
        settle()
        lineOf(phone).answers(peer("phone"))
        settle()
        assertEquals(peer("phone"), seen.last())
    }

    @Test
    fun aLookupThatFailsIsTriedAgainEverMoreSlowly() = runTest {
        var asked = 0
        val seen = mutableListOf<FoundPeer?>()
        val lookups = Lookups(most = 2) {
            LookupLine { _, answer ->
                asked++
                if (asked % 2 == 0) error("the system is gone")
                answer(null)
            }
        }
        backgroundScope.launch { lookups.follow(phone).toList(seen) }
        settle(1.hours)
        assertAll(
            { assertTrue(asked in 60..70, "asked $asked times in an hour") },
            { assertEquals(setOf<FoundPeer?>(null), seen.toSet()) },
        )
    }

    @Test
    fun aLinkLocalAddressIsGivenEveryInterfaceItCouldBeOnUnlessAndroidSaysWhich() {
        val (v4, global, known, unknown) = listOf("192.168.1.30", "fd00::7", "fe80::7%3", "fe80::8").map(InetAddress::getByName)
        val scoped = listOf(v4, global, known, unknown).withInterfaces { listOf(4, 5) }
        assertEquals(
            listOf(v4.address to 0, global.address to 0, known.address to 3, unknown.address to 4, unknown.address to 5).map { (address, scope) -> address.toList() to scope },
            scoped.map { it.address.toList() to ((it as? Inet6Address)?.scopeId ?: 0) },
        )
    }
}
