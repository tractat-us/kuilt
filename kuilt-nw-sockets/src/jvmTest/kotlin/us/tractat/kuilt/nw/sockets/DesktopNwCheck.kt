package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a program for a person to run, on a real network
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.freshPeerId
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * For a person at a Windows or Linux computer with an iPhone on the same Wi-Fi: weave with it, and say
 * everything that happens. `./gradlew :kuilt-nw-sockets:desktopCheck` puts it in a folder to copy across.
 *
 * Its arguments are the service type, the room key and, if you like, the peer id. It runs until Enter is
 * pressed, or for as many seconds as `-Dseconds=` says, and then closes the loom and says what is left.
 */
fun main(args: Array<String>) {
    System.setProperty("kotlin-logging-to-jul", "true") // kuilt's own warnings, with no logging library to set up
    if (args.size !in 2..3) {
        println("usage: DesktopNwCheck <service type> <room key> [peer id]")
        exitProcess(2)
    }
    val (serviceType, roomKey) = args
    val selfId = args.getOrNull(2)?.let(::PeerId) ?: freshPeerId()
    val began = TimeSource.Monotonic.markNow()
    fun say(what: String) = println("${began.elapsedNow().inWholeMilliseconds.toString().padStart(7)} ms  $what")

    say("I am ${selfId.value}, looking for $serviceType on:")
    LocalNetwork.all().forEach { say("  ${it.device}  ${it.address.hostAddress}/${it.prefixLength}") }
    runBlocking {
        val nearby = desktopNwDiscoverySource(serviceType)
        val loom = desktopNwLoom(serviceType, roomKey, selfId, weaveTimeout = Duration.INFINITE)
        val watching = launch(Dispatchers.Default) {
            launch { nearby.discoveries().collect { say("nearby: ${it.peerKey}, listed as \"${it.sessionName}\"") } }
            launch { nearby.departures().collect { say("gone: $it") } }
            launch { loom.visiblePeers.map { peers -> peers.map { it.serviceName } }.collect { say("the loom sees $it") } }
            val seam = loom.host(Pattern("quick-play", roomKey = roomKey))
            try {
                launch { seam.state.collect { say("session: $it") } }
                launch { seam.peers.map { peers -> peers.map { it.value } }.collect { say("in the session: $it") } }
                launch { seam.incoming.collect { say("heard from ${it.sender?.value}: ${it.toByteArray().size} bytes") } }
                while (true) {
                    seam.broadcast("hello from ${selfId.value}".encodeToByteArray())
                    delay(5.seconds)
                }
            } finally {
                seam.close()
            }
        }
        untilToldToStop()
        say("closing")
        watching.cancel()
        watching.join()
        loom.close()
    }
    val mine = { Thread.getAllStackTraces().keys.filter { it.name.startsWith(SOCKET_THREADS) || "JmDNS" in it.name } }
    val patience = TimeSource.Monotonic.markNow()
    while (mine().isNotEmpty() && patience.elapsedNow() < 20.seconds) Thread.sleep(100)
    say("closed; threads left: ${mine().map { it.name }}")
}

private suspend fun untilToldToStop() {
    val seconds = System.getProperty("seconds")?.toInt()
    if (seconds != null) delay(seconds.seconds) else withContext(Dispatchers.IO) { readlnOrNull() }
}
