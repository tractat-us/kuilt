package spike.nw

import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import platform.posix.SIGSTOP
import platform.posix.getpid
import platform.posix.raise
import spike.suite.SuiteLogCapture
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.keepingTime
import us.tractat.kuilt.nw.NwLoom
import us.tractat.kuilt.nw.appleNwLoom
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One peer of a run that `spike/phone_checks.py` or `spike/stalled-reader.sh` drives: `PHONE-CHECKS.md` has the runs. It started as the
 * measurement of #4368, of what a room does when iOS stops one of its phones.
 *
 * | Role | What it does |
 * |---|---|
 * | `send` | waits for a room of `room` peers, then broadcasts numbered frames of `frame` bytes, `gap` ms apart, for `seconds` |
 * | `read` | reads for `seconds`. With `frame` and `gap` it also says something that often, as one does under a session's heartbeat |
 * | `burst` | `rounds` times: a new session, `frames` frames at once, and then it leaves. Its last bytes are still on their way |
 * | `gather` | reads for `seconds`, and counts what it got of each round of a `burst` |
 * | `timers` | says how late a plain and a strict timer fired, first while the app is idle and then, with `busy`, while it computes: [StrictTimerProbe]. After `seconds` more it says how late waits ended: [TimerProbe] |
 *
 * `busy=1` keeps every core of a phone at work, `busy=5` runs five such coroutines, and `stopAt=greeting` stops the process itself as its first link has connected and not yet
 * been greeted on. Only the script brings it back.
 *
 * The sender prints every broadcast that took longer than [SLOW]. A reader prints every silence longer than
 * that, and any frame out of order. Both print each change of `peers`. Every line starts with the time of day in
 * milliseconds, so that lines from different devices can be put together. The seam's own log lines go to the
 * same output, and to a file in the app's Documents.
 */
@OptIn(CoreInternalApi::class) // [keepingTime]
public class StalledPeerProbe {
    /** [arguments] are the role, and any number of `name=value`. */
    public fun start(arguments: List<String>, onLine: (String) -> Unit) {
        val run = Run(arguments)
        val capture = SuiteLogCapture.open("stall-${run.role}")
        // What a dial does is told at DEBUG, and the checks count dials.
        KotlinLoggingConfiguration.direct.logLevel = Level.DEBUG
        val uninstallTee = capture.installFabricTee()
        val say: (String) -> Unit = { text ->
            val line = "${nowMs()} [${run.role}] $text"
            capture.line(line)
            onLine(line)
        }
        if (run.role == TIMERS) {
            say("pid=${getpid()} ${arguments.joinToString(" ")}")
            return timers(run, say) { onLine("===PROBE-END===") }
        }
        if (run.stopAt == GREETING) capture.stopAtTheFirstGreeting(say)
        CoroutineScope(Dispatchers.Default).launch {
            val work = List(run.busy) { launch { spin() } }
            try {
                say("pid=${getpid()} ${arguments.joinToString(" ")}")
                run(run, say)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                say("FAILED ${e::class.simpleName}: ${e.message}")
            } finally {
                work.forEach { it.cancel() }
                uninstallTee()
                capture.close()
            }
            onLine("===PROBE-END===")
        }
    }

    private fun timers(run: Run, say: (String) -> Unit, atEnd: () -> Unit) {
        val scope = CoroutineScope(Dispatchers.Default)
        val ways = {
            TimerProbe(run.seconds, run.raise, say).start(scope) {
                scope.cancel()
                atEnd()
            }
        }
        val strict = StrictTimerProbe(say)
        strict.start("idle") {
            if (run.busy == 0) return@start ways()
            repeat(run.busy) { scope.launch { spin() } }
            strict.start("busy", ways)
        }
    }

    private class Run(arguments: List<String>) {
        private val given = arguments.filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
        val role: String = arguments.first { '=' !in it }
        val room: Int = number("room", 3)
        val frameBytes: Int = number("frame", if (role == SEND) 65_536 else if (role == BURST) 1_024 else 0)
        val gapMs: Int = number("gap", 100)
        val seconds: Int = number("seconds", 120)
        val rounds: Int = number("rounds", 20)
        val frames: Int = number("frames", 200)
        val busy: Int = number("busy", 0).let { if (it == 1) BUSY else it }
        val flush: Boolean = number("flush", 1) == 1
        val raise: Boolean = number("raise", 0) == 1
        val stopAt: String? = given["stopAt"]

        private fun number(name: String, standard: Int): Int = given[name]?.toInt() ?: standard
    }

