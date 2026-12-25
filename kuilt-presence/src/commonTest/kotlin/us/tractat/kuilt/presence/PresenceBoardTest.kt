@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.presence

import us.tractat.kuilt.gossip.RelayPolicy
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The rows, their timers and this device's own numbers, on clocks the test moves by hand. */
class PresenceBoardTest {
    private val ada = PresentDevice(fakeDidKey(1), "ada".encodeToByteArray())
    private val bob = PresentDevice(fakeDidKey(2), "bob".encodeToByteArray())

    /** Present after [move]s, each of which moves a 15 s row's clocks in its own way. */
    private fun presentAfter(vararg move: HandClocks.() -> Unit): List<Boolean> {
        val clocks = HandClocks()
        val board = board(clocks, 60.seconds)
        board.hear(ada, 15.seconds)
        return move.map {
            clocks.it()
            board.dropLapsed()
            ada.author in board.present()
        }
    }

    /** Asleep, a phone's monotonic clock may stop while the wall clock moves on. */
    @Test
    fun timersCountSleep() {
        val monotonicStopped = presentAfter({ wall += 14_999.milliseconds }, { wall += 1.milliseconds })
        val wallStopped = presentAfter({ monotonic += 14_999.milliseconds }, { monotonic += 1.milliseconds })
        val wallSetBack = presentAfter(
            { wall -= 3.hours; monotonic += 14_999.milliseconds },
            { monotonic += 1.milliseconds },
        )
        // 8 s asleep and then 8 s awake: the monotonic clock alone saw 8 s.
        val sleptThenWoke = presentAfter({ wall += 8.seconds }, { wall += 8.seconds; monotonic += 8.seconds })
        assertAll(
            { assertEquals(listOf(true, false), monotonicStopped, "the wall clock alone ends the row") },
            { assertEquals(listOf(true, false), wallStopped, "the monotonic clock alone ends the row") },
            { assertEquals(listOf(true, false), wallSetBack, "a wall clock set back lengthens nothing") },
            { assertEquals(listOf(true, false), sleptThenWoke) },
        )
    }

    @Test
    fun aRowThatLapsedStaysGoneWhenTheClockIsSetBack() =
        assertEquals(listOf(false, false), presentAfter({ wall += 1.days }, { wall -= 1.days }))

    @Test
    fun aRowIsShownForItsLeaseOrTheReadersLongest() {
        val clocks = HandClocks()
        val board = board(clocks, 60.seconds)
        board.hear(ada, Int.MAX_VALUE.milliseconds)
        board.hear(bob, 15.seconds)
        val first = board.dropLapsed()
        clocks.monotonic += 15.seconds
        val second = board.dropLapsed()
        val left = board.present()
        clocks.monotonic += 45.seconds
        val third = board.dropLapsed()
        assertAll(
            { assertEquals(15.seconds, first, "the next to go is the shortest") },
            { assertEquals(45.seconds, second) },
            { assertEquals(mapOf(ada.author to ada), left) },
            { assertNull(third, "a lease of 24 days is cut to a minute") },
            { assertEquals(emptyMap(), board.present()) },
        )
    }

    @Test
    fun aNewEntryReplacesTheRowAndADepartureRemovesIt() {
        val clocks = HandClocks()
        val board = board(clocks, 60.seconds)
        board.hear(ada, 15.seconds)
        clocks.monotonic += 10.seconds
        val renamed = PresentDevice(ada.author, "ada, away".encodeToByteArray())
        board.hear(renamed, 15.seconds)
        clocks.monotonic += 10.seconds
        board.dropLapsed()
        val afterNew = board.present()
        board.hear(PresentDevice(ada.author, ByteArray(0)), Duration.ZERO)
        assertAll(
            { assertEquals(mapOf(ada.author to renamed), afterNew, "with a timer of its own") },
            { assertEquals(emptyMap(), board.present()) },
        )
    }

    @Test
    fun ownNumbersRiseWhateverTheClockDoes() {
        val clocks = HandClocks()
        val now = START.toEpochMilliseconds()
        val counter = OwnCounter(clocks)
        val sameInstant = List(3) { counter.next() }
        clocks.wall -= 1.days
        val setBack = counter.next()
        clocks.wall += 2.days
        val ahead = counter.next()
        counter.passed(5)
        val passedOlder = counter.next()
        counter.passed(ahead + 1_000)
        val passedNewer = counter.next()
        counter.passed(Long.MAX_VALUE)
        assertAll(
            { assertEquals(listOf(now, now + 1, now + 2), sameInstant) },
            { assertEquals(now + 3, setBack) },
            { assertEquals(now + 1.days.inWholeMilliseconds, ahead) },
            { assertEquals(ahead + 1, passedOlder, "an old number of its own moves nothing") },
            { assertEquals(ahead + 1_001, passedNewer) },
            { assertEquals(Long.MAX_VALUE, counter.next(), "and does not wrap") },
        )
    }

    @Test
    fun aConfigThatCannotKeepItsPromiseIsRefused() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { PresenceConfig(maxLease = 60.seconds, forgetAfter = 119_999.milliseconds) } },
            { assertEquals(120.seconds, PresenceConfig(maxLease = 60.seconds, forgetAfter = 120.seconds).forgetAfter, "control") },
            { assertFailsWith<IllegalArgumentException> { PresenceConfig(lease = 61.seconds) } },
            { assertFailsWith<IllegalArgumentException> { PresenceConfig(lease = 2.milliseconds) } },
            { assertFailsWith<IllegalArgumentException> { PresenceConfig(maxLease = 30.days, forgetAfter = 90.days) } },
            { assertFailsWith<IllegalArgumentException> { PresenceConfig(maxValueBytes = -1) } },
            { assertFailsWith<IllegalArgumentException> { PresenceConfig(maxValueBytes = 65_536) } },
            { assertFailsWith<IllegalArgumentException> { PresenceConfig(maxAuthors = 0) } },
        )
    }

    /** The relay is told the config's own bounds, and not left on its defaults. */
    @Test
    fun theRelayIsGivenTheConfigsBounds() {
        val config = PresenceConfig(forgetAfter = 7.hours, maxAuthors = 77)
        val relay: RelayPolicy.NewestPerAuthor = presenceRelay(BOARD, config, KeyScheme.P256)
        assertAll(
            { assertEquals(7.hours, relay.forgetAfter) },
            { assertEquals(77, relay.maxAuthors) },
        )
    }
}
