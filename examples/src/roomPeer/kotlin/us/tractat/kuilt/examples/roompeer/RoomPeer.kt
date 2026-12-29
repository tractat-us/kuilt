package us.tractat.kuilt.examples.roompeer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a process of its own, on real sockets
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.handshaking
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.AdmissionFailure
import us.tractat.kuilt.session.AdoptRole
import us.tractat.kuilt.session.Liveness
import us.tractat.kuilt.session.MembershipEvent
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * One member of a room, in a process of its own: what `ReleasedBuildRoomTest` starts, once for each member, on
 * whichever kuilt it wants. It does what its stdin says, a command to a line ([commands]), and says what happens on
 * stdout, a line that starts with [SAYS]. Its log is on stderr.
 *
 * The arguments are `name=value`. A `host` waits on a port it picks and says; a `guest` dials `port`. The `mesh` fabric
 * takes any number of guests, and the `pair` one takes one. When stdin ends, so does the process: no child is left
 * behind by a test that was killed.
 */
fun main(args: Array<String>) {
    try {
        val options = Options(args.associate { it.substringBefore('=') to it.substringAfter('=') })
        say("running", "kuilt-session", jarOf(Room::class.java))
        val dying = CoroutineExceptionHandler { _, failure -> die(failure) }
        val peer = RoomPeer(options, CoroutineScope(SupervisorJob() + Dispatchers.Default + dying), told = stdin())
        runBlocking { peer.run() }
    } catch (failure: Throwable) {
        // An Error too: a classpath with another kuilt on it shows as a NoSuchMethodError.
        die(failure)
    }
}

/** The lines of stdin. It is read from the start, so that its end ends this process whatever that is waiting for. */
private fun stdin(): ReceiveChannel<String> {
    val lines = Channel<String>(Channel.UNLIMITED)
    thread(isDaemon = true, name = "stdin") {
        generateSequence(::readlnOrNull).forEach { lines.trySend(it) }
        exitProcess(0)
    }
    return lines
}

private const val SAYS = "@"

/** One line to the test, whole, whichever thread says it. */
private fun say(vararg words: String) = println("$SAYS ${words.joinToString(" ")}")

private fun die(failure: Throwable) {
    failure.printStackTrace()
    say("died", failure.toString().lineSequence().first())
    exitProcess(1)
}

/** Where [type] was loaded from. A test checks it against the kuilt that it asked for. */
internal fun jarOf(type: Class<*>): String = type.protectionDomain.codeSource.location.path

private class Options(private val given: Map<String, String>) {
    val id = PeerId(given.getValue("id"))
    val hosts = given.getValue("role") == "host"
    val isMesh = given.getValue("fabric") == "mesh"
    val port get() = given.getValue("port").toInt()

    /** How long one try at coming back may take. Long, so that a slow machine never decides a test. */
    val resumeTimeout = given["resumeTimeout"]?.toInt()?.seconds ?: 2.minutes

    /** How long a host holds the seat of a guest that is away, and a guest goes on trying. */
    val reconnectWindow = given["reconnectWindow"]?.toInt()?.seconds ?: 10.minutes

    /** `restored:rewoven!` writes the second word wherever this kuilt writes the first, as a later one might. */
    val misspell = given["misspell"]?.let { it.substringBefore(':').encodeToByteArray() to it.substringAfter(':').encodeToByteArray() }

    /** What this member shares with the room, if anything: `data` ([dataCommands]) or a `log` ([logCommands]). */
    val shares = given["shared"]

    /** The rule of what it shares that this member breaks, if any. */
    val breaks = given["breaks"]
}

private class RoomPeer(private val options: Options, private val scope: CoroutineScope, private val told: ReceiveChannel<String>) {
    private val factory = SeamRoomFactory(
        // Never woven: this program opens its own links and hands the room a seam.
        loom = InMemoryLoom(),
        scope = scope,
        clock = Clock.System::now,
        deviceKeyStore = InMemoryDeviceKeyStore(),
        actAs = { ActAs.Device },
        deviceId = { "device-${options.id.value}" },
        // A link that is cut is seen at once. The silence limits are only for a process that hangs.
        heartbeatConfig = HeartbeatConfig(1.seconds, 2.minutes, options.reconnectWindow, options.resumeTimeout),
        admitTimeout = 2.minutes,
    )

    private lateinit var room: Room
    private lateinit var link: SocketLink

    @Volatile
    private var mayReturn = CompletableDeferred<Unit>()