    private suspend fun run(run: Run, say: (String) -> Unit) {
        val loom = appleNwLoom(SERVICE, ROOM_KEY, weaveTimeout = 90.seconds)
        if (run.role == BURST) return repeat(run.rounds) { round -> burst(loom, round, run, say) }
        val seam = weave(loom)
        try {
            say("self=${seam.selfId.value} frame=${run.frameBytes} gap=${run.gapMs}ms for=${run.seconds}s")
            val got = mutableMapOf<Int, Int>()
            val heard = Heard()
            coroutineScope {
                val watchers = listOf(
                    launch { seam.peers.collect { peers -> say("peers=${peers.size} ${peers.map { it.value.take(8) }}") } },
                    launch { seam.state.collect { say("state=$it") } },
                    launch { if (run.role == GATHER) gather(seam, got) else listen(seam, heard, say) },
                )
                when {
                    run.role == SEND -> send(seam, run, say)
                    // A reader that talks. `gap` is then its beat.
                    run.role == READ && run.frameBytes > 0 -> beat(seam, run.frameBytes, run.gapMs, run.seconds)
                    // Beside `busy` work a plain wait would never end, and this peer would not say what it got.
                    else -> withContext(currentCoroutineContext().keepingTime()) { delay(run.seconds.seconds) }
                }
                watchers.forEach { it.cancel() }
            }
            if (heard.frames > 0) say("HEARD ${heard.frames} frames of ${heard.bytes} bytes in ${(heard.last - heard.first).inWholeMilliseconds}ms")
            if (run.role == GATHER) say("GOT ${got.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}:${it.value}" }}")
        } finally {
            seam.close()
            say("closed")
        }
    }

    private suspend fun weave(loom: NwLoom): Seam = loom.host(Pattern("stall", roomKey = ROOM_KEY))

    private suspend fun send(seam: Seam, run: Run, say: (String) -> Unit) {
        withTimeout(90.seconds) { seam.peers.first { it.size == run.room } }
        say("READY")
        val began = TimeSource.Monotonic.markNow()
        var number = 0
        var longest = 0L
        while (began.elapsedNow() < run.seconds.seconds) {
            val from = TimeSource.Monotonic.markNow()
            seam.broadcast(frame("$number", run.frameBytes))
            val took = from.elapsedNow().inWholeMilliseconds
            longest = maxOf(longest, took)
            if (took > SLOW) say("SLOW broadcast $number took ${took}ms")
            if (number % PROGRESS == 0) say("sent $number longest=${longest}ms peers=${seam.peers.value.size}")
            number++
            if (run.gapMs > 0) delay(run.gapMs.milliseconds)
        }
        say("SENT $number longest=${longest}ms")
        seam.flush(DRAIN)
    }

    /** `flush` answers `Drained` once the other phone has said that it has all of it. */
    private suspend fun burst(loom: NwLoom, round: Int, run: Run, say: (String) -> Unit) {
        val seam = weave(loom)
        try {
            withTimeout(90.seconds) { seam.peers.first { it.size == run.room } }
            repeat(run.frames) { seam.broadcast(frame("$round/$it", run.frameBytes)) }
            if (run.flush) say("FLUSH $round ${seam.flush(DRAIN)}")
        } finally {
            seam.close()
        }
        say("ROUND $round sent=${run.frames}")
    }

    private suspend fun gather(seam: Seam, got: MutableMap<Int, Int>) {
        seam.incoming.collect { swatch ->
            val round = swatch.toByteArray().decodeToString(0, HEADER).substringBefore('/').trim().toIntOrNull() ?: return@collect
            got[round] = (got[round] ?: 0) + 1
        }
    }

    private suspend fun beat(seam: Seam, frameBytes: Int, gapMs: Int, seconds: Int) {
        val began = TimeSource.Monotonic.markNow()
        while (began.elapsedNow() < seconds.seconds) {
            seam.broadcast(frame(BEAT, frameBytes))
            delay(gapMs.milliseconds)
        }
    }

    private class Heard {
        var frames = 0
        var bytes = 0L
        var number = -1
        var longest = 0L
        var first = TimeSource.Monotonic.markNow()
        var last = first
    }

    private suspend fun listen(seam: Seam, heard: Heard, say: (String) -> Unit) {
        seam.incoming.collect { swatch ->
            val frame = swatch.toByteArray()
            val number = frame.decodeToString(0, HEADER).trim().toIntOrNull() ?: return@collect
            val now = TimeSource.Monotonic.markNow()
            if (heard.frames == 0) {
                heard.first = now
            } else {
                val silence = (now - heard.last).inWholeMilliseconds
                heard.longest = maxOf(heard.longest, silence)
                if (silence > SLOW) say("SILENCE ${silence}ms before frame $number")
                if (number != heard.number + 1) say("JUMP from ${heard.number} to $number")
            }
            heard.last = now
            heard.number = number
            heard.frames++
            heard.bytes += frame.size
            if (heard.frames % PROGRESS == 0) say("heard ${heard.frames} last=$number longestSilence=${heard.longest}ms")
        }
    }

    private fun frame(header: String, bytes: Int): ByteArray =
        ByteArray(maxOf(bytes, HEADER)).also { header.padEnd(HEADER, ' ').encodeToByteArray().copyInto(it) }

    /**
     * The line comes from Network.framework's own thread, before the seam has heard of the connection. So the far end is connected, and waits
     * for a greeting that does not come.
     */
    private fun SuiteLogCapture.stopAtTheFirstGreeting(say: (String) -> Unit) {
        val hasStopped = atomic(false)
        observe { _, message ->
            if (message.startsWith("nw.api.state id=") && " READY endpoint=" in message && hasStopped.compareAndSet(expect = false, update = true)) {
                say("STOPPING")
                raise(SIGSTOP)
                say("RESUMED")
            }
        }
    }

    /** Work in short pieces, as an app has. */
    private suspend fun spin() {
        var sum = 0L
        while (true) {
            val from = TimeSource.Monotonic.markNow()
            while (from.elapsedNow() < 20.milliseconds) sum += sum xor 0x5DEECE66DL
            yield()
        }
    }

    private fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

    private companion object {
        const val SEND = "send"
        const val READ = "read"
        const val BURST = "burst"
        const val GATHER = "gather"
        const val GREETING = "greeting"
        const val BEAT = "beat"
        const val TIMERS = "timers"
        const val SERVICE = "_ksuite8._tcp"
        const val ROOM_KEY = "kuilt-stalled-reader"
        const val HEADER = 12
        const val SLOW = 500L
        const val PROGRESS = 50

        /** More than an iPhone has cores. */
        const val BUSY = 16
        val DRAIN = 20.seconds
    }
}
