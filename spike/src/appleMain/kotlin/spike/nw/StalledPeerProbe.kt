package spike.nw

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import spike.suite.SuiteLogCapture
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.nw.appleNwLoom
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What a room does when iOS stops one of its phones (#4368). Three peers: a `send` phone broadcasts numbered
 * frames, a `read` phone is stopped from outside part-way through, and a third `read` peer, a Mac, goes on.
 *
 * The app does nothing to stop itself. `spike/stalled-reader.sh` puts another app in front of it, so that iOS
 * suspends it, or stops the process, and later brings it back.
 *
 * The sender prints every broadcast that took longer than [SLOW]. A reader prints every silence longer than
 * that, and any frame out of order. Both print each change of `peers`. Every line starts with the time of day in
 * milliseconds, so that lines from different devices can be put together. The seam's own log lines go to the
 * same output, and to a file in the app's Documents.
 */
public class StalledPeerProbe {
    public fun start(role: String, frameBytes: Int, gapMs: Int, seconds: Int, onLine: (String) -> Unit) {
        val capture = SuiteLogCapture.open("stall-$role")
        val uninstallTee = capture.installFabricTee()
        val say: (String) -> Unit = { text ->
            val line = "${nowMs()} [$role] $text"
            capture.line(line)
            onLine(line)
        }
        CoroutineScope(Dispatchers.Default).launch {
            try {
                run(role, frameBytes, gapMs, seconds, say)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                say("FAILED ${e::class.simpleName}: ${e.message}")
            } finally {
                uninstallTee()
                capture.close()
            }
            onLine("===PROBE-END===")
        }
    }

    private suspend fun run(role: String, frameBytes: Int, gapMs: Int, seconds: Int, say: (String) -> Unit) {
        val seam = appleNwLoom(SERVICE, ROOM_KEY, weaveTimeout = 90.seconds).host(Pattern("stall", roomKey = ROOM_KEY))
        try {
            say("self=${seam.selfId.value} frame=$frameBytes gap=${gapMs}ms for=${seconds}s")
            coroutineScope {
                val watchers = listOf(
                    launch { seam.peers.collect { peers -> say("peers=${peers.size} ${peers.map { it.value.take(8) }}") } },
                    launch { seam.state.collect { say("state=$it") } },
                    launch { listen(seam, say) },
                )
                when {
                    role == SEND -> send(seam, frameBytes, gapMs, seconds, say)
                    // A reader that talks, as one does under a session's heartbeat. `gap` is then its beat.
                    role == READ && frameBytes > 0 -> beat(seam, frameBytes, gapMs, seconds)
                    else -> delay(seconds.seconds)
                }
                watchers.forEach { it.cancel() }
            }
        } finally {
            seam.close()
            say("closed")
        }
    }

    private suspend fun send(seam: Seam, frameBytes: Int, gapMs: Int, seconds: Int, say: (String) -> Unit) {
        withTimeout(90.seconds) { seam.peers.first { it.size == ROOM_SIZE } }
        say("READY")
        val began = TimeSource.Monotonic.markNow()
        var number = 0
        var longest = 0L
        while (began.elapsedNow() < seconds.seconds) {
            val frame = ByteArray(frameBytes)
            number.toString().padEnd(HEADER, ' ').encodeToByteArray().copyInto(frame)
            val from = TimeSource.Monotonic.markNow()
            seam.broadcast(frame)
            val took = from.elapsedNow().inWholeMilliseconds
            longest = maxOf(longest, took)
            if (took > SLOW) say("SLOW broadcast $number took ${took}ms")
            if (number % PROGRESS == 0) say("sent $number longest=${longest}ms peers=${seam.peers.value.size}")
            number++
            delay(gapMs.milliseconds)
        }
        say("SENT $number longest=${longest}ms")
    }

    private suspend fun beat(seam: Seam, frameBytes: Int, gapMs: Int, seconds: Int) {
        val began = TimeSource.Monotonic.markNow()
        while (began.elapsedNow() < seconds.seconds) {
            seam.broadcast(BEAT.padEnd(maxOf(frameBytes, HEADER), ' ').encodeToByteArray())
            delay(gapMs.milliseconds)
        }
    }

    private suspend fun listen(seam: Seam, say: (String) -> Unit) {
        var last: Int? = null
        var heard = 0
        var longest = 0L
        var at = TimeSource.Monotonic.markNow()
        seam.incoming.collect { swatch ->
            val number = swatch.toByteArray().decodeToString(0, HEADER).trim().toIntOrNull() ?: return@collect
            val silence = at.elapsedNow().inWholeMilliseconds
            at = TimeSource.Monotonic.markNow()
            val before = last
            if (before != null) {
                longest = maxOf(longest, silence)
                if (silence > SLOW) say("SILENCE ${silence}ms before frame $number")
                if (number != before + 1) say("JUMP from $before to $number")
            }
            last = number
            heard++
            if (heard % PROGRESS == 0) say("heard $heard last=$number longestSilence=${longest}ms")
        }
    }

    private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

    private companion object {
        const val SEND = "send"
        const val READ = "read"
        const val BEAT = "beat"
        const val SERVICE = "_ksuite8._tcp"
        const val ROOM_KEY = "kuilt-stalled-reader"
        const val ROOM_SIZE = 3
        const val HEADER = 12
        const val SLOW = 500L
        const val PROGRESS = 50
    }
}
