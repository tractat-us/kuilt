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

/** A kuilt to run a room peer on: one of `roomPeerBuilds` in `examples/build.gradle.kts`, on the classpath Gradle resolved for it. */
internal class KuiltBuild(val name: String, val release: String, val sharesARoom: Boolean, val classpath: String) {
    /** What the path of its jar of [module] has to hold. */
    fun jarHolds(module: String): String = if (isThisCheckout) "/$module/build/" else "/$module-jvm-$release.jar"
    val isThisCheckout: Boolean get() = release.isEmpty()

    override fun toString(): String = name

    companion object {
        private const val PREFIX = "room.peer."

        /** All of them, as Gradle passes them. */
        private val all: List<KuiltBuild> = System.getProperties().stringPropertyNames().filter { it.startsWith(PREFIX) }.sorted().map { property ->
            // ALLOW-selfSkipGate: a build that Gradle passes. With none the tests fail, and do not skip.
            val (release, sharesARoom, classpath) = System.getProperty(property).split('|', limit = 3)
            KuiltBuild(property.removePrefix(PREFIX), release, sharesARoom.toBooleanStrict(), classpath)
        }

        /** The code in this checkout. */
        val current: KuiltBuild get() = all.single { it.isThisCheckout }

        /** Those that have to share a room with [current], itself among them. */
        val sharingARoom: List<KuiltBuild> get() = all.filter { it.sharesARoom }.also { check(it.isNotEmpty()) { "no build shares a room" } }

        /** Releases from before the floor. */
        val belowFloor: List<KuiltBuild> get() = all.filterNot { it.sharesARoom }.also { check(it.isNotEmpty()) { "no build is from before the floor" } }
    }
}

/**
 * The processes of one test. Each is one member of a room, a `RoomPeer` on a kuilt of its own.
 *
 * A wait ends when a peer says what is waited for. The time limit is there only to end a test that hangs, so it is
 * long: a slow machine makes a test slow and never red. A failure carries what every peer said and logged. [close] ends
 * each process by its own handle, and waits for it.
 */
internal class RoomPeers(val limit: Duration = 3.minutes) : AutoCloseable {
    /** One lock for all of them, so that a wait on one peer sees the end of another. */
    val lock = ReentrantLock()
    val changed = lock.newCondition()
    private val peers = mutableListOf<RoomPeerProcess>()

    val all: List<RoomPeerProcess> get() = lock.withLock { peers.toList() }

    /** A host on [build], once it says its port. */
    fun host(id: String, build: KuiltBuild, vararg options: String): RoomPeerProcess =
        start(id, build, "role=host", *options).also { host -> host.until("its port") { host.port != null } }

    fun guest(id: String, build: KuiltBuild, of: RoomPeerProcess, vararg options: String): RoomPeerProcess =
        start(id, build, "role=guest", "port=${of.port}", *options)

    /** Ann, who hosts, Bob, and Carol on Ann's kuilt, once each of them lists the two others. */
    fun roomOfThree(
        host: KuiltBuild,
        guest: KuiltBuild,
        hostOptions: List<String> = emptyList(),
        guestOptions: List<String> = emptyList(),
        carolsOptions: List<String> = emptyList(),
    ): Triple<RoomPeerProcess, RoomPeerProcess, RoomPeerProcess> {
        val ann = host("ann", host, "fabric=mesh", *hostOptions.toTypedArray())
        val carol = guest("carol", host, of = ann, "fabric=mesh", *carolsOptions.toTypedArray())
        val bob = guest("bob", guest, of = ann, "fabric=mesh", *guestOptions.toTypedArray())
        val everybody = listOf(ann, bob, carol)
        // One that is refused shows in no roster, so the others would wait for it in vain.
        val refused = { everybody.firstNotNullOfOrNull { peer -> peer.end?.let { "${peer.id} is not in: $it" } } }
        everybody.forEach { peer -> peer.until("everybody else", hopeless = refused) { peer.roster == everybody.minus(peer).ids() } }
        return Triple(ann, bob, carol)
    }

