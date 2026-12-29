package us.tractat.kuilt.nw

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext

/**
 * What Apple's binding calls a connection, before its number. The JVM's side of the bridge gets the number alone from `nw_connect`, and
 * puts this in front.
 */
internal const val CONNECTION_ID_PREFIX: String = "nw-"

/**
 * The second half of [NwApi.connect], for a binding that has a name for a connection as soon as it dials: wait until [dial] has opened or failed.
 *
 * It goes by [NwApi.connectionStates], which cannot miss either. A caller that is cancelled first gives the dial up.
 */
internal suspend fun NwApi.awaitDialled(dial: NwConnectionId) {
    val state = try {
        connectionStates.mapNotNull { it[dial] }.first()
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) { disconnect(dial) }
        throw cancelled
    }
    if (state is NwConnState.Closed) throw NwConnectFailedException("dial ${dial.value} did not open: ${state.reason ?: "hung up"}")
}
