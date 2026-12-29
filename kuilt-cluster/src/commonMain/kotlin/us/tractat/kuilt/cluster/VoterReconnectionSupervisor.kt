package us.tractat.kuilt.cluster

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.fabric.AddedLink
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.util.ExponentialBackoff
import kotlin.time.Duration

/**
 * Keep [mesh]'s links to [dialTargets] alive forever by re-dialing any that drop. One child coroutine
 * per target watches "is this peer present?" and, while absent, re-dials under [backoff]; [collectLatest]
 * cancels the redial the instant the peer returns. Only the peers this voter is the *designated dialer*
 * for are in [dialTargets] (the lower-id-dials-higher rule), so no pair is ever double-dialed.
 *
 * Start this AFTER formation, when every [dialTargets] peer is already present — the loops then sit idle
 * until a real drop. Launch on the mesh's own lifecycle scope so it is cancelled with the voter.
 *
 * **Bounded dial ([dialTimeout]).** A redial is fired the instant a peer drops — which routinely
 * coincides with the peer still being *unreachable in a byte-dropping way*: a half-open TCP corpse whose
 * bytes are silently discarded (no FIN/RST), a black-holing firewall, a peer wedged after accepting the
 * TCP connection but before completing the WebSocket upgrade. A raw `dial(peer)` has **no** upper bound
 * on the WebSocket negotiation itself — the client ping only reaps an *established* session, not a
 * negotiation that never reaches `101` — so such a dial can hang **indefinitely**. Because the redial
 * loop is single-flight (it suspends *inside* `dial(peer)`, before `addLink`, before `delay(backoff)`),
 * one hung negotiation wedges the whole loop: the clean redial that would heal the edge once the path
 * recovers is never issued, and the drop becomes permanent. [dialTimeout] bounds every negotiation so a
 * hung dial is abandoned and the backoff loop retries. It is applied with [withTimeoutOrNull], so our own
 * expiry is a plain `null` and cannot be confused with a timeout that `dial` raised itself.
 *
 * **A redial that fails costs one attempt (#3110).** A peer that is still down refuses the dial, so
 * [dial] throwing is ordinary. Any [Exception] from it, or any failure from the `mesh.addLink` after it,
 * goes to [onDialFailure] and the loop backs off and tries again. That includes a `CancellationException`
 * the transport minted, such as its own expired `withTimeout`: only `ensureActive` can tell that from this
 * coroutine being cancelled, which does end the loop. An [Error] from [dial] is a bug, not a dead peer, and
 * it propagates to the scope this was launched on.
 *
 * **A voter that the mesh refuses is not dialled (#4572).** It is in [Mesh.refused] after it stopped reading more than once, and every link to it would be
 * cut. Once it is out of there it is dialled at once, and the back-off begins again: what came before says nothing about it now.
 *
 * **[dial] must be cancellation-clean** — see `assembleVoterMesh`'s `@param dial`. A redial is
 * cancelled on the *ordinary* shutdown path ([VoterMesh.close] begins by cancelling the scope these
 * loops run on), and once `dial` has returned the conn is disposed of either by the `catch` in
 * [redial] (on a throw) or by the mesh's own handshake frame (on a cancel, #2587). What neither can
 * reach is a dial cancelled *as it resumes*: the continuation takes the cancellation instead of the
 * connection, so no handle ever reaches this file.
 *
 * The next step, `mesh.addLink`, greets the far end, and the greeting has a limit of 10 s of its own. So a sever in the
 * middle of it (after `dial` returns `101`) fails that `addLink`, and the loop retries.
 */
internal fun CoroutineScope.superviseVoterReconnection(
    mesh: Mesh,
    dialTargets: Set<PeerId>,
    dial: suspend (PeerId) -> Connection,
    backoff: ExponentialBackoff,
    dialTimeout: Duration,
    onDialFailure: (PeerId, Throwable) -> Unit = { _, _ -> },
): Job = launch {
    for (peer in dialTargets) {
        launch {
            mesh.peers
                .map { peer in it }
                .distinctUntilChanged()
                .collectLatest { present ->
                    if (!present) {
                        var attempt = 0
                        while (true) {
                            // Full jitter's lower bound is ~0ms, so the peer can be back before collectLatest has heard of it.
                            // Wait here until it leaves and do not end the loop. A peer that comes and goes in between looks to
                            // collectLatest as if it had never been back, so nothing would start the loop again.
                            if (peer in mesh.peers.value) {
                                mesh.peers.first { peer !in it }
                                attempt = 0
                            }
                            if (peer in mesh.refused.value) {
                                mesh.refused.first { peer !in it }
                                attempt = 0
                            }
                            redial(mesh, peer, dial, dialTimeout) { onDialFailure(peer, it) }
                            // Cut short if the mesh refuses the voter meanwhile. Then the end of that is what to wait for.
                            withTimeoutOrNull(backoff.delay(attempt++)) { mesh.refused.first { peer in it } }
                        }
                    }
                    // present == true → stay suspended until `peer` leaves again.
                }
        }
    }
}

/** One attempt: dial, then admit. A failure of either goes to [onFailure], and the caller backs off. */
private suspend fun redial(
    mesh: Mesh,
    peer: PeerId,
    dial: suspend (PeerId) -> Connection,
    dialTimeout: Duration,
    onFailure: (Throwable) -> Unit,
) {
    val conn = try {
        withTimeoutOrNull(dialTimeout) { dial(peer) }
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        return onFailure(failure)
    }
    if (conn == null) return onFailure(DialTimeoutException(peer, dialTimeout))
    try {
        // Not a `redialOf`: this loop dials only a voter that the mesh no longer lists.
        val added = mesh.addLink(conn)
        if (added == AddedLink.Itself) onFailure(IllegalStateException("the dial to $peer led back to this voter"))
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        onFailure(failure)
        // Close the dialed conn on a failed admit so a rejected redial does not leak a live WebSocket
        // session: its ping would otherwise keep the orphaned socket alive indefinitely. A close that
        // fails, or mints a cancellation of its own, must not cost the redials that follow (#2286).
        try {
            conn.close()
        } catch (_: Throwable) {
            currentCoroutineContext().ensureActive()
        }
    }
}

/** Raised through [superviseVoterReconnection]'s `onDialFailure` when a redial negotiation exceeds the dial timeout. */
internal class DialTimeoutException(peer: PeerId, timeout: Duration) :
    Exception("redial to $peer did not complete its WebSocket negotiation within $timeout")
