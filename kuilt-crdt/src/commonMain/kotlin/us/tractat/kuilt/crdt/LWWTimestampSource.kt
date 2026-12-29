package us.tractat.kuilt.crdt

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The timestamps one replica puts on its writes to an [LWWMap] or an [LWWRegister]: each is higher
 * than the last, and none is below the clock.
 *
 * A last-writer-wins write is kept only if its timestamp beats the one already there. Two writes in
 * the same millisecond stamped straight from a clock carry the same timestamp, so the second is
 * dropped, and nothing reports it. This source hands out the clock's reading, or one more than its
 * last timestamp when the clock has not moved past it.
 *
 * Make one per replica, share it between everything that writes as that replica, and take a new
 * timestamp for each write. It is safe to call from several threads. It keeps nothing on disk.
 *
 * **After a restart, call [advancePast] before the first write.** A new source knows only the clock.
 * If the clock was set back while the process was down, the source can repeat a timestamp the
 * replica used before, and two different values under one `(replica, timestamp)` pair leave peers
 * disagreeing for good. Passing the restored map to [advancePast] rules that out for every write
 * the map has seen. If the map is not stored, store the last timestamp and pass that.
 *
 * **Under an [ORMap], store a timestamp as well.** A removed key takes its timestamps along, so the
 * restored map no longer has them, and an old copy that somebody writes back can beat this
 * replica's new write. Each time you store the map, store a [next] with it, and pass that to
 * [advancePast] after a restart. It is above everything this source has returned or been told of.
 *
 * **The stored map holds other replicas' timestamps too, so one bad one pulls this replica along.** A
 * cell at [Long.MAX_VALUE] makes every later [next] throw, in this run and after each restart, until
 * the cell leaves the map: this replica can then write nothing. If you would not trust every peer's
 * clock, store this replica's own last timestamp and pass that instead of the map.
 *
 * **If the clock jumps ahead and comes back**, timestamps stay ahead. They go up by one per write
 * until the clock catches up, so none repeats. Meanwhile this replica's writes beat those of
 * replicas whose clocks are right, and any replica that calls [advancePast] with them moves ahead
 * too. Nothing here can tell a wrong clock from a right one, so check the clock first if that
 * matters.
 *
 * **At [Long.MAX_VALUE] there is no higher timestamp**, so the next [next] throws instead of
 * repeating one.
 *
 * @param clock the current time, in the same unit on every replica, usually wall-clock milliseconds
 *   since the epoch. A monotonic clock that starts at zero with the process does not compare across
 *   devices or restarts.
 * @sample us.tractat.kuilt.crdt.sampleLWWTimestampSource
 */
@OptIn(ExperimentalAtomicApi::class)
public class LWWTimestampSource(private val clock: () -> Long) {

    /** `Long.MIN_VALUE` is an empty [LWWRegister]'s timestamp, so it is never handed out. */
    private val highest = AtomicLong(Long.MIN_VALUE)

    /**
     * A timestamp for one write: at least the clock's reading, and higher than every timestamp this
     * source has returned or been told to [advancePast].
     *
     * @throws ArithmeticException if that highest timestamp is already [Long.MAX_VALUE].
     */
    public fun next(): Long {
        val now = clock()
        while (true) {
            val before = highest.load()
            val timestamp = maxOf(now, before.nextTick { "LWW timestamp" })
            if (highest.compareAndSet(before, timestamp)) return timestamp
        }
    }

    /**
     * Make every later [next] return more than [timestamp]. A [timestamp] already passed changes
     * nothing.
     *
     * **Pass only timestamps you would accept as a clock reading.** One far in the future drags this
     * replica's writes there with it, and [Long.MAX_VALUE] leaves [next] nothing to return.
     */
    public fun advancePast(timestamp: Long) {
        while (true) {
            val before = highest.load()
            if (before >= timestamp || highest.compareAndSet(before, timestamp)) return
        }
    }

    /**
     * [advancePast] the highest timestamp in [map], removals and other replicas' writes included. An
     * empty map changes nothing.
     *
     * Call it with the restored map after a restart. Call it again after merging a peer's changes
     * when a write made here must beat what this replica has already seen, even from a peer whose
     * clock runs fast.
     *
     * **It takes every peer's timestamp as a clock reading.** One cell far in the future drags this
     * replica's writes there, and one at [Long.MAX_VALUE] makes every later [next] throw. If a peer
     * could send such a cell, keep this replica's own last timestamp and pass that.
     */
    public fun advancePast(map: LWWMap<*, *>) {
        map.latestTimestamp?.let(::advancePast)
    }
}