    private fun start(id: String, build: KuiltBuild, vararg options: String): RoomPeerProcess {
        val command = listOf(
            File(System.getProperty("java.home"), "bin/java").path, "-Xmx256m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1",
            "-cp", build.classpath, "us.tractat.kuilt.examples.roompeer.RoomPeerKt", "id=$id",
        ) + options
        val peer = RoomPeerProcess(id, build, ProcessBuilder(command).start(), this)
        lock.withLock { peers += peer }
        return peer.also { it.checkRuns("kuilt-session") }
    }

    /**
     * Wait until [isSo] of [peer]. It fails at once, with what everybody said, when [peer] is refused or loses its room,
     * when any peer dies, or when [hopeless] says why there is no use in waiting.
     */
    fun await(peer: RoomPeerProcess, what: String, limit: Duration, hopeless: () -> String?, isSo: () -> Boolean) {
        var left = limit.inWholeNanoseconds
        lock.withLock {
            while (!isSo()) {
                val why = peer.end ?: peers.firstNotNullOfOrNull { it.death } ?: hopeless() ?: "nothing came in $limit".takeIf { left <= 0 }
                if (why != null) throw failure("${peer.id}: waited for $what, and $why")
                left = changed.awaitNanos(left)
            }
        }
    }

    /** [what] went wrong, and under it the data that each of them holds, and then what everybody said. */
    fun failure(what: String, cause: Throwable? = null): AssertionError = lock.withLock {
        AssertionError((listOf(what) + peers.mapNotNull { it.holds } + peers.map { it.transcript() }).joinToString("\n"), cause)
    }

    override fun close() = peers.forEach { it.stop() }
}

/** A log as a member says it. */
internal data class LogHeld(private val said: String) {
    val snapshot: String = said.substringBefore(' ')
    val entries: Map<Long, String> = said.substringAfter(' ', "").split(' ').filter { it.isNotEmpty() }
        .associate { it.substringBefore(':').toLong() to it.substringAfter(':') }

    /** What the snapshot covers. */
    val floor: Long get() = snapshot.substringBefore(':').toLongOrNull() ?: 0L
    val end: Long get() = entries.keys.maxOrNull() ?: floor

    override fun toString(): String = said
}

internal fun List<RoomPeerProcess>.ids(): Set<String> = map { it.id }.toSet()

/** One child process, by the lines it says. */
internal class RoomPeerProcess(val id: String, private val build: KuiltBuild, private val process: Process, private val peers: RoomPeers) {
    /** All of it, both streams, as it came. Under the lock of [peers], as is [openStreams]. */
    private val output = mutableListOf<String>()
    private var openStreams = 2

    init {
        read(process.inputStream)
        read(process.errorStream)
    }

    private fun read(stream: InputStream) = thread(isDaemon = true, name = "room peer $id") {
        try {
            stream.bufferedReader().useLines { lines -> lines.forEach { line -> change { output += line } } }
        } catch (_: IOException) {
            // The process was ended by force.
        } finally {
            change { openStreams-- }
        }
    }

    private fun change(change: () -> Unit) = peers.lock.withLock {
        change()
        peers.changed.signalAll()
    }

    /** What it has told the test so far. */
    val said: List<String> get() = peers.lock.withLock { output.filter { it.startsWith("@ ") }.map { it.removePrefix("@ ") } }

    private fun last(word: String): String? = said.lastOrNull { it.startsWith("$word ") }?.removePrefix("$word ")

    val port: String? get() = last("port")

    /** What its list holds: the elements in order, and how many are still in its log, removed ones too. */
    val list: String? get() = last("list")

    /** What its map holds, as `key=value` in the order of the keys. */
    val map: String? get() = last("map")

    /** Both, or its log, for a failure to show. Null for a member that shares nothing. */
    val holds: String? get() = list?.let { "$id holds the list $it and the map $map" } ?: log?.let { "$id holds the log $it and the moves $moves" }

    /** What its Raft log holds: the snapshot in words, or `none`, and then each entry as its index and its bytes. */
    val log: LogHeld? get() = last("log")?.let(::LogHeld)

    /** What its app was given, in order. */
    val moves: List<String> get() = last("moves").orEmpty().split(',').filter { it.isNotEmpty() }

