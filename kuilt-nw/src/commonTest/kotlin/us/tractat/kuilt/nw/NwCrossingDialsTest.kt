package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Two phones find each other, and both dial, over a radio that takes its time (#4572). Each sends a number to the room every few milliseconds.
 * Whatever the times and the draw are, each app gets the other's numbers in the order in which they were sent, and none twice.
 */
class NwCrossingDialsTest {

    @Test
    fun numbersStayInOrderAsTwoPhonesMeet() = nwTest { check { } }

    /** The network changes, so every connection is gone at once, and both phones dial again. */
    @Test
    fun numbersStayInOrderAsTheNetworkChanges() = nwTest { check { radio.dropAllLinks() } }

    /** One phone sleeps for long enough to be let go. The other one dials it all the while, and its radio takes the calls. */
    @Test
    fun numbersStayInOrderAsAPhoneWakes() = nwTest { check(seeds = 0..14) { sleepsForAWhile(it) } }

    /** The same with other seeds. In one test, all thirty took longer than a test may on a slow machine. */
    @Test
    fun numbersStayInOrderAsAnotherPhoneWakes() = nwTest { check(seeds = 15..29) { sleepsForAWhile(it) } }

    private suspend fun Room.sleepsForAWhile(random: Random) {
        phones.last().awake.value = false
        delay(random.nextInt(9_000, 25_000).milliseconds)
        phones.last().awake.value = true
    }

    private suspend fun TestScope.check(seeds: IntRange = 0..99, midSession: suspend Room.(Random) -> Unit) {
        val runs = seeds.map { seed -> seed to meeting(Random(seed), midSession) }
        assertAll(
            *runs.map { (seed, heard) ->
                { assertEquals(heard.map { it.sorted().distinct() }, heard, "seed $seed: out of order, or twice") }
            }.toTypedArray(),
            *runs.map { (seed, heard) ->
                { assertTrue(heard.all { it.isNotEmpty() && it.last() >= LAST_WORDS }, "seed $seed: not together at the end: ${heard.map { it.lastOrNull() }}") }
            }.toTypedArray(),
        )
    }

    private class Room(val radio: FakeNwRadio, val phones: List<SlowRadio>)

    /** What each of the two heard. */
    private suspend fun TestScope.meeting(random: Random, midSession: suspend Room.(Random) -> Unit): List<List<Int>> = coroutineScope {
        val radio = FakeNwRadio()
        val names = listOf("a", "b")
        val radios = CoroutineScope(backgroundScope.coroutineContext)
        val phones = names.map { SlowRadio(FakeNwApi(radio, deviceId = it, serviceName = it), Random(random.nextInt()), testScheduler.timeSource, radios) }
        val seams = names.zip(phones).map { (name, phone) ->
            async {
                delay(random.nextInt(0, 200).milliseconds)
                NwLoom(phone, "_kuilt._tcp", random = Random(random.nextInt())).join(InMemoryTag("session", peerKey = name))
            }
        }.map { it.await() }
        try {
            val heard = seams.map { mutableListOf<Int>() }
            val readers = seams.zip(heard).map { (seam, got) ->
                launch(start = CoroutineStart.UNDISPATCHED) { seam.incoming.collect { got += it.toByteArray().decodeToString().toInt() } }
            }
            val happened = MutableStateFlow(false)
            val senders = seams.zip(phones).map { (seam, phone) ->
                launch { talk(seam, phone, happened) { heard.all { (it.lastOrNull() ?: 0) > LAST_WORDS + 20 } } }
            }
            delay(300.milliseconds)
            Room(radio, phones).midSession(random)
            happened.value = true
            senders.forEach { it.join() }
            readers.forEach { it.cancel() }
            heard
        } finally {
            withContext(NonCancellable) { seams.forEach { it.close() } }
        }
    }

    /** Sends the numbers from 0, and once this [happened], goes on from [LAST_WORDS] until the two are [together] again. */
    private suspend fun talk(seam: Seam, phone: SlowRadio, happened: StateFlow<Boolean>, together: () -> Boolean) {
        var next = 0
        while (!happened.value) say(seam, phone, next++)
        next = LAST_WORDS
        repeat(20) { say(seam, phone, next++) }
        // A dial waits up to 5 s for its turn, and one that nobody answered holds up the next for 10 s.
        var waited = Duration.ZERO
        while (!together() && waited < 30.seconds) {
            say(seam, phone, next++, pause = 50.milliseconds)
            waited += 50.milliseconds
        }
        delay(2.seconds)
    }

    private suspend fun say(seam: Seam, phone: SlowRadio, number: Int, pause: Duration = 5.milliseconds) {
        if (!phone.awake.value) phone.awake.first { it }   // `first` throws to end a flow, which is slow on Kotlin/Native
        if (seam.peers.value.size > 1) seam.broadcast(number.toString().encodeToByteArray())
        delay(pause)
    }

    /**
     * [base] over connections that take their time: each has one of its own, and one piece in twenty has to be sent again, with those behind it
     * waiting. A phone that is not [awake] hears nothing, and its radio keeps it all.
     */
    private class SlowRadio(
        private val base: FakeNwApi,
        private val random: Random,
        time: TimeSource,
        private val scope: CoroutineScope,
    ) : NwApi by base {
        val awake = MutableStateFlow(true)
        private val start = time.markNow()
        private val timelines = mutableMapOf<NwConnectionId, Channel<Pair<Duration, suspend () -> Unit>>>()
        private val oneWay = mutableMapOf<NwConnectionId, Duration>()

        override val connectionOpened = MutableSharedFlow<NwConnectionOpened>()
        override val bytesReceived = MutableSharedFlow<NwBytesReceived>()
        override val connectionClosed = MutableSharedFlow<NwConnectionClosed>()
        override val connectionStates = MutableStateFlow(emptyMap<NwConnectionId, NwConnState>())

        init {
            forward(base.connectionOpened) { later(it.connectionId) { connectionOpened.emit(it) } }
            forward(base.bytesReceived) { later(it.connectionId) { bytesReceived.emit(it) } }
            forward(base.connectionClosed) { later(it.connectionId) { connectionClosed.emit(it) } }
            var known = emptyMap<NwConnectionId, NwConnState>()
            forward(base.connectionStates) { states ->
                val news = states.filter { (id, state) -> known[id] != state }
                known = states
                news.forEach { (id, state) -> later(id) { connectionStates.update { it + (id to state) } } }
            }
        }

        private fun <T> forward(events: Flow<T>, take: (T) -> Unit) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { events.collect { take(it) } }
        }

        private fun later(id: NwConnectionId, event: suspend () -> Unit) {
            val trip = oneWay.getOrPut(id) { random.nextInt(5, 100).milliseconds }
            val again = if (random.nextInt(20) == 0) 200.milliseconds else Duration.ZERO
            timelines.getOrPut(id) { timeline() }.trySend(start.elapsedNow() + trip + again to event)
        }

        private fun timeline(): Channel<Pair<Duration, suspend () -> Unit>> = Channel<Pair<Duration, suspend () -> Unit>>(Channel.UNLIMITED).also { events ->
            scope.launch {
                for ((due, event) in events) {
                    delay(due - start.elapsedNow())
                    awake.first { it }
                    event()
                }
            }
        }
    }

    private companion object {
        const val LAST_WORDS = 1_000_000
    }
}
