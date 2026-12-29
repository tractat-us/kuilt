package us.tractat.kuilt.nearby

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PumpFailure
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.pumpIn
import kotlin.time.Duration

private val log = KotlinLogging.logger("us.tractat.kuilt.nearby.ConnectStateMachine")

/**
 * Takes one endpoint from request or initiation to a link: the radio's own handshake (initiate, accept, result), and then the greeting that
 * [run] is given. Suspends until the link is there, or throws.
 *
 * ## [handshakeTimeout] bounds ONE connection, not a rendezvous
 * The greeting at its end has 10 s of its own as well, whatever [handshakeTimeout] says.
 *
 * It covers exactly the span this machine drives. On the discoverer side that is from `requestConnection`, on an endpoint it has **already
 * found**. On the advertiser side the clock starts at `ConnectionInitiated`, because that is when there is a connection to bound: waiting
 * for a joiner to turn up is not a handshake, and a clock started at the host's open silently stopped a host listening while it went on
 * advertising (#2811). Endpoint *discovery* happens in [NearbyLoom] before this machine is made and is **not** covered, so this is not a
 * `weaveTimeout` and must not be renamed to one. See [NearbyLoom.DEFAULT_HANDSHAKE_TIMEOUT].
 *
 * Running out of time is a [ConnectionFailedException], not a `TimeoutCancellationException`: [us.tractat.kuilt.core.Loom.weave] may let a
 * cancellation out only for the caller's own cancel, and a minted one would cancel that caller rather than fail it.
 *
 * ## A failed handshake leaves nothing behind
 * Whatever ends it short of a link (a refusal, the clock, a throw from the radio, the caller's own cancel), the endpoint it claimed is
 * disconnected, so nothing stays up with nobody listening to it. That is all a failed attempt costs: whether anyone tries again is the
 * caller's business ([NearbyLoom] does on the advertiser side, and fails the `join` on the discoverer side).
 *
 * One exit has nothing to disconnect: a dial the radio itself turned down. Nothing of this machine's is on that endpoint, and something
 * else's may be, since the radio answers `STATUS_ALREADY_CONNECTED_TO_ENDPOINT` for the link this loom's own host took from that device. A
 * dial that was only cancelled is different, by [radioCallMayStillBeRunning], and is still released.
 *
 * ## Subscribe before trigger
 * All collectors start undispatched, so they have subscribed to the radio's hot flows **before** [run] invokes its trigger. Otherwise
 * `ConnectionInitiated` could come before anybody listened, and the handshake would hang.
 *
 * ## Whose events
 * One [NearbyApi] may serve both roles at once, so events are filtered by endpoint:
 * - with an [endpointId], only that endpoint's (discoverer);
 * - without one, the first [ConnectionInitiated] that [mayClaim] allows claims its endpoint (advertiser).
 *
 * An endpoint id says nothing of who is there. The greeting does.
 *
 * @param connect the seam's connection to an endpoint, asked for as the endpoint is claimed and so before anything can come from it.
 * @param mayClaim whether the advertiser may claim this endpoint. One radio reports incoming joiners and this loom's own dials through the
 *   same callback, with nothing in the event to tell them apart, so only the loom can say which this one is.
 */
