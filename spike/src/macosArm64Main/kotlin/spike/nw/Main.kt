package spike.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking

/** The Mac as the healthy third peer of [StalledPeerProbe]: `spike.kexe <seconds>`. */
public fun main(args: Array<String>) {
    val ended = CompletableDeferred<Unit>()
    StalledPeerProbe().start("mac", frameBytes = 0, gapMs = 0, seconds = args.firstOrNull()?.toInt() ?: 120) { line ->
        println(line)
        if (line.startsWith("===PROBE-END===")) ended.complete(Unit)
    }
    runBlocking { ended.await() }
}
