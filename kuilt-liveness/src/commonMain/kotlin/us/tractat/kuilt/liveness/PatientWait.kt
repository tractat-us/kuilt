package us.tractat.kuilt.liveness

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Waits for an answer over a link that may be slow. The time runs out only while nothing moves (#3620).
 *
 * On a slow link the answer, or the question, can stand behind a large frame for longer than any fixed time. So the [timeout] starts
 * again whenever bytes come from [peers] fast enough, and it stands still while what this end has queued still waits on
 * this device. A seam that can't tell what arrives gets the plain [timeout].
 *
 * **Fast enough is 3 KiB/s on average since the last look,** a few seconds before. A large frame comes faster over any link that is
 * kept. What other channels say now and then does not, so a joiner still gives up after the plain [timeout] when the host's app has hung.
 *
 * Two limits hold whatever arrives. All that comes counts only up to 32 MiB, for the whole wait and all peers together, and the wait
 * ends after [longest].
 *
 * @param timeout how long to wait while nothing moves.
 * @param longest when the wait ends in any case. At least [timeout].
 * @param peers who may give the answer. It is read again at each look.
 * @param arrivedFrom the seam's [arrivedFrom][us.tractat.kuilt.core.Seam.arrivedFrom].
 * @param flush returns once all that is queued at the call has left this device.
 */
@CoreInternalApi
public class PatientWait(
    private val timeout: Duration,
    private val longest: Duration,
    private val peers: () -> Set<PeerId>,
    private val arrivedFrom: (PeerId) -> Long?,
    private val flush: suspend () -> Unit,
) {
    init {
        require(timeout.isPositive()) { "timeout must be positive, was $timeout" }
        require(longest >= timeout) { "longest must be at least the timeout of $timeout, was $longest" }
    }

    // A sixth of the timeout, so that at the default 30 s it looks as often as the heartbeat does.
    private val look = (timeout / 6).coerceIn(1.milliseconds, 5.seconds)

    /**
     * What [answer] returns, or `null` once the time has run out. [answer] is then cancelled.
     *
     * [onMoreTime] is told, after each look that found something moving, how much time is left from now if nothing more moves.
     */
    public suspend fun <T : Any> orNull(onMoreTime: (Duration) -> Unit = {}, answer: suspend () -> T): T? = coroutineScope {
        val answered = async(start = CoroutineStart.UNDISPATCHED) { answer() }
        val result = if (runsOut(answered, this, onMoreTime)) null else answered.await()
        coroutineContext.cancelChildren()
        result
    }

    /** Waits for [answered] to end. True if the time ran out first. */
    private suspend fun runsOut(answered: Job, scope: CoroutineScope, onMoreTime: (Duration) -> Unit): Boolean {
        val bytes = BytesFromAny()
        var flushing: Job? = null
        var silence = timeout
        var ahead = longest
        // What came before is no answer to this question.
        bytes.grew()
        while (true) {
            if (flushing?.isActive != true && bytes.canTell) flushing = scope.launch(start = CoroutineStart.UNDISPATCHED) { runCatchingCancellable { flush() } }
            val step = minOf(look, silence, ahead)
            if (withTimeoutOrNull(step) { answered.join() } != null) return false
            ahead -= step
            val grew = bytes.grew() && bytes.latest >= step.inWholeMilliseconds * LEAST_BYTES_PER_SECOND / 1000
            val ownQueueWaits = flushing?.isActive == true && bytes.canTell
            when {
                grew -> silence = timeout
                !ownQueueWaits -> silence -= step
            }
            if (!silence.isPositive() || !ahead.isPositive()) return !answered.isCompleted
            if (grew || ownQueueWaits) onMoreTime(minOf(silence, ahead))
        }
    }

    /** [ArrivingBytes] for several peers at once, none of whose whole frames count as an answer. */
    private inner class BytesFromAny {
        private val arrived = HashMap<PeerId, Long>()
        private var sum = 0L

        /** How much the last look found. */
        var latest = 0L
            private set

        /** Whether the seam could tell what arrives from any of the peers at the last look. */
        var canTell = false
            private set

        fun grew(): Boolean {
            val counts = peers().mapNotNull { peer -> arrivedFrom(peer)?.let { peer to it } }
            canTell = counts.isNotEmpty()
            latest = counts.sumOf { (peer, now) -> moreThan(arrived.put(peer, now) ?: 0, now) }
            sum += latest
            return latest > 0 && sum <= MOST_BYTES_WITHOUT_A_FRAME
        }
    }
}