    /**
     * What a test can ask for. The word after the command, if any, is its argument.
     *
     * This file compiles against every kuilt in `roomPeerBuilds`, the one from before the floor too. A command that
     * needs what that one lacks is in `src/roomPeerSharing`, which only those that share a room have.
     */
    private val commands: Map<String, suspend (String) -> Unit> = mapOf(
        "say" to { text -> room.broadcast(text.encodeToByteArray()) },
        "cut" to {
            mayReturn = CompletableDeferred()
            link.cut()
        },
        "return" to { mayReturn.complete(Unit) },
        "leave" to {
            room.leave()
            say("left")
        },
    )

    suspend fun run() {
        room = if (options.hosts) host() else join()
        // Before the roster, which tells the test that this member can be spoken to: `incoming` repeats nothing.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { room.incoming.collect { say("heard", it.sender.value, it.payload.decodeToString()) } }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { room.events.collect(::sayEvent) }
        scope.launch { room.roster.collect { members -> say("roster", members.map { it.id.value + it.liveness.mark }.sorted().joinToString(",")) } }
        val all = commands + sharing()
        for (line in told) all.getValue(line.substringBefore(' '))(line.substringAfter(' ', ""))
    }

    private fun sharing(): Map<String, suspend (String) -> Unit> {
        val say = { word: String, text: String -> say(word, text) }
        return when (options.shares) {
            null -> emptyMap()
            "data" -> dataCommands(room, scope, options.breaks, say)
            "log" -> logCommands(room, scope, options.breaks, say)
            else -> error("nothing is called ${options.shares}")
        }
    }

    private val Liveness.mark get() = if (this is Liveness.Connected) "" else ":away"

    private fun sayEvent(event: MembershipEvent) {
        val refusal = ((event as? MembershipEvent.AdmissionFailed)?.reason as? AdmissionFailure.Rejected)
        when {
            refusal != null -> say("refused", refusal.code.id, refusal.message)
            event is MembershipEvent.HostLost || event is MembershipEvent.AdmissionFailed -> say("ended", event.toString())
            else -> say("event", event.toString())
        }
    }

    private suspend fun host(): Room {
        val server = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
        say("port", server.localPort.toString())
        val seam: Seam = if (options.isMesh) meshOf(options.id, Dispatchers.Default).also { takeGuests(server, it) } else pair(accept(server))
        val admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(CACHED_PERSONAS))
        return factory.adopt(seam, AdoptRole.Host(admission, RoomId("room")), memberName = options.id.value)
    }

    private fun takeGuests(server: ServerSocket, mesh: Mesh) = scope.launch {
        while (true) {
            val guest = accept(server)
            launch { mesh.tryLink(guest.connection)?.let { sayUnopened(it) } }
        }
    }

    private fun sayUnopened(why: Exception) = say("unopened", why.toString().lineSequence().first())

    private suspend fun join(): Room {
        if (!options.isMesh) return factory.adopt(pair(dial()), AdoptRole.Joiner, memberName = options.id.value)
        val mesh = meshOf(options.id, Dispatchers.Default)
        dialInto(mesh)
        // The mesh outlives its link, so a new link heals it in place, which is what `adopt` asks for.
        val comeBack: suspend () -> Seam = {
            mayReturn.await()
            mesh.also { dialInto(it) }
        }
        return factory.adopt(mesh, AdoptRole.Joiner, memberName = options.id.value, reweave = comeBack)
    }

    /** A greeting that took too long costs that link, and not this member. */
    private suspend fun dialInto(mesh: Mesh) {
        repeat(DIALS) {
            val why = mesh.tryLink(dial().connection) ?: return
            sayUnopened(why)
        }
        error("$DIALS links did not open")
    }

    private suspend fun pair(link: SocketLink): Seam = handshaking(link.connection, options.id, Dispatchers.Default)

    private suspend fun accept(server: ServerSocket): SocketLink = withContext(Dispatchers.IO) { SocketLink(server.accept(), ::misspelled) }

    private suspend fun dial(): SocketLink =
        withContext(Dispatchers.IO) { SocketLink(Socket(InetAddress.getLoopbackAddress(), options.port), ::misspelled) }.also { link = it }

    private fun misspelled(frame: ByteArray): ByteArray {
        val (word, other) = options.misspell ?: return frame
        require(word.size == other.size) { "a word of another length would break the frame around it" }
        val at = (0..frame.size - word.size).firstOrNull { start -> word.indices.all { frame[start + it] == word[it] } } ?: return frame
        say("misspelled", other.decodeToString())
        return frame.copyOf().also { other.copyInto(it, at) }
    }

    private companion object {
        const val BACKLOG = 16
        const val CACHED_PERSONAS = 16
        const val DIALS = 5
    }
}
