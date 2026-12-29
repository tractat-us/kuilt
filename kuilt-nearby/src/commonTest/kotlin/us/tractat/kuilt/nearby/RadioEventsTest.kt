@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the radio's callback thread tells is read whole, or its reader is told that it is not (#4657). */
class RadioEventsTest {

    /** An event weighs its own value, and a queue holds a hundred of them with nothing in them. */
    private val events = RadioEvents<Int>("test", mostWaiting = 100 * RadioEvents.EVENT_BYTES) { it }

    /** A reader that takes nothing until [gate] opens. It gives what it read, and how that ended. */
    private fun TestScope.reader(gate: CompletableDeferred<Unit>) = async(start = CoroutineStart.UNDISPATCHED) {
        val read = mutableListOf<Int>()
        val end = try {
            events.events.collect {
                gate.await()
                read += it
            }
            null
        } catch (overflow: RadioEventsOverflowException) {
            overflow
        }
        read to end
    }

    @Test
    fun aSlowReaderGetsAllThatFits() = runTest {
        val gate = CompletableDeferred<Unit>()
        val read = async(start = CoroutineStart.UNDISPATCHED) {
            events.events.take(100).toList().also { assertTrue(gate.isCompleted) }
        }
        repeat(100) { events.tell(0) }
        gate.complete(Unit)

        assertEquals(List(100) { 0 }, read.await())
    }

    @Test
    fun aReaderThatIsTooFarBehindIsToldAndKeepsWhatCameBefore() = runTest {
        val gate = CompletableDeferred<Unit>()
        val reader = reader(gate)
        // The first goes to the reader at once, and no longer waits.
        repeat(102) { events.tell(0) }
        gate.complete(Unit)

        val (read, end) = reader.await()
        assertAll(
            { assertEquals(100, read.size, "what fitted") },
            { assertIs<RadioEventsOverflowException>(end) },
        )
    }

    /** One large payload is worth many small events. */
    @Test
    fun whatAnEventHoldsCounts() = runTest {
        val gate = CompletableDeferred<Unit>()
        val reader = reader(gate)
        events.tell(100 * RadioEvents.EVENT_BYTES.toInt())
        gate.complete(Unit)

        assertIs<RadioEventsOverflowException>(reader.await().second)
    }

    @Test
    fun aReaderThatIsTooFarBehindCostsTheOthersNothing() = runTest {
        val stuck = reader(CompletableDeferred())
        val read = mutableListOf<Int>()
        val prompt = launch(start = CoroutineStart.UNDISPATCHED) { events.events.collect { read += it } }

        repeat(300) {
            events.tell(1)
            runCurrent()
        }

        assertEquals(300, read.size)
        stuck.cancel()
        prompt.cancel()
    }

    @Test
    fun whatHasBeenReadNoLongerCounts() = runTest {
        val read = mutableListOf<Int>()
        val reading = launch(start = CoroutineStart.UNDISPATCHED) { events.events.collect { read += it } }
        repeat(1_000) {
            events.tell(it)
            runCurrent()
        }
        assertEquals(List(1_000) { it }, read)
        reading.cancel()
    }

    /** A reader hears of what comes from its start on, and nothing is kept for one that may come. */
    @Test
    fun nothingWaitsForAReaderThatIsNotThere() = runTest {
        repeat(1_000) { events.tell(1) }
        val next = async(start = CoroutineStart.UNDISPATCHED) { events.events.first() }
        events.tell(2)
        assertEquals(2, next.await())

        // It has ended, so the next ones wait for nobody.
        val gate = CompletableDeferred(Unit)
        val reader = reader(gate)
        events.tell(3)
        runCurrent()
        assertTrue(reader.isActive)
        reader.cancel()
    }

    /** A radio outlives its sessions, so one that is over must not go on collecting events. */
    @Test
    fun aReaderThatHasEndedKeepsNothing() = runTest {
        var weighed = 0
        val counted = RadioEvents<Int>("test") { 0.also { weighed++ } }
        val reader = launch(start = CoroutineStart.UNDISPATCHED) { counted.events.collect {} }
        counted.tell(1)
        assertTrue(weighed > 0, "rig: an event is weighed for each reader")
        reader.cancelAndJoin()
        weighed = 0

        counted.tell(2)

        assertEquals(0, weighed)
    }

    /** On an unconfined dispatcher a reader runs, and may end, while the event is still being handed out. */
    @Test
    fun aReaderThatEndsOnAnEventCostsTheNextOneNothing() = runTest {
        val first = async(UnconfinedTestDispatcher(testScheduler)) { events.events.first() }
        val second = async(UnconfinedTestDispatcher(testScheduler)) { events.events.first() }

        events.tell(7)

        assertEquals(listOf(7, 7), listOf(first.await(), second.await()))
    }
}
