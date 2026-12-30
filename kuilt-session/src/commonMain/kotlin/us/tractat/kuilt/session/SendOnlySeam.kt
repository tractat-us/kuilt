package us.tractat.kuilt.session

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalAttested
import us.tractat.kuilt.core.PrincipalRoster
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.flushFromThisDevice
import us.tractat.kuilt.core.raceCollapse
import kotlin.time.Duration

/**
 * Everything a lobby or a room may do with its [Seam] except read it. [Seam.incoming] allows one
 * collector, and [SeamReader] is that collector, so this type has no `incoming`: a second reader does
 * not compile (#4334). It is deliberately not a [Seam], which would bring `incoming` back.
 */
internal class SendOnlySeam(private val wire: Seam) {
    val selfId: PeerId get() = wire.selfId
    val peers: StateFlow<Roster> get() = wire.peers
    val state: StateFlow<SeamState> get() = wire.state
    val capability: StateFlow<TransportCapability> get() = wire.capability
    val maxPayloadBytes: Int? get() = wire.maxPayloadBytes

    /** Who the fabric attested each peer as, on a seam that says so per peer ([PrincipalRoster]), or null. */
    val attestedPrincipals: StateFlow<Map<PeerId, Principal>>? get() = (wire as? PrincipalRoster)?.attestedPrincipals

    /** Who the fabric attested the one far end as, on a seam that says so ([PrincipalAttested]), or null. */
    val principal: Principal? get() = (wire as? PrincipalAttested)?.principal

    suspend fun broadcast(payload: ByteArray): Unit = wire.broadcast(payload)

    suspend fun sendTo(peer: PeerId, payload: ByteArray): Unit = wire.sendTo(peer, payload)

    suspend fun flush(timeout: Duration): FlushOutcome = wire.flush(timeout)

    /** [Seam.flushFromThisDevice] over this seam. */
    suspend fun flushFromThisDevice(timeout: Duration): FlushOutcome = wire.flushFromThisDevice(timeout)

    fun arrivedFrom(peer: PeerId): Long? = wire.arrivedFrom(peer)

    suspend fun close(reason: CloseReason = CloseReason.Normal): Unit = wire.close(reason)

    /** [Seam.raceCollapse] over this seam. */
    suspend fun <T> raceCollapse(abortWhen: (Set<PeerId>) -> Boolean, body: suspend () -> T): T =
        wire.raceCollapse(abortWhen, body)

    /** [other] as a send-only seam: this very object when [other] is the seam it stands for. */
    fun viewOf(other: Seam): SendOnlySeam = if (other === wire) this else SendOnlySeam(other)
}
