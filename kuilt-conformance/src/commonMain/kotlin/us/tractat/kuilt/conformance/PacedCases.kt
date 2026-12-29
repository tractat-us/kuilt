package us.tractat.kuilt.conformance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * How a harness runs the cases of [us.tractat.kuilt.core.fabric.Paced], which run where its looms declare that feature.
 *
 * @property stallBound the fabric's own limit on a far end that takes nothing. A shorter one than its default makes a
 *   test over real sockets quicker.
 * @property context where the suite sends, reads and waits. The default is the test's own virtual time. Real sockets
 *   need a real dispatcher.
 */
public class PacedRig(
    public val stallBound: Duration = 10.seconds,
    public val context: CoroutineContext = EmptyCoroutineContext,
)

private const val SMALL_FRAME = 1024

/** More than a frame may take up of one piece, so that it crosses in several. */
private const val LARGE_FRAME = 100 * 1024

/** More than any inbox, outbox and window on the way hold together. A fabric that took them all would never wait. */
private const val MOST_FRAMES = 20_000

private const val FRAMES_EACH_WAY = 1_000

/** Where frames go. [skip] says how many the harness has put in front of the suite's own. */
internal class OneWay(val from: Seam, val to: Seam, val skip: Int = 0)

/** Both apps read, but slowly, while each end sends more than the other takes. Neither is let go, and no frame is lost. */
internal suspend fun slowReadersAreKept(ways: List<OneWay>, stallBound: Duration): Unit = coroutineScope {
    val runs = ways.map { async { slowRun(it, stallBound) } }.awaitAll()
    assertAll(*runs.map { run -> { run.assertKept() } }.toTypedArray())
}

private class SlowRun(val sender: Seam, val reader: PeerId, val flood: Flood, val readTo: Int, val wrong: String?) {
    private val stillListed = reader in sender.peers.value

    fun assertKept() = assertAll(
        { assertNull(flood.failure, "${sender.selfId} let go of $reader, which was slow and had not stopped") },
        { assertTrue(stillListed, "${sender.selfId} no longer lists $reader, which was slow and had not stopped") },
        { assertTrue(flood.waited, "rig: no broadcast had to wait for the slow reader in ${flood.sent} frames") },
        { assertNull(wrong, "$reader got every frame once, in order") },
        { assertEquals(flood.sent, readTo, "$reader got every frame") },
    )
}

private suspend fun slowRun(way: OneWay, stallBound: Duration): SlowRun = coroutineScope {
    // Often enough that no whole bound goes by without a frame, and rarely enough that the sender has to wait.
    val step = stallBound * 3 / 20
    val reader = NumberedReader(way, this, step)
    val flood = flood(way.from, step / 2, goOnFor = stallBound * 3)
    reader.hurry()
    withTimeoutOrNull(stallBound * 6) { reader.count.first { it >= flood.sent } }
    SlowRun(way.from, way.to.selfId, flood, reader.count.value, reader.wrong.value).also { reader.stop() }
}

/**
 * One app stops reading while the other sends. The sender lets it go, and a send that waited is not left waiting.
 *
 * It asks after the very broadcast that waited, and not after those behind it. A fabric that redials has the peer back within milliseconds, and a
 * later broadcast then waits for its new link, as it should.
 */
internal suspend fun aStoppedReaderIsLetGo(sender: Seam, stopped: PeerId, stallBound: Duration): Unit = coroutineScope {
    assertTrue(stopped in sender.peers.value, "precondition: ${sender.selfId} lists $stopped before it stops")
    val progress = FloodProgress()
    val sending = async { flood(sender, stallBound / 2, goOnFor = Duration.INFINITE, progress) { stopped in sender.peers.value } }
    val without = withTimeoutOrNull(stallBound * 3) { sender.peers.first { stopped !in it } }
    val ended = withTimeoutOrNull(stallBound) { progress.over.first { it > (progress.firstToWait.value ?: -1) } }
    sending.cancel()
    assertAll(
        { assertNotNull(without, "${sender.selfId} never let go of $stopped, which had stopped reading") },
        { assertNotNull(ended, "a broadcast was still waiting for $stopped after it was let go") },
    )
}

