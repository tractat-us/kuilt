package us.tractat.kuilt.test.fabric

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.handshaking
import us.tractat.kuilt.core.fabric.identified
import kotlin.coroutines.ContinuationInterceptor
import us.tractat.kuilt.test.testCapability

/**
 * Two Connections whose sends cross to each other's `incoming`. In-memory, no network.
 *
 * Each direction is a bounded [Spool] (default [DeliveryPolicy.Reliable]); there is no
 * `Channel.UNLIMITED` path. `Spool<ByteArray>` because a [Connection] carries raw byte frames,
 * a layer below the Swatch/Seam abstraction.
 *
 * @param maxFrameBytes what each end reports as the most its link [sends][us.tractat.kuilt.core.fabric.LinkTraits.sends] and
 *   [receives][us.tractat.kuilt.core.fabric.LinkTraits.receives] — the frame ceiling a length-prefixed transport would have. Defaults to `null` (this in-memory pair has no ceiling of
 *   its own); pass a value to drive the payload-budget arithmetic the seams above derive from it.
 *   **Reported, not enforced by default** — an oversize frame still crosses, so a test can assert on
 *   the budget without also having to fake a rejection. Pass [enforcesFrameCeiling] when the
 *   rejection is the thing under test.
 * @param enforcesFrameCeiling make [Connection.send] actually *refuse* a frame over [maxFrameBytes],
 *   the way a length-prefixed transport does (`:kuilt-stream`'s `framed()` throws
 *   `FrameTooLargeException`). Off by default so existing budget-arithmetic tests are unaffected.
 *
 *   A test that asserts a seam **pre-checks** a payload needs this: without it the fake carries the
 *   oversize frame happily, so the seam's own pre-check is the only thing that could refuse it and
 *   the test passes whether or not the fabric error it exists to prevent would have fired. With it,
 *   the test is red before the pre-check exists — and stays honest about *which* layer refused
 *   (a seam that pre-checks raises [us.tractat.kuilt.core.PayloadTooLarge]; one that does not lets
 *   this fake's error through, into whatever the seam does with a failed `send`).
 */
public fun connectionPair(
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    maxFrameBytes: Int? = null,
    enforcesFrameCeiling: Boolean = false,
): Pair<Connection, Connection> {
    val aToB = Spool<ByteArray>(policy)
    val bToA = Spool<ByteArray>(policy)
    val ceiling = maxFrameBytes.takeIf { enforcesFrameCeiling }
    return ChannelConnection(out = aToB, inn = bToA, maxFrameBytes = maxFrameBytes, enforced = ceiling) to
        ChannelConnection(out = bToA, inn = aToB, maxFrameBytes = maxFrameBytes, enforced = ceiling)
}

private class ChannelConnection(
    private val out: Spool<ByteArray>,
    private val inn: Spool<ByteArray>,
    maxFrameBytes: Int?,
    private val enforced: Int?,
) : Connection {
    private val closed = atomic(false)

    override val traits: LinkTraits = testLinkTraits(
        sends = frameLimit(maxFrameBytes),
        receives = frameLimit(maxFrameBytes),
        // `send` returns only once the frame is in the peer's spool, so there is nothing to wait for. A
        // closed end drops what it is given and returns normally, so it cannot claim the same.
        flush = Flush.Confirms {
            if (closed.value) FlushOutcome.Failed(IllegalStateException("this end of the pair is closed")) else FlushOutcome.Drained
        },
    )

    override suspend fun send(frame: ByteArray) {
        // Stand in for a real framed transport's FrameTooLargeException. The type does not matter to
        // the seams above — every one of them treats any `conn.send` failure identically — only that
        // the refusal happens at the wire, after the seam has already accepted the call.
        enforced?.let {
            if (frame.size > it) error("frame of ${frame.size} B exceeds the $it B frame ceiling")
        }
        // The frame can stay unread after this returns, so queue the bytes as they are now.
        out.deliver(frame.copyOf())
    }
    override val incoming: Flow<ByteArray> = inn.incoming

    override suspend fun close() {
        closed.value = true
        out.close()
    }

    override suspend fun abort(): Unit = close()
}

/**
 * A host/joiner Loom pair wired by one in-memory [connectionPair]: host weaves an
 * `identified` seam over one end, joiner over the other. For driving
 * `SeamConformanceSuite` against the LinkSeam primitive.
 */
public fun identifiedLoomPair(): Pair<Loom, Loom> = identifiedLoomPair(connectionPair())

