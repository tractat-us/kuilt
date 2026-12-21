package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The threads of every loom in this process. */
internal fun socketThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filter { it.name.startsWith(SOCKET_THREADS) }.toSet()

/** By identity, because other tests in this process may have looms of their own. */
internal suspend fun awaitEnd(threads: Set<Thread>) {
    withTimeout(20.seconds) { while (threads.any { it.isAlive }) delay(20.milliseconds) }
}
