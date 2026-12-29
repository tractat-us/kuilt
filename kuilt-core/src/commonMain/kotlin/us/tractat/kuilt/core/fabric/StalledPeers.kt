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
import kotlin.time.Duration.Companion.minutes

/**
 * The peers that a mesh let go because they had stopped reading, and which of them it keeps out for now.
 *
 * An app that hangs while its networking runs on comes back at every redial. It takes one window of data, and is let go
 * again a stall bound later, for ever. A phone that froze looks the same the first time, and is healthy once it wakes. So
 * **the first stall costs nothing, and the second one keeps the peer out for [stallBound].** Each one after that doubles
 * the time, up to [LONGEST]. A peer that goes [LONGEST] without a stall, and was not kept out in that time, starts again
 * from the beginning.
 *
 * Only a stall counts. A link that broke, or was replaced, or whose path was out for too long, says nothing about the
 * far end.
 *
 * @param scope is the mesh's, which says with [clear] that it has ended.
 */
internal class StalledPeers(private val stallBound: Duration, private val scope: CoroutineScope) {
    private class Stall(val keptOutFor: Duration) {
        var timer: Job? = null
    }

    /** No other lock is taken while this is held, so a mesh may call in here under its own. */
    private val lock = reentrantLock()
    private val stalls = mutableMapOf<PeerId, Stall>()

    /** Written under [lock], with [stalls]. */
    private val _keptOut = MutableStateFlow(emptySet<PeerId>())
    val keptOut: StateFlow<Set<PeerId>> = _keptOut.asStateFlow()

    /** [peer] has just been let go for a stall. */
    fun add(peer: PeerId) {
        val timer = lock.withLock {
            val before = stalls[peer]
            before?.timer?.cancel()
            val keptOutFor =
                if (before == null) Duration.ZERO else (before.keptOutFor * 2).coerceIn(stallBound, maxOf(LONGEST, stallBound))
            val stall = Stall(keptOutFor).also { stalls[peer] = it }
            if (keptOutFor.isPositive()) _keptOut.value += peer
            scope.launch(start = CoroutineStart.LAZY) { letBackIn(peer, stall) }.also { stall.timer = it }
        }
        timer.start()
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
        delay(LONGEST)
        lock.withLock { if (stalls[peer] === stall) stalls.remove(peer) }
    }

    private companion object {
        val LONGEST: Duration = 2.minutes
    }
}