internal class ConnectStateMachine(
    private val selfId: PeerId,
    private val api: NearbyApi,
    private val endpointId: String?,
    private val handshakeTimeout: Duration,
    private val connect: (String) -> NearbyConnection,
    private val mayClaim: (String) -> Boolean = { true },
) {

    /**
     * Listen, wait for there to be an endpoint at all, then suspend until [greet] has made a link of it.
     *
     * [trigger] is the role's kickoff: the discoverer calls `requestConnection`, and already knows its endpoint, so its clock starts here.
     * The advertiser passes a no-op, since it is already advertising, and waits **without a bound** until a peer initiates.
     */
    suspend fun run(
        scope: CoroutineScope,
        trigger: suspend () -> Unit,
        greet: suspend (NearbyConnection) -> Unit,
    ) {
        val claimed = CompletableDeferred<NearbyConnection>()
        val connected = CompletableDeferred<NearbyConnection>()
        val handshake = HandshakeState(connect, mayClaim)
        endpointId?.let { claimed.complete(handshake.dial(it)) }
        val jobs = launchListeners(scope, connected, claimed, handshake)
        var isLinked = false
        try {
            val endpoint = claimed.await().endpointId
            withTimeoutOrNull(handshakeTimeout) {
                kickOff(trigger, handshake)
                greet(connected.await())
                // In here, because the clock can run out just as the greeting returns, and the link is the mesh's by then.
                isLinked = true
            }
            if (!isLinked) throw ConnectionFailedException(endpoint, "no handshake within $handshakeTimeout")
        } finally {
            // Joined, because a listener that is past its checks may still be accepting. What it accepts has to be hung up after that, not before.
            withContext(NonCancellable) { jobs.forEach { it.cancelAndJoin() } }
            if (!isLinked) handshake.abandon()?.close()
        }
    }

    private suspend fun kickOff(trigger: suspend () -> Unit, handshake: HandshakeState) {
        try {
            trigger()
        } catch (failure: Throwable) {
            if (!failure.radioCallMayStillBeRunning()) handshake.markDialRefused()
            throw failure
        }
    }

    private fun launchListeners(
        scope: CoroutineScope,
        connected: CompletableDeferred<NearbyConnection>,
        claimed: CompletableDeferred<NearbyConnection>,
        handshake: HandshakeState,
    ): List<Job> {
        fun <T> Flow<T>.listen(name: String, body: suspend (T) -> Unit): Job =
            pumpIn(
                scope = scope,
                onFailure = { failure, cause -> failHandshake(name, failure, cause, connected, claimed, handshake) },
                name = "nearby-handshake-$name[${selfId.value}]",
                start = CoroutineStart.UNDISPATCHED,
                body = body,
            )

        return listOf(
            api.connectionInitiated.listen("initiated") { event ->
                if (connected.isCompleted) return@listen
                val connection = handshake.claim(event.endpointId) ?: return@listen
                claimed.complete(connection) // before the accept, so the clock covers it
                api.acceptConnection(event.endpointId)
            },
            api.connectionResult.listen("result") { event ->
                val connection = handshake.connectionTo(event.endpointId) ?: return@listen
                if (event.success) {
                    connected.complete(connection)
                } else {
                    connected.completeExceptionally(ConnectionFailedException(event.endpointId, event.reason))
                }
            },
            // The seam reads these. Here they only fail the handshake if their stream does, since the greeting would wait for them in vain (#3072).
            api.payloadReceived.listen("payload") {},
            // The peer has gone, so there is nothing left for the clock to wait for (#3072). Once connected, the greeting hears it.
            api.endpointDisconnected.listen("disconnected") { event ->
                handshake.connectionTo(event.endpointId) ?: return@listen
                connected.completeExceptionally(
                    ConnectionFailedException(event.endpointId, "it disconnected during the handshake"),
                )
            },
        )
    }

    /**
     * A listener failed, which fails this handshake. An item failure (the radio threw on one call, possibly a cancellation it minted)
     * becomes a [ConnectionFailedException] and costs one attempt. A failed *stream* is [NearbyEventStreamLostException], since no later
     * attempt could see anything either, and it also wakes an advertiser that has not claimed anybody yet.
     */
    private fun failHandshake(
        listener: String,
        failure: PumpFailure,
        cause: Throwable,
        connected: CompletableDeferred<NearbyConnection>,
        claimed: CompletableDeferred<NearbyConnection>,
        handshake: HandshakeState,
    ): PumpVerdict {
        log.warn(cause) { "nearby.handshake.listener-failed listener=$listener kind=$failure" }
        when (failure) {
            PumpFailure.ITEM ->
                connected.completeExceptionally(ConnectionFailedException(handshake.endpointOrUnclaimed(), "$listener failed: $cause", cause))
            PumpFailure.UPSTREAM -> {
                val lost = NearbyEventStreamLostException(listener, cause)
                claimed.completeExceptionally(lost)
                connected.completeExceptionally(lost)
            }
        }
        return PumpVerdict.STOP
    }

    /**
     * Whose handshake this is. Three listeners use it, each on whatever thread its flow resumes on, so every field is guarded by [lock].
     * Nothing under the lock suspends.
     */
    private class HandshakeState(
        private val connect: (String) -> NearbyConnection,
        private val mayClaim: (String) -> Boolean,
    ) {
        private val lock = reentrantLock()
        private var connection: NearbyConnection? = null

        /** Cancelling a listener does not stop one already past its checks, and it must not claim an endpoint that nobody will release. */
        private var isAbandoned: Boolean = false

        /** The radio turned the dial down, so the endpoint is not this handshake's to disconnect. */
        private var isDialRefused: Boolean = false

        fun markDialRefused() {
            lock.withLock { isDialRefused = true }
        }

        fun endpointOrUnclaimed(): String = lock.withLock { connection?.endpointId ?: "unclaimed" }

        fun connectionTo(endpoint: String): NearbyConnection? = lock.withLock { connection?.takeIf { it.endpointId == endpoint } }

        fun dial(endpoint: String): NearbyConnection = lock.withLock { connect(endpoint).also { connection = it } }

        /** The connection to [candidate], if it is this handshake's, or becomes so now. */
        fun claim(candidate: String): NearbyConnection? =
            lock.withLock {
                when {
                    isAbandoned -> null
                    connection != null -> connection?.takeIf { it.endpointId == candidate }
                    mayClaim(candidate) -> dial(candidate)
                    else -> null
                }
            }

        /** End this handshake. Returns the connection that the caller has to close, if there is one. */
        fun abandon(): NearbyConnection? =
            lock.withLock {
                isAbandoned = true
                connection.takeUnless { isDialRefused }
            }
    }
}

/**
 * Whether a [NearbyApi] call that threw this may still be running on the radio, and so may yet take
 * effect. A failure means the radio answered no. A cancellation means nobody heard an answer, which is
 * what the Play services binding does when cancelled: it stops awaiting a Task, and the Task carries on.
 */
internal fun Throwable.radioCallMayStillBeRunning(): Boolean = this is CancellationException

/** Thrown when Nearby reports a connection failure, or a handshake does not finish in time. */
public class ConnectionFailedException(
    endpointId: String,
    reason: String?,
    cause: Throwable? = null,
) : Exception("Connection to $endpointId failed: $reason", cause)

/**
 * One of [NearbyApi]'s event streams has itself failed, so nothing further can be heard on it: no
 * handshake can complete on this radio, and trying again would only fail the same way, at once.
 */
internal class NearbyEventStreamLostException(
    listener: String,
    cause: Throwable,
) : Exception("the Nearby $listener event stream failed: $cause", cause)
