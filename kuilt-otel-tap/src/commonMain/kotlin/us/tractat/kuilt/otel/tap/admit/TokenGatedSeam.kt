package us.tractat.kuilt.otel.tap.admit

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.describeForLog
import us.tractat.kuilt.core.runCatchingCancellable
import kotlin.random.Random
import kotlin.time.Clock
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamTorn

private val logger = KotlinLogging.logger("us.tractat.kuilt.otel.tap.admit.TokenGatedSeam")

/** The gate's side of the admission handshake. */
internal sealed interface GateRole {
    /**
     * Offering side: challenge every joiner with a nonce and admit only those whose
     * [TapAdmitMessage.Proof] matches `HMAC(token.code, nonce)` while [token] is valid.
     */
    class Verifier(val token: LogTapJoinToken, val clock: Clock, val random: Random) : GateRole

    /** Pulling side: answer a [TapAdmitMessage.Challenge] with `HMAC(code, nonce)`. */
    class Prover(val code: String) : GateRole
}

/**
 * A [Seam] decorator that runs the tap's token-gated admission handshake, so an
 * unauthorized peer never reaches the replicator riding above it.
 *
 * On the **verifier** (offering) side, an unverified peer is invisible in both
 * directions: it is absent from [peers], its frames never reach [incoming], and
 * [broadcast]/[sendTo] never deliver to it — so the replicator can neither be seen by
 * nor leak log state to a peer that has not proven the join code. Admission frames the
 * gate itself sends use the inner seam directly, bypassing that filter. On the
 * **prover** (pulling) side the gate is transparent apart from answering challenges and
 * stripping admit frames from what the replicator sees. A prover binds to the first host
 * it answers and ignores challenges from any other sender — so, in the role-inverted
 * topology where the prover hosts the session, a stray joiner that loses that race cannot
 * farm `HMAC(code, nonce)` tags for an offline crack. A joiner that *wins* it still gets one
 * tag over a nonce it chose, which is precomputable and so not bounded by the token TTL;
 * closing that needs prover-contributed freshness in the `Proof` frame (#1865).
 *
 * Scope-owning: two collectors (of `inner.incoming` and of `inner.peers`) run in [scope];
 * cancel it to stop the gate. State is guarded by a [reentrantLock] with every suspending
 * inner-seam send performed outside the lock, so the gate is correct under a multi-threaded
 * dispatcher.
 */
