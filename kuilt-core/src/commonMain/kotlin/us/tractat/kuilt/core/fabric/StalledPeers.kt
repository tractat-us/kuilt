package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.PeerId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * The peers that a mesh let go because they had stopped reading, and which of them it keeps out for now.
 *
 * An app that hangs while its networking runs on comes back at every redial. It takes one window of data, and is let go
 * again a stall bound later, for ever. A phone that froze looks the same the first time, and is healthy once it wakes. So
 * **the first stall costs nothing, and the second one keeps the peer out for [stallBound].** Each one after that doubles
 * the time, up to [LONGEST].
 *
 * **A peer starts again from the beginning** in two ways:
 * - It came back and kept up, for [stallBound] or longer: it read on, or owed nothing. An app that hangs takes what fits in a buffer and
 *   stops. A peer whose network was out keeps up as soon as it is back.
 * - It did not stop reading within [LONGEST] of being let back in. A stall is found a [stallBound] later.
 *
 * Only a stall counts. A link that broke, or was replaced, says nothing about the far end. Nor does one whose path was out,
 * **where the transport watches its path** ([LinkTraits.path]). Where it does not, as on TCP and WebSocket, an outage of [stallBound]
 * with data out is a stall like any other. The first of the two ways keeps such outages from adding up.
 *
 * It takes no lock but its own, so it may be called under a mesh's. Like any `MutableStateFlow`, [keptOut] can run a collector
 * inside the call, if that collector is on an unconfined dispatcher.
 *
 * @param scope is the mesh's, which says with [clear] that it has ended.
 */
internal class StalledPeers(private val stallBound: Duration, private val time: TimeSource, private val scope: CoroutineScope) {
    private class Stall(val keptOutFor: Duration, val since: TimeMark) {
        var timer: Job? = null
    }

    private val lock = reentrantLock()
    private val stalls = mutableMapOf<PeerId, Stall>()

    /** Written under [lock], with [stalls]. */
    private val _keptOut = MutableStateFlow(emptySet<PeerId>())
    val keptOut: StateFlow<Set<PeerId>> = _keptOut.asStateFlow()

    /**
     * [peer] has just been let go for a stall, on a link on which it had kept up [for][keptUpFor] so long. [wakes] starts the timer.
     * Returns how long it is kept out for.
     */
    fun add(peer: PeerId, keptUpFor: Duration, wakes: Wakeups): Duration = lock.withLock {
        val before = stalls[peer]
        before?.timer?.cancel()
        val keptOutFor =
            if (before == null || keptUpFor >= stallBound) Duration.ZERO
            else (before.keptOutFor * 2).coerceIn(stallBound, maxOf(LONGEST, stallBound))
        val stall = Stall(keptOutFor, time.markNow()).also { stalls[peer] = it }
        if (keptOutFor.isPositive()) _keptOut.value += peer
        val timer = scope.launch(start = CoroutineStart.LAZY) { letBackIn(peer, stall) }
        stall.timer = timer
        wakes += { timer.start() }
        keptOutFor
    }

    /** What to tell whoever brings a link to [peer], or `null` if [peer] is not kept out. The timer decides that, and not the mark. */
    fun refusalOf(peer: PeerId): AddedLink.Refused? = lock.withLock {
        val stall = stalls[peer]?.takeIf { peer in _keptOut.value } ?: return null
        AddedLink.Refused(peer, wait = (stall.keptOutFor - stall.since.elapsedNow()).coerceAtLeast(SHORTEST_WAIT))
    }

    /** The mesh has ended, and its timers with it. */
    fun clear() = lock.withLock {
        stalls.clear()
        _keptOut.value = emptySet()
    }

    private suspend fun letBackIn(peer: PeerId, stall: Stall) {
        delay(stall.keptOutFor)
        // A newer stall cancels this timer, but it may be past the wait by then. So may one of a mesh that ends.
        lock.withLock { if (stalls[peer] === stall) _keptOut.value -= peer }
        delay(LONGEST + stallBound)
        lock.withLock { if (stalls[peer] === stall) stalls.remove(peer) }
    }

    private companion object {
        val LONGEST: Duration = 2.minutes

        /** The timer can be a little late. Whoever is told to wait for nothing would dial round and round until it is there. */
        val SHORTEST_WAIT: Duration = 100.milliseconds
    }
}
