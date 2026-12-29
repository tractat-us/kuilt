package spike.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking

/**
 * The Mac as a peer of [StalledPeerProbe]. `spike.kexe <seconds>` is the healthy third peer of a run with two phones. `spike.kexe <role> [name=value]…`
 * takes a phone's place, so that a run can be tried without one.
 */
public fun main(args: Array<String>) {
    val ended = CompletableDeferred<Unit>()
    val seconds = args.firstOrNull()?.toIntOrNull()
    val arguments = if (args.isEmpty() || seconds != null) listOf("mac", "seconds=${seconds ?: 120}") else args.toList()
    StalledPeerProbe().start(arguments) { line ->
        println(line)
        if (line.startsWith("===PROBE-END===")) ended.complete(Unit)
    }
    runBlocking { ended.await() }
}