internal class TokenGatedSeam(
    private val inner: Seam,
    private val role: GateRole,
    scope: CoroutineScope,
) : Seam by inner {

    private val lock = reentrantLock()

    // Verifier-only: peers we have challenged and are awaiting a proof from → the nonce we sent.
    private val pendingNonces = mutableMapOf<PeerId, ByteString>()

    // Verifier-only: peers that have proven the code. Always includes selfId (peers invariant).
    private val verified = MutableStateFlow(Roster(inner.selfId))

    // Prover-only: the peer we bound to on the first challenge we answered. We answer only
    // challenges from this sender thereafter — in the role-inverted topology the prover hosts
    // the session, so any joiner could otherwise send a Challenge purely to harvest
    // HMAC(code, nonce) for an offline crack of the code. Cleared when the bound host departs
    // so a legitimate reconnect (the token is reusable) can re-bind. See LogTapJoinToken.
    private var boundHost: PeerId? = null

    // Replication frames surfaced to the replicator. A spool, not a shared flow: the gate reads the
    // link before the replicator collects, and a frame that arrives in between must wait for it.
    // When full it suspends the relay collector, which backs up into the inner seam's own inbox.
    private val relayed = Spool<Swatch>(DeliveryPolicy.Reliable)

    override val peers: StateFlow<Set<PeerId>>
        get() = when (role) {
            is GateRole.Verifier -> verified.asStateFlow()
            is GateRole.Prover -> inner.peers
        }

    /** A peer that has not proved itself is not here, so nothing is said of it. */
    override fun arrivedFrom(peer: PeerId): Long? = if (peer in peers.value) inner.arrivedFrom(peer) else null

    override val incoming: Flow<Swatch> get() = relayed.incoming

    init {
        when (role) {
            is GateRole.Verifier -> scope.launch {
                var known = setOf(inner.selfId)
                inner.peers.collect { current ->
                    // Drop admission state for peers that disconnected, so a same-PeerId
                    // reconnect must re-prove and pendingNonces cannot grow without bound.
                    val departed = known - current
                    if (departed.isNotEmpty()) prune(departed)
                    for (peer in current) if (peer != inner.selfId) maybeChallenge(peer)
                    known = current
                }
            }
            is GateRole.Prover -> scope.launch {
                var known = setOf(inner.selfId)
                inner.peers.collect { current ->
                    // Release the challenge binding when the bound host departs, so a
                    // legitimate reconnect can re-bind rather than being locked out.
                    val departed = known - current
                    if (departed.isNotEmpty()) lock.withLock { if (boundHost in departed) boundHost = null }
                    known = current
                }
            }
        }
        // Sole collector of inner.incoming (single-collection contract): handle admit frames,
        // relay only surfaced peers' replication frames onward. Closing the spool when it ends is
        // what completes [incoming] on a torn link; on completion, so a cancelled scope closes it too.
        scope.launch { inner.incoming.collect { handleFrame(it) } }
            .invokeOnCompletion { relayed.close() }
    }

    private fun prune(departed: Set<PeerId>) {
        lock.withLock {
            for (peer in departed) pendingNonces.remove(peer)
            if (verified.value.any { it in departed }) verified.value = Roster(inner.selfId, verified.value.others - departed)
        }
    }

    override suspend fun broadcast(payload: ByteArray) {
        refuseIfTorn()
        when (role) {
            is GateRole.Prover -> inner.broadcast(payload)
            // Fan out only to verified peers — never a plain inner.broadcast, which would
            // reach an unverified peer.
            is GateRole.Verifier -> {
                val targets = lock.withLock { verified.value - inner.selfId }
                for (peer in targets) runCatchingCancellable { inner.sendTo(peer, payload) }
                    .onFailure { logger.debug { "gated broadcast to $peer failed: ${it.message}" } }
            }
        }
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        refuseIfTorn()
        // Ahead of the admission gate: `selfId` is never in `verified`, so the Verifier arm would
        // classify a self-send as an unadmitted peer and DROP it with a debug line — the refusal
        // the Seam contract owes the caller (#2428) never reaching the inner seam that carries it.
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        when (role) {
            is GateRole.Prover -> inner.sendTo(peer, payload)
            is GateRole.Verifier -> {
                val allowed = lock.withLock { peer in verified.value }
                if (allowed) inner.sendTo(peer, payload)
                else logger.debug { "gated sendTo dropped: $peer is not admitted" }
            }
        }
    }

    /** Here, since the verifier has nobody admitted once [inner] is torn, and would drop the frame without a word. */
    private fun refuseIfTorn() {
        if (inner.state.value is SeamState.Torn) throw SeamTorn("the seam under the gate for $selfId is torn")
    }

    private suspend fun maybeChallenge(peer: PeerId) {
        val verifier = role as GateRole.Verifier
        val nonce = lock.withLock {
            if (peer in pendingNonces || peer in verified.value) return
            ByteString(verifier.random.nextBytes(TapAdmitMessage.Challenge.NONCE_BYTES))
                .also { pendingNonces[peer] = it }
        }
        runCatchingCancellable { inner.sendTo(peer, TapAdmitMessage.encode(TapAdmitMessage.Challenge(nonce))) }
            .onFailure { logger.debug { "challenge send to $peer failed: ${it.message}" } }
    }

    private suspend fun handleFrame(swatch: Swatch) {
        val sender = swatch.sender ?: return
        val bytes = swatch.toByteArray()
        val admit = TapAdmitMessage.decode(bytes)
        if (admit == null && TapAdmitMessage.isAdmitFrame(bytes)) {
            // Carries the admit prefix but did not decode: a malformed admit frame — a
            // wrong-width Challenge nonce is one (#1820). Drop it rather than falling through to
            // the relay, which would hand the replicator a frame that is not replication.
            logger.debug { "dropping malformed admit frame from $sender" }
            return
        }
        when (admit) {
            null -> {
                // Replication frame — relay only if the sender is surfaced.
                val surfaced = when (role) {
                    is GateRole.Verifier -> lock.withLock { sender in verified.value }
                    is GateRole.Prover -> true
                }
                if (surfaced) relayed.deliver(swatch)
            }
            is TapAdmitMessage.Challenge -> if (role is GateRole.Prover) respondToChallenge(sender, admit)
            is TapAdmitMessage.Proof -> if (role is GateRole.Verifier) verify(sender, admit)
            is TapAdmitMessage.Reject -> logger.debug { "admission refused by $sender: ${admit.reason.describeForLog()}" }
        }
    }

    private suspend fun respondToChallenge(host: PeerId, challenge: TapAdmitMessage.Challenge) {
        val prover = role as GateRole.Prover
        // Bind to the first host we answer and refuse challenges from any other sender: this
        // narrows the offline-harvest surface in the role-inverted topology where the prover
        // hosts the session and a stray joiner could otherwise farm HMAC(code, nonce) tags.
        val bound = lock.withLock {
            when (boundHost) {
                null -> { boundHost = host; true }
                host -> true
                else -> false
            }
        }
        if (!bound) {
            logger.debug { "ignoring challenge from unexpected sender $host (bound to another host)" }
            return
        }
        val tag = ByteString(hmacSha256(prover.code.encodeToByteArray(), challenge.nonce.toByteArray()))
        runCatchingCancellable { inner.sendTo(host, TapAdmitMessage.encode(TapAdmitMessage.Proof(tag))) }
            .onFailure { logger.debug { "proof send to $host failed: ${it.message}" } }
    }

    private suspend fun verify(peer: PeerId, proof: TapAdmitMessage.Proof) {
        val verifier = role as GateRole.Verifier
        val admitted = lock.withLock {
            val nonce = pendingNonces[peer] ?: return
            val expected = hmacSha256(verifier.token.code.encodeToByteArray(), nonce.toByteArray())
            // Constant-time compare AND validity check — both under the same decision.
            val ok = constantTimeEquals(expected, proof.tag.toByteArray()) && verifier.token.isValid(verifier.clock.now())
            // Consume the nonce whichever way it went: on success the peer is admitted; on a
            // reject the entry is cleared so it cannot linger or be reused, and a retry needs a
            // fresh challenge.
            pendingNonces.remove(peer)
            if (ok) verified.value = Roster(inner.selfId, verified.value.others + peer)
            ok
        }
        if (admitted) {
            logger.debug { "admitted $peer to the log tap" }
        } else {
            runCatchingCancellable {
                inner.sendTo(peer, TapAdmitMessage.encode(TapAdmitMessage.Reject("invalid or expired join code")))
            }.onFailure { logger.debug { "reject send to $peer failed: ${it.message}" } }
        }
    }
}

/** Wrap [this] with the token gate for the given [role]; the gate's collectors run in [scope]. */
internal fun Seam.tokenGated(role: GateRole, scope: CoroutineScope): Seam = TokenGatedSeam(this, role, scope)
