package us.tractat.kuilt.examples.roompeer

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** A kuilt to run a room peer on: the classpath Gradle resolved for it, and what the path of its jar has to hold. */
internal enum class KuiltBuild(private val property: String, val jarHolds: String) {
    /** The code in this checkout. */
    Current("room.peer.current", "/kuilt-session/build/"),

    /** The last release before the floor, from Maven Central. */
    BelowFloor("room.peer.belowFloor", "/kuilt-session-jvm-0.7.9.jar"),
    ;

    // ALLOW-selfSkipGate: the classpath Gradle passes. Without it the test fails, and does not skip.
    val classpath: String get() = checkNotNull(System.getProperty(property)) { "$property is not set: run this through Gradle" }
}

/**
 * The processes of one test. Each is one member of a room, a `RoomPeer` on a kuilt of its own.
 *
 * A wait ends when a peer says what is waited for. The time limit is there only to end a test that hangs, so it is
 * long: a slow machine makes a test slow and never red. A failure carries what every peer said and logged. [close] ends
 * each process by its own handle, and waits for it.
 */
internal class RoomPeers(private val limit: Duration = 3.minutes) : AutoCloseable {
    private val peers = mutableListOf<RoomPeerProcess>()

    /** A host on [build], once it says its port. */
    fun host(id: String, build: KuiltBuild, vararg options: String): RoomPeerProcess =
        start(id, build, "role=host", *options).also { host -> host.until("its port") { host.port != null } }

    fun guest(id: String, build: KuiltBuild, of: RoomPeerProcess, vararg options: String): RoomPeerProcess =
        start(id, build, "role=guest", "port=${of.port}", *options)

    private fun start(id: String, build: KuiltBuild, vararg options: String): RoomPeerProcess {
        val command = listOf(
            File(System.getProperty("java.home"), "bin/java").path, "-Xmx256m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
            "-cp", build.classpath, "us.tractat.kuilt.examples.roompeer.RoomPeerKt", "id=$id",
        ) + options
        val peer = RoomPeerProcess(id, ProcessBuilder(command).start(), limit) { peers.joinToString("\n") { it.transcript() } }
        peers += peer
        peer.until("which kuilt it runs") { peer.jar != null }
        check(build.jarHolds in checkNotNull(peer.jar)) { "$id was to run $build, and runs ${peer.jar}" }
        return peer
    }

    override fun close() = peers.forEach { it.stop() }
}

/** One child process, by the lines it says. */
internal class RoomPeerProcess(
    val id: String,
    private val process: Process,
    private val limit: Duration,
    private val everybody: () -> String,
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()

    /** All of it, both streams, as it came. */
    private val output = mutableListOf<String>()
    private val readers = listOf(reading(process.inputStream), reading(process.errorStream))

    private fun reading(stream: InputStream) = thread(isDaemon = true, name = "room peer $id") {
        stream.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                lock.withLock {
                    output += line
                    changed.signalAll()
                }
            }
        }
        lock.withLock { changed.signalAll() }
    }

    /** What it has told the test so far. */
    val said: List<String> get() = lock.withLock { output.filter { it.startsWith("@ ") }.map { it.removePrefix("@ ") } }

    private fun last(word: String): String? = said.lastOrNull { it.startsWith("$word ") }?.removePrefix("$word ")

    val jar: String? get() = last("running")
    val port: String? get() = last("port")

    /** The code of the refusal it got, if it got one. */
    val refusal: String? get() = last("refused")?.substringBefore(' ')

    /** Who it lists now, itself left out, each with `:away` while its link is down. */
    val roster: Set<String> get() = last("roster").orEmpty().split(',').filter { it.isNotEmpty() }.toSet()

    /** Whether it has ever listed [other], here or away. */
    fun everListed(other: RoomPeerProcess): Boolean =
        said.filter { it.startsWith("roster ") }.any { line -> line.removePrefix("roster ").split(',').any { it.substringBefore(':') == other.id } }

    fun heard(from: RoomPeerProcess, text: String): Boolean = "heard ${from.id} $text" in said

    /** How many lines of its log hold [text]. */
    fun logged(text: String): Int = lock.withLock { output.count { text in it } }

    fun tell(command: String) {
        try {
            process.outputStream.apply {
                write("$command\n".encodeToByteArray())
                flush()
            }
        } catch (closed: IOException) {
            throw AssertionError("$id: could not be told to $command, since its process has ended\n${everybody()}", closed)
        }
    }

    /**
     * Wait until [isSo]. It fails at once, with what everybody said, when this peer is refused, loses its room or
     * dies, or when [hopeless] says there is no use in waiting.
     */
    fun until(what: String, hopeless: () -> Boolean = { false }, isSo: () -> Boolean) {
        var left = limit.inWholeNanoseconds
        lock.withLock {
            while (!isSo()) {
                val end = said.firstOrNull { line -> ENDS.any { line.startsWith("$it ") } }
                val why = when {
                    end != null -> "it said: $end"
                    hopeless() -> "there is no use in waiting"
                    readers.none { it.isAlive } -> "its process has ended"
                    left <= 0 -> "nothing after $limit"
                    else -> null
                }
                if (why != null) throw AssertionError("$id: waited for $what, and $why\n${everybody()}")
                left = changed.awaitNanos(left)
            }
        }
    }

    fun transcript(): String = lock.withLock { (listOf("--- $id") + output.takeLast(KEPT_LINES)).joinToString("\n") }

    /** Ends it, by its stdin and then by force, and waits. */
    fun stop() {
        try {
            process.outputStream.close()
        } catch (_: IOException) {
            // It has ended already, with a command unread.
        }
        if (!process.waitFor(GRACE_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
    }

    private companion object {
        val ENDS = listOf("refused", "ended", "died")
        const val KEPT_LINES = 200
        const val GRACE_SECONDS = 10L
    }
}