    /** What its last read showed. */
    val read: List<String> get() = last("read").orEmpty().split(',').filter { it.isNotEmpty() }

    val committed: Long get() = last("committed")?.toLong() ?: 0L

    val leads: Boolean get() = last("role") == "Leader"

    /** Tells it to do a step of the log, and waits. Returns null once that is done, or why it has to be tried again. */
    fun does(command: String): String? {
        val before = said.count { it.startsWith("done ") }
        tell(command)
        until("it to $command") { said.count { it.startsWith("done ") } > before }
        return last("done")?.takeIf { it != "ok" }
    }

    /** What each `rounds` command found. */
    val rounds: List<String> get() = said.filter { it.startsWith("rounds ") }.map { it.removePrefix("rounds ") }

    /** The code of the refusal it got, if it got one. */
    val refusal: String? get() = last("refused")?.substringBefore(' ')

    /** Who it lists now, itself left out, each with `:away` while its link is down. */
    val roster: Set<String> get() = last("roster").orEmpty().split(',').filter { it.isNotEmpty() }.toSet()

    /** Whether it has ever listed [other], here or away. */
    fun everListed(other: RoomPeerProcess): Boolean =
        said.filter { it.startsWith("roster ") }.any { line -> line.removePrefix("roster ").split(',').any { it.substringBefore(':') == other.id } }

    fun heard(from: RoomPeerProcess, text: String): Boolean = "heard ${from.id} $text" in said

    /** Whether its room told it of a [us.tractat.kuilt.session.MembershipEvent] of this [name]. */
    fun saw(name: String): Boolean = said.any { it.startsWith("event $name(") }

    /** How many lines of its log hold [text]. */
    fun logged(text: String): Int = peers.lock.withLock { output.count { text in it } }

    /** How its process ended, if it has. */
    val death: String?
        get() = said.firstOrNull { it.startsWith("died ") }?.let { "$id said: $it" }
            ?: "the process of $id has ended".takeIf { peers.lock.withLock { openStreams == 0 } }

    /** How its room ended, if it has. */
    val end: String? get() = said.firstOrNull { line -> ENDS.any { line.startsWith("$it ") } }?.let { "it said: $it" }

    fun tell(command: String) {
        try {
            process.outputStream.apply {
                write("$command\n".encodeToByteArray())
                flush()
            }
        } catch (closed: IOException) {
            throw peers.failure("$id: could not be told to $command, since its process has ended", closed)
        }
    }

    /** As [RoomPeers.await]. */
    fun until(what: String, limit: Duration = peers.limit, hopeless: () -> String? = { null }, isSo: () -> Boolean) =
        peers.await(this, what, limit, hopeless, isSo)

    fun transcript(): String = peers.lock.withLock { (listOf("--- $id") + worthShowing(output, KEPT_LINES)).joinToString("\n") }

    /** Waits until it says where it has its [module] from, and fails when that is not the kuilt it was to run. */
    fun checkRuns(module: String) {
        until("its jar of $module") { last("running $module") != null }
        val jar = last("running $module").orEmpty()
        check(build.jarHolds(module) in jar) { "$id was to run $build, and has its $module from $jar" }
    }

    /** Ends it by force, as a crash would. */
    fun kill() {
        process.destroyForcibly()
    }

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
        val ENDS = listOf("refused", "ended")
        const val KEPT_LINES = 200
        const val GRACE_SECONDS = 10L
    }
}

/**
 * The [last] lines of [output], and of what is before them all but the chatter: what a member said, its warnings, a stack
 * trace. A round logs a few lines each 100 ms, so the last lines alone are often nothing else.
 */
internal fun worthShowing(output: List<String>, last: Int): List<String> {
    val (early, late) = output.dropLast(last) to output.takeLast(last)
    val kept = early.filterNot(CHATTER::containsMatchIn)
    return if (kept.size == early.size) output else kept + "... ${early.size - kept.size} lines of chatter left out, from among those above" + late
}

/** A line as `logback.xml` of the room peers writes it, and of no importance. */
private val CHATTER = Regex("^[0-9:.]+ (INFO|DEBUG|TRACE) ")
