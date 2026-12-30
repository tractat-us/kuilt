package us.tractat.spike.nearby

import android.content.Context
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.nearby.NearbyTag
import us.tractat.kuilt.nearby.nearbyLoom
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * What one phone does. It uses only what `kuilt-nearby` 0.7 has too, so that the app can be built on that.
 *
 * | Role | What it does |
 * |---|---|
 * | `talk` | hosts, waits for the other phone, then broadcasts numbered frames of `frame` bytes, `gap` ms apart, for `seconds` |
 * | `read` | joins, and reads for `seconds` or until the other phone has left. `delay` is how long it takes over each frame, in ms |
 * | `burst` | hosts `rounds` times: `frames` frames at once, a `flush`, and then it leaves. With `flush=0` it leaves at once |
 * | `gather` | joins as often, and counts what it got of each round |
 * | `quit` | breaks off while it connects, just after it has asked the radio for something, and at the end meets the other phone properly |
 * | `stand` | goes on hosting or joining until it has met the one that quits |
 *
 * Both `talk` and `read` broadcast a word of 12 bytes every `beat` ms beside that, if it is given, and say how long the other phone was silent
 * at most. `busy=1` keeps every core at work. `host=1` makes `quit` or `stand` the host.
 */
internal class NearbyProbe(
    context: Context,
    private val scope: CoroutineScope,
    private val arguments: List<String>,
    private val tell: (String) -> Unit,
    private val show: (Int) -> Unit,
) {
    private val given = arguments.filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
    private val role = arguments.first { '=' !in it }
    private val seconds = number("seconds", 60)
    private val frameBytes = number("frame", 1_024)
    private val rounds = number("rounds", 20)
    private val asked = Channel<String>(Channel.UNLIMITED)
    private val loom: Loom =
        if (role == "quit") watchedLoom(context, scope, SERVICE) { asked.trySend(it) } else nearbyLoom(context, scope, serviceId = SERVICE)

    private fun number(name: String, standard: Int): Int = given[name]?.toInt() ?: standard

    private fun say(text: String) = tell("${System.currentTimeMillis()} [$role] $text")

    suspend fun run() {
        say("pid=${Process.myPid()} ${arguments.joinToString(" ")}")
        val work = if (number("busy", 0) == 1) List(2 * Runtime.getRuntime().availableProcessors()) { scope.launch(Dispatchers.Default) { spin() } } else emptyList()
        try {
            when (role) {
                "talk" -> session(loom.host(Pattern("phones"))) { talk(it) }
                "read" -> session(join()) { read(it) }
                "burst" -> repeat(rounds) { round -> burst(round) }
                "gather" -> gather()
                "quit" -> quit()
                "stand" -> stand()
                else -> error("no role '$role'")
            }
        } finally {
            work.forEach { it.cancel() }
        }
    }

    private suspend fun join(): Seam = loom.join(NearbyTag("phones", ""))

    private suspend fun session(seam: Seam, body: suspend (Seam) -> Unit) {
        try {
            coroutineScope {
                val watchers = listOf(
                    launch { seam.peers.collect { peers -> say("peers=${peers.size} ${peers.map { it.value.take(8) }}"); show(peers.size) } },
                    launch { seam.state.collect { say("state=$it") } },
                )
                val beat = number("beat", 0)
                val beating = if (beat > 0) listOf(launch { beat(seam, beat) }, launch { listenFor(seam) }) else emptyList()
                body(seam)
                (watchers + beating).forEach { it.cancel() }
            }
        } finally {
            seam.close()
            say("closed")
        }
    }

    private suspend fun beat(seam: Seam, gap: Int) {
        seam.peers.first { it.size == 2 }
        while (seam.state.value !is SeamState.Torn) {
            seam.broadcast(frame(BEAT, 0, HEADER))
            delay(gap.milliseconds)
        }
    }

    /** What a session's heartbeats go by: how long ago anything came from the other phone. */
    private suspend fun listenFor(seam: Seam) {
        val other = seam.peers.first { it.size == 2 }.first { it != seam.selfId }
        var last: Long? = null
        var since = TimeSource.Monotonic.markNow()
        var longest = 0L
        while (true) {
            val now = seam.lastArrival(other)
            if (now != last) {
                last = now
                since = TimeSource.Monotonic.markNow()
            }
            val silent = since.elapsedNow().inWholeMilliseconds
            if (silent > longest + 1_000) {
                longest = silent
                say("QUIET $longest")
            }
            delay(200.milliseconds)
        }
    }

    private suspend fun talk(seam: Seam) {
        withTimeout(NOBODY_COMES) { seam.peers.first { it.size == 2 } }
        say("READY")
        // The reader's beats, which show this end that it is there.
        val hearing = scope.launch { seam.incoming.collect { say("alive") } }
        val gap = number("gap", 100)
        val began = TimeSource.Monotonic.markNow()
        var number = 0
        while (began.elapsedNow() < seconds.seconds && seam.state.value !is SeamState.Torn) {
            seam.broadcast(frame("$number", number))
            number++
            if (gap > 0) delay(gap.milliseconds)
        }
        say("SENT $number")
        // A slow reader may need minutes for what it has been sent. It leaves when it has all of it.
        if (seam.state.value !is SeamState.Torn) {
            seam.broadcast(frame(LAST, 0))
            withTimeoutOrNull(READS_THE_REST) { seam.state.first { it is SeamState.Torn } }
        }
        hearing.cancel()
    }

    private suspend fun read(seam: Seam) {
        val slowness = number("delay", 0)
        var frames = 0
        var bytes = 0L
        var expected = 0
        var began = TimeSource.Monotonic.markNow()
        var last = began
        var since = began
        var sinceBytes = 0L
        withTimeoutOrNull(seconds.seconds) {
            // The flow ends as the session does.
            seam.incoming.first { swatch ->
                val frame = swatch.toByteArray()
                val header = frame.decodeToString(0, HEADER).trim()
                if (header == LAST) return@first true
                if (header == BEAT) {
                    say("alive")
                    return@first false
                }
                val number = header.toInt()
                last = TimeSource.Monotonic.markNow()
                if (frames == 0) {
                    began = last
                    since = last
                }
                if (number != expected) say("JUMP from ${expected - 1} to $number")
                if (!isWhole(frame, number)) say("DAMAGED $number")
                expected = number + 1
                frames++
                bytes += frame.size
                sinceBytes += frame.size
                if (since.elapsedNow() >= 5.seconds) {
                    say("RATE ${sinceBytes / since.elapsedNow().inWholeMilliseconds} KB/s")
                    since = last
                    sinceBytes = 0
                }
                if (given["gap"] != null || frameBytes < 1_024 || frames % 10 == 0) say("alive")
                if (slowness > 0) delay(slowness.milliseconds)
                false
            }
        }
        say("HEARD $frames frames of $bytes bytes in ${(last - began).inWholeMilliseconds}ms")
    }

    private suspend fun burst(round: Int) {
        val seam = loom.host(Pattern("phones"))
        try {
            withTimeout(NOBODY_COMES) { seam.peers.first { it.size == 2 } }
            repeat(number("frames", 200)) { seam.broadcast(frame("$round/$it", it)) }
            // `Drained` says that the other phone has it all. Without it, the disconnect throws away what is still on its way.
            if (number("flush", 1) == 1) say("FLUSH $round ${seam.flush(20.seconds)}")
        } finally {
            seam.close()
        }
        say("ROUND $round sent=${number("frames", 200)}")
    }

    private suspend fun gather() {
        val got = mutableMapOf<Int, Int>()
        while ((got.keys.maxOrNull() ?: -1) < rounds - 1) {
            val seam = join()
            try {
                withTimeoutOrNull(NOBODY_COMES) {
                    seam.incoming.collect { swatch ->
                        val round = swatch.toByteArray().decodeToString(0, HEADER).substringBefore('/').toInt()
                        got[round] = (got[round] ?: 0) + 1
                    }
                }
            } finally {
                seam.close()
            }
            say("GOT-SO-FAR $got")
        }
        say("GOT ${got.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}:${it.value}" }}")
    }

    private suspend fun weave(): Seam = if (number("host", 0) == 1) loom.host(Pattern("phones")) else join()

    /** Google's library goes on with what it was asked for when its caller is cancelled. So this asks whether a hang-up right behind it counts. */
    private suspend fun quit() {
        val moments = if (number("host", 0) == 1) listOf("accept") else listOf("request", "accept")
        for (moment in moments) for (after in QUITS_AFTER) {
            while (asked.tryReceive().isSuccess) Unit
            val attempt = scope.launch { attempt { seam -> seam.state.first { it is SeamState.Torn } } }
            val came = withTimeoutOrNull(NOBODY_COMES) { asked.receiveAsFlow().first { it == moment } } != null
            delay(after.milliseconds)
            attempt.cancelAndJoin()
            say(if (came) "QUIT $after ms after $moment" else "NEVER-ASKED $moment")
        }
        val began = TimeSource.Monotonic.markNow()
        withTimeoutOrNull(MEETS_AGAIN) {
            while (true) {
                val met = attempt { seam ->
                    seam.peers.first { it.size == 2 }
                    seam.broadcast(frame(LAST, 0, HEADER))
                    say("MET after ${began.elapsedNow().inWholeMilliseconds}ms ${seam.flush(20.seconds)}")
                }
                if (met) return@withTimeoutOrNull
                delay(500.milliseconds)
            }
        } ?: say("NEVER-MET")
    }

    private suspend fun stand() {
        var heardLast = false
        withTimeoutOrNull(seconds.seconds) {
            while (!heardLast) {
                attempt { seam -> seam.incoming.first { swatch -> swatch.toByteArray().decodeToString(0, HEADER).trim() == LAST } }
                    .also { heardLast = it }
                if (!heardLast) delay(500.milliseconds)
            }
        }
        say("STOOD $heardLast")
    }

    /** One session, if there comes to be one. Returns whether [body] came to its end. */
    private suspend fun attempt(body: suspend (Seam) -> Unit): Boolean =
        try {
            val seam = weave()
            try {
                body(seam)
            } finally {
                withContext(NonCancellable) { seam.close() }
            }
            true
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            say("ATTEMPT-FAILED $failure")
            false
        }

    /** A header, and bytes that can be told from any other frame's. */
    private fun frame(header: String, number: Int, size: Int = frameBytes): ByteArray =
        ByteArray(maxOf(size, HEADER)) { (it * 31 + number).toByte() }.also { header.padEnd(HEADER, ' ').encodeToByteArray().copyInto(it) }

    private fun isWhole(frame: ByteArray, number: Int): Boolean =
        (HEADER until frame.size).all { frame[it] == (it * 31 + number).toByte() }

    private suspend fun spin() {
        var sum = 0L
        while (true) {
            val from = TimeSource.Monotonic.markNow()
            while (from.elapsedNow() < 20.milliseconds) sum += sum xor 0x5DEECE66DL
            yield()
        }
    }

    private companion object {
        const val SERVICE = "us.tractat.spike.nearby"
        const val HEADER = 12
        const val LAST = "last"
        const val BEAT = "beat"
        val NOBODY_COMES = 60.seconds
        val READS_THE_REST = 400.seconds
        val MEETS_AGAIN = 90.seconds

        /** In ms. An accept takes some tens of them, and what follows it some hundreds. */
        val QUITS_AFTER = listOf(0, 2, 10, 50, 200, 1_000)
    }
}
