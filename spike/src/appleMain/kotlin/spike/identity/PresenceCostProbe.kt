@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class,
    IdentityInternalApi::class,
)

package spike.identity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.Foundation.NSProcessInfo
import platform.Foundation.isLowPowerModeEnabled
import platform.Foundation.thermalState
import platform.posix.CLOCK_PROCESS_CPUTIME_ID
import platform.posix.CLOCK_THREAD_CPUTIME_ID
import platform.posix.CLOCK_UPTIME_RAW
import platform.posix.clock_gettime_nsec_np
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PresenceStatement
import us.tractat.kuilt.identity.platform
import kotlin.time.Duration.Companion.milliseconds

/**
 * What one presence statement costs a phone to sign and to check (#4390).
 *
 * It signs with the key an app would use, `DeviceKeyStore.platform(appId)`, whose key on iOS is a
 * software key kept in the Keychain. Every operation is a whole one: signing includes the layout,
 * checking includes decoding.
 *
 * The *burst* arms run back to back, so the core is at full speed. The *paced* arms leave a gap
 * between operations, as presence does, so the core may slow down between them: they are the honest
 * figure for a phone that is mostly idle. `wall` is elapsed time, `cpu` is the calling thread's own.
 * The *new author* arm checks a key never seen before each time, so no cached point helps it.
 *
 * It erases the key it made before it ends.
 */
public class PresenceCostProbe {
    public fun start(onLine: (String) -> Unit) {
        CoroutineScope(Dispatchers.Default).launch {
            try {
                run(onLine)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                onLine("FAILED ${e::class.simpleName}: ${e.message}")
            }
            onLine("===PROBE-END===")
        }
    }

    private suspend fun run(onLine: (String) -> Unit) {
        val info = NSProcessInfo.processInfo
        onLine("os=${info.operatingSystemVersionString} debugBinary=${Platform.isDebugBinary}")
        onLine("thermal=${info.thermalState()} lowPower=${info.isLowPowerModeEnabled()} (before)")
        val store = DeviceKeyStore.platform("presence-cost-probe")
        try {
            val key = store.deviceKey()
            onLine("key=${key::class.simpleName}")
            measure(key, onLine)
        } finally {
            store.forget()
            onLine("key erased")
        }
        onLine("thermal=${info.thermalState()} (after)")
    }

    private suspend fun measure(key: DeviceKey, onLine: (String) -> Unit) {
        val lobby = List(LOBBY) { DeviceKey.generate() }
        val heard = List(BURST) { signed(lobby[it % LOBBY], it).wire }
        val strangers = List(NEW_AUTHORS) { signed(DeviceKey.generate(), it).wire }

        repeat(WARM_UP) {
            signed(key, it)
            check(heard[it % heard.size])
        }
        onLine(arm("sign   burst      ", BURST, 0) { signed(key, it) })
        onLine(arm("verify burst      ", BURST, 0) { check(heard[it]) })
        onLine(arm("verify new author ", NEW_AUTHORS, 0) { check(strangers[it]) })
        onLine(arm("sign   paced 8/s  ", PACED, PACED_GAP_MS) { signed(key, it) })
        onLine(arm("verify paced 8/s  ", PACED, PACED_GAP_MS) { check(heard[it]) })
        // The design's own load, one signature every 5 s and 4 checks a second, against the same loop
        // doing nothing: the difference is presence's share of one core.
        onLine(arm("idle control 4/s  ", LOAD_TICKS, LOAD_GAP_MS) { })
        onLine(
            arm("design load 4/s   ", LOAD_TICKS, LOAD_GAP_MS) {
                check(heard[it])
                if (it % TICKS_PER_SIGN == 0) signed(key, it)
            },
        )
    }

    private suspend fun signed(author: DeviceKey, counter: Int): PresenceStatement =
        PresenceStatement.sign(author, "chess/lobby", counter.toLong(), 15_000, VALUE)

    private suspend fun check(wire: ByteArray) {
        val good = checkNotNull(PresenceStatement.decode(wire)).isSignedByAuthor(KeyScheme.P256)
        check(good) { "a good statement did not verify" }
    }

    private suspend fun arm(name: String, count: Int, gapMs: Int, operation: suspend (Int) -> Unit): String {
        val wall = LongArray(count)
        val cpu = LongArray(count)
        val process = clock_gettime_nsec_np(CLOCK_PROCESS_CPUTIME_ID.toUInt())
        val began = clock_gettime_nsec_np(CLOCK_UPTIME_RAW.toUInt())
        repeat(count) {
            if (gapMs > 0) delay(gapMs.milliseconds)
            val cpuFrom = clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID.toUInt())
            val from = clock_gettime_nsec_np(CLOCK_UPTIME_RAW.toUInt())
            operation(it)
            wall[it] = (clock_gettime_nsec_np(CLOCK_UPTIME_RAW.toUInt()) - from).toLong()
            cpu[it] = (clock_gettime_nsec_np(CLOCK_THREAD_CPUTIME_ID.toUInt()) - cpuFrom).toLong()
        }
        val processNanos = (clock_gettime_nsec_np(CLOCK_PROCESS_CPUTIME_ID.toUInt()) - process).toLong()
        val elapsedNanos = (clock_gettime_nsec_np(CLOCK_UPTIME_RAW.toUInt()) - began).toLong()
        fun millipercent(nanos: Long) = nanos * 100_000 / elapsedNanos
        return "$name n=$count wallUs[${summary(wall)}] cpuUs[${summary(cpu)}] " +
            "ofOneCore(1/1000 %): operations=${millipercent(cpu.sum())} process=${millipercent(processNanos)}"
    }

    private fun summary(nanos: LongArray): String {
        val sorted = nanos.sorted()
        fun at(percent: Int) = sorted[(sorted.size * percent + 99) / 100 - 1] / 1000
        return "p50=${at(50)} p95=${at(95)} max=${sorted.last() / 1000} mean=${nanos.average().toLong() / 1000}"
    }

    private companion object {
        const val LOBBY = 20
        const val WARM_UP = 200
        const val BURST = 1_000
        const val NEW_AUTHORS = 300
        const val PACED = 240
        const val PACED_GAP_MS = 125
        const val LOAD_TICKS = 240
        const val LOAD_GAP_MS = 250
        const val TICKS_PER_SIGN = 20
        val VALUE = ByteArray(32) { it.toByte() }
    }
}
