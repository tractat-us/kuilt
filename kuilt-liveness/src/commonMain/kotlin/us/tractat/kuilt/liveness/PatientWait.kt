package us.tractat.kuilt.liveness

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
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
 * again whenever bytes come from one of [peers] fast enough, and it stands still while a question asked through [asking] still waits on
 * this device. A seam that can't tell what arrives gets the plain [timeout].
 *
 * **Fast enough is 3 KiB/s from one peer, on average since the last look,** a few seconds before. A large frame comes faster over any
 * link that is kept. Heartbeats don't, nor do many peers that each say a little. A voice call does. So whoever waits for an app that has
 * hung gives up after the plain [timeout] if little else comes from that device, and otherwise after [longest].
 *
 * **What this end sends besides its question is no excuse.** The question has left this device once it has, whatever is queued after it.
 *
 * Two limits hold whatever arrives. All that comes counts only up to 32 MiB, for the whole wait and all peers together, and the wait
 * ends after [longest]. What a peer had sent before the wait first saw it doesn't count.
 *
 * One object is for one wait.
 *
 * @param timeout how long to wait while nothing moves.
 * @param longest when the wait ends in any case. At least [timeout].
 * @param peers who may give the answer. It is read again at each look.
 * @param arrivedFrom the seam's [arrivedFrom][us.tractat.kuilt.core.Seam.arrivedFrom].
 * @param flush returns once all that is queued at the call has left this device. It is called once for each question, if the seam can
 *   tell what arrives. It covers what goes to other peers too, so a peer that takes nothing can hold the time for the others. A seam
 *   that can't tell what is queued returns at once, as the host's end of a [MuxServerLoom][us.tractat.kuilt.core.MuxServerLoom] does.
 *   That is enough there, because a send of its own returns only once the link has taken the frame.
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

    // A sixth of the timeout, so that at the default 30 s it looks as often as the heartbeat does. In whole milliseconds, since a delay
    // rounds up and the wait would end late.
    private val look = (timeout / 6).inWholeMilliseconds.coerceIn(1, 5_000).milliseconds

    /** How many questions have been sent that no flush was started for. */
    private val unflushed = atomic(0)

    /** How many questions are still on this device. */
    private val onItsWay = atomic(0)

    /** Where the flushes run, for as long as the wait does. */
    private val waiting = atomic<CoroutineScope?>(null)

    /**
     * Sends a question with [send]. The time stands still until it has left this device. It may be asked before [orNull] begins, which
     * then holds the time for it just the same. Once the wait has ended this only sends.
     *
     * Hold no lock while you call it, since it calls [arrivedFrom] and [flush].
     */
    public suspend fun <T> asking(send: suspend () -> T): T = stillHere {
        val sent = send()
        unflushed.incrementAndGet()
        waiting.value?.flushQuestions()
        sent
    }

    /** The question is counted before [waiting] is read, and the other way round in [orNull]. So one of the two sees it, and one takes it. */
    private fun CoroutineScope.flushQuestions() {
        if (unflushed.getAndSet(0) == 0 || peers().none { arrivedFrom(it) != null }) return
        launch(start = CoroutineStart.UNDISPATCHED) { stillHere { runCatchingCancellable { flush() } } }
    }

    private suspend fun <T> stillHere(block: suspend () -> T): T {
        onItsWay.incrementAndGet()
        try {
            return block()
        } finally {
            onItsWay.decrementAndGet()
        }
    }

    /**
     * What [answer] returns, or `null` once the time has run out. [answer] is then cancelled.
     *
     * [onMoreTime] is told, after each look that found something moving, how much time is left from now if nothing more moves.
     */
    public suspend fun <T : Any> orNull(onMoreTime: (Duration) -> Unit = {}, answer: suspend () -> T): T? = coroutineScope {
        val during = CoroutineScope(coroutineContext + Job(coroutineContext.job))
        waiting.value = during
        try {
            during.flushQuestions()
            val answered = async(start = CoroutineStart.UNDISPATCHED) { answer() }
            if (runsOut(answered, onMoreTime)) {
                answered.cancel()
                null
            } else {
                answered.await()
            }
        } finally {
            waiting.value = null
            during.cancel()
        }
    }

    /** Waits for [answered] to end. True if the time ran out first. */
    private suspend fun runsOut(answered: Job, onMoreTime: (Duration) -> Unit): Boolean {
        val bytes = BytesFromAny()
        var silence = timeout
        var ahead = longest
        // What came before is no answer to this question.
        bytes.look()
        while (true) {
            val step = minOf(look, silence, ahead)
            if (withTimeoutOrNull(step) { answered.join() } != null) return false
            ahead -= step
            bytes.look()
            val grew = bytes.count && bytes.fastest >= step.inWholeMilliseconds * LEAST_BYTES_PER_SECOND / 1000
            val questionWaits = onItsWay.value > 0 && bytes.canTell
            when {
                grew -> silence = timeout
                !questionWaits -> silence -= step
            }
            if (!silence.isPositive() || !ahead.isPositive()) return !answered.isCompleted
            if (grew || questionWaits) onMoreTime(minOf(silence, ahead))
        }
    }

    /** [ArrivingBytes] for several peers at once, none of whose whole frames count as an answer. */
    private inner class BytesFromAny {
        private val arrived = HashMap<PeerId, Long>()
        private var sum = 0L

        /** How much the last look found from the peer that sent the most. */
        var fastest = 0L
            private set

        /** Whether what the last look found still counts. */
        val count: Boolean get() = fastest > 0 && sum <= MOST_BYTES_WITHOUT_A_FRAME

        /** Whether the seam could tell what arrives from any of the peers at the last look. */
        var canTell = false
            private set

        fun look() {
            val counts = peers().mapNotNull { peer -> arrivedFrom(peer)?.let { peer to it } }
            canTell = counts.isNotEmpty()
            // A peer that is new here may have sent much before, and what it had sent is not what it sends now.
            val more = counts.map { (peer, now) -> arrived.put(peer, now)?.let { before -> moreThan(before, now) } ?: 0 }
            fastest = more.maxOrNull() ?: 0
            sum += more.sum()
        }
    }
}
