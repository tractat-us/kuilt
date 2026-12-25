package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred

/**
 * One send that Network.framework has been given and has not yet taken (#4368).
 *
 * Whichever of [taken] and [failed] comes first decides it, and later calls do nothing: a completion and the
 * connection's close can race, and each must be free to report. Nobody has to be waiting in [await] when it
 * is decided, or ever.
 */
internal class NwSendInFlight(private val connectionId: NwConnectionId) {
    /** Why it failed, or `null` if the bytes were taken. */
    private val ended = CompletableDeferred<String?>()

    fun taken() {
        ended.complete(null)
    }

    fun failed(why: String) {
        ended.complete(why)
    }

    /** @throws NwSendFailedException if the transport did not take the bytes. Never a cancellation of its own. */
    suspend fun await() {
        ended.await()?.let { why -> throw NwSendFailedException("connection '${connectionId.value}': $why") }
    }
}