/**
 * [identifiedLoomPair] over a **caller-supplied** [link], so the caller keeps both ends.
 *
 * The reason to hold them is `SeamConformanceSuite.injectMidSessionDeath`: dropping the transport
 * out from under a live session needs a handle on the transport, and the no-arg overload mints its
 * [connectionPair] internally and throws both ends away. Closing a [Connection] here closes only
 * that end's outbound spool, which is the *peer's* inbound — so a harness proving the symmetric
 * both-ends-die contract must close **both**, as `PeerMeshConformanceTest` does.
 *
 * @param link `.first` becomes the host's end, `.second` the joiner's.
 */
public fun identifiedLoomPair(link: Pair<Connection, Connection>): Pair<Loom, Loom> {
    val (hostConnection, joinerConnection) = link
    val hostId = CompletableDeferred<PeerId>()
    val joinerId = CompletableDeferred<PeerId>()
    val host = ConnectionLoom(PeerId("host"), own = hostId, remoteDefault = PeerId("joiner"), remote = joinerId, hostConnection)
    val joiner = ConnectionLoom(PeerId("joiner"), own = joinerId, remoteDefault = PeerId("host"), remote = hostId, joinerConnection)
    return host to joiner
}

/**
 * One end of an [identifiedLoomPair]. `identified` takes both ids out of band, and the out-of-band
 * channel here is the pair itself: each end publishes the id it weaves as, its [defaultId] or the
 * rendezvous's chosen one.
 *
 * A weave that chooses no id never waits: it reads the counterpart's id if the counterpart has
 * already woven, and [remoteDefault] otherwise, so a caller may weave the two ends one after the
 * other, as it always could. A weave that chooses an id waits for its counterpart's weave, since
 * only then does the counterpart know which id to expect, so the two ends must then be woven
 * concurrently, as the conformance suite does. One case this cannot see: an end that chooses no id,
 * woven before a counterpart that does choose one, has already agreed [remoteDefault].
 *
 * One weave per end: the pair is one link, and the ids it agrees are that link's.
 */
@OptIn(ExperimentalCoroutinesApi::class) // getCompleted, read only once the deferred is complete
private class ConnectionLoom(
    private val defaultId: PeerId,
    private val own: CompletableDeferred<PeerId>,
    private val remoteDefault: PeerId,
    private val remote: CompletableDeferred<PeerId>,
    private val conn: Connection,
) : Loom {
    /** Established by construction — the [Connection] is already live (#1746). */
    override fun capability(): TransportCapability =
        testCapability(availability = FabricAvailability.Available)

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val chosen = rendezvous.selfId
        val self = chosen ?: defaultId
        check(own.complete(self) || own.getCompleted() == self) {
            "an identifiedLoomPair end weaves once; it already agreed ${own.getCompleted().value}"
        }
        val remoteId = when {
            chosen != null -> remote.await()
            remote.isCompleted -> remote.getCompleted()
            else -> remoteDefault
        }
        return identified(conn, self, remoteId, requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) {
            "weave/handshake: no dispatcher (ContinuationInterceptor) in coroutine context"
        })
    }
}

/**
 * A host/joiner Loom pair wired by one in-memory [connectionPair]: each end weaves a
 * [handshaking] seam, exchanging [Hello] preambles so each side discovers the
 * other's [PeerId]. For driving [us.tractat.kuilt.conformance.SeamConformanceSuite]
 * against the handshaking seam.
 *
 * **Concurrency requirement:** the suite weaves host and joiner concurrently via
 * `async`, so both [handshaking] calls run in parallel and their preambles cross.
 * Serial weaving would deadlock (each side suspends waiting for the peer's Hello).
 */
public fun handshakingLoomPair(): Pair<Loom, Loom> = handshakingLoomPair(connectionPair())

/**
 * [handshakingLoomPair] over a **caller-supplied** [link], so the caller keeps both ends — the
 * handshaking twin of [identifiedLoomPair], and for the same reason (see its KDoc).
 *
 * @param link `.first` becomes the host's end, `.second` the joiner's.
 */
public fun handshakingLoomPair(link: Pair<Connection, Connection>): Pair<Loom, Loom> {
    val (hostConnection, joinerConnection) = link
    return HandshakeLoom(PeerId("host"), hostConnection) to HandshakeLoom(PeerId("joiner"), joinerConnection)
}

private class HandshakeLoom(private val self: PeerId, private val conn: Connection) : Loom {
    /** Established by construction — the [Connection] is already live (#1746). */
    override fun capability(): TransportCapability =
        testCapability(availability = FabricAvailability.Available)

    override suspend fun weave(rendezvous: Rendezvous): Seam =
        handshaking(conn, rendezvous.selfId ?: self, requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) {
            "weave/handshake: no dispatcher (ContinuationInterceptor) in coroutine context"
        })
}