/** Frames of all sizes go both ways at once. Whichever end has a feature, each arrives once, in order, as it was sent. */
internal suspend fun framesCrossOnceInOrder(ways: List<OneWay>, stallBound: Duration): Unit = coroutineScope {
    val runs = ways.map { way ->
        async {
            val reader = NumberedReader(way, this)
            val sending = launch { repeat(FRAMES_EACH_WAY) { way.from.broadcast(numbered(it, sizeOf(it, way.from.maxPayloadBytes))) } }
            withTimeoutOrNull(stallBound * 6) { reader.count.first { it >= FRAMES_EACH_WAY } }
            // One more than was sent would be a copy.
            delay(stallBound / 20)
            sending.cancel()
            reader.stop()
            Triple(way.to.selfId, reader.count.value, reader.wrong.value)
        }
    }.awaitAll()
    assertAll(
        *runs.map { (reader, count, wrong) ->
            { assertEquals(FRAMES_EACH_WAY to null, count to wrong, "$reader got each frame once, in order") }
        }.toTypedArray(),
    )
}

private fun sizeOf(number: Int, budget: Int?): Int = when {
    number % 100 == 0 -> LARGE_FRAME
    else -> number % 300
}.coerceIn(Int.SIZE_BYTES, budget ?: LARGE_FRAME)

private class Flood(val sent: Int, val waited: Boolean, val failure: Throwable?)

/** What a [flood] has got to, for whoever watches it. */
private class FloodProgress {
    /** The number of the first broadcast that had to wait for `notable`, counted from 0. */
    val firstToWait = MutableStateFlow<Int?>(null)

    /** How many broadcasts are over, one way or the other. */
    val over = MutableStateFlow(0)
}

/**
 * Broadcast until one has to wait for [notable], and then for [goOnFor] more. A timer and not a clock tells how long, so
 * that it holds in virtual time and in real time.
 *
 * It ends once [goOn] says no. A hub that has let its last peer go stays open, and its broadcasts never wait. Going on with those would
 * keep virtual time where it is, for ever.
 */
private suspend fun flood(
    from: Seam,
    notable: Duration,
    goOnFor: Duration,
    progress: FloodProgress = FloodProgress(),
    goOn: () -> Boolean = { true },
): Flood = coroutineScope {
    var sent = 0
    var goingOn: Job? = null
    var failure: Throwable? = null
    while (goOn() && (goingOn?.isActive ?: (sent < MOST_FRAMES))) {
        val number = progress.over.value
        val timer = launch {
            delay(notable)
            progress.firstToWait.compareAndSet(null, number)
        }
        try {
            from.broadcast(numbered(sent, minOf(SMALL_FRAME, from.maxPayloadBytes ?: SMALL_FRAME)))
            sent++
            progress.over.value = number + 1
        } catch (refused: Throwable) {
            currentCoroutineContext().ensureActive()
            failure = refused
            progress.over.value = number + 1
            break
        } finally {
            if (goingOn == null && timer.isCompleted) goingOn = launch { delay(goOnFor) }
            timer.cancel()
        }
        yield()
    }
    val waited = goingOn != null
    goingOn?.cancel()
    Flood(sent, waited, failure)
}

/** Each frame says which one it is, so that a lost one, a second copy, a swap and foreign bytes all show. */
private fun numbered(number: Int, size: Int): ByteArray =
    ByteArray(size) { if (it < Int.SIZE_BYTES) (number shr (8 * it)).toByte() else number.toByte() }

/** Reads [way] and checks each frame. It waits [pause] after each, until [hurry]. */
private class NumberedReader(way: OneWay, scope: CoroutineScope, private val pause: Duration = Duration.ZERO) {
    val count = MutableStateFlow(0)
    val wrong = MutableStateFlow<String?>(null)
    private val hurries = MutableStateFlow(pause == Duration.ZERO)

    private val reading: Job

    fun hurry() {
        hurries.value = true
    }

    fun stop() = reading.cancel()

    // Last, so that everything it reads is there (#2465).
    init {
        reading = scope.launch {
            way.to.incoming.drop(way.skip).collect { frame ->
                val number = count.value
                val bytes = frame.toByteArray()
                val isNext = bytes.size >= Int.SIZE_BYTES && bytes.contentEquals(numbered(number, bytes.size))
                if (!isNext) wrong.compareAndSet(null, "frame $number came as ${bytes.size} bytes: ${bytes.take(8)}")
                count.value = number + 1
                if (!hurries.value) withTimeoutOrNull(pause) { hurries.first { it } }
            }
        }
    }
}
