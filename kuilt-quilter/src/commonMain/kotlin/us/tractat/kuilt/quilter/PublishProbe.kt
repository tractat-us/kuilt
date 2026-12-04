package us.tractat.kuilt.quilter

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlin.time.TimeSource

/**
 * EVIDENCE ONLY, #4128 measurement branch. Never merge. Counts publications per trigger and
 * times candidate joins in situ, then prints one `PUBPROBE` line when its owner's scope ends.
 */
@QuilterInternalApi
public class PublishProbe(public val name: String) {
    private val lock = reentrantLock()
    private val counts = LinkedHashMap<String, Long>()
    private val samples = LinkedHashMap<String, MutableList<Long>>()

    public fun inc(key: String, by: Long = 1): Unit = lock.withLock { counts[key] = (counts[key] ?: 0L) + by }

    public fun max(key: String, v: Long): Unit = lock.withLock { counts[key] = maxOf(counts[key] ?: 0L, v) }

    public fun sample(key: String, nanos: Long): Unit = lock.withLock { samples.getOrPut(key) { ArrayList() } += nanos }

    public inline fun <T> time(key: String, block: () -> T): T {
        val mark = TimeSource.Monotonic.markNow()
        val r = block()
        sample(key, mark.elapsedNow().inWholeNanoseconds)
        return r
    }

    public fun dump(extra: String = ""): String = lock.withLock {
        val c = counts.entries.joinToString(" ") { "${it.key}=${it.value}" }
        val s = samples.entries.joinToString(" ") { (k, v) ->
            val sorted = v.sorted()
            val med = sorted[sorted.size / 2]
            val p90 = sorted[(sorted.size * 9) / 10]
            "$k{n=${v.size},medNs=$med,p90Ns=$p90,sumUs=${v.sum() / 1000}}"
        }
        "PUBPROBE [$name] $extra $c $s"
    }
}
