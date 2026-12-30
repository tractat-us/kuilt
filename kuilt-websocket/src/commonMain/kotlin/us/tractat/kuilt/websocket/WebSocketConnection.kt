package us.tractat.kuilt.websocket

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.websocket.ClientWebSocketSession
import io.ktor.http.URLProtocol
import io.ktor.http.isSecure
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.io.IOException
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.core.flushWithin
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import io.ktor.websocket.Frame as KtorFrame

/**
 * Adapts any Ktor [DefaultWebSocketSession] into a kuilt [Connection] — byte-transparent
 * binary framing, single-collection [incoming], idempotent [close].
 *
 * Works for both the client path
 * ([io.ktor.client.plugins.websocket.DefaultClientWebSocketSession]) and the server
 * path ([io.ktor.server.websocket.DefaultWebSocketServerSession]) — both extend
 * [DefaultWebSocketSession].
 *
 * **Primary use — in-process client spoke for [testApplication] tests.** Open a
 * client WebSocket session and wrap it into a kuilt [Connection] to build a spoke
 * that handshakes against a [KtorConnectionSource]-mounted hub route:
 *
 * ```kotlin
 * testApplication {
 *     val source = KtorConnectionSource(application, "/hub")
 *     val client = createClient { install(WebSockets) }
 *     client.webSocket("/hub") {
 *         val clientSeam = peerMesh(selfId, listOf(WebSocketConnection(this)), dispatcher)
 *         // clientSeam.peers now contains the hub's PeerId
 *     }
 * }
 * ```
 *
 * **Wire format:** byte-transparent. Each binary WebSocket frame's payload is the
 * whole message, delivered verbatim; no framing prefix, no in-band handshake. A
 * non-binary application frame is a protocol error and completes [incoming]
 * exceptionally, which tears the seam down.
 *
 * **incoming:** the session's binary frames, mapped to [ByteArray]. Single-collection
 * (the seam collects it exactly once). Close/EOF/error end the channel, completing the
 * flow so the seam transitions to `Torn`.
 *
 * **send:** a session that has closed throws [IOException] with the session's own exception as its
 * cause. Ktor reports a closed session as a [CancellationException]: Netty and CIO sessions cancel
 * their outgoing queue when the socket closes, and an OkHttp session closes its queue with one. A
 * caller nobody cancelled must not hear that as a cancellation (see [Connection.send]), so this tells
 * the two apart by asking whether the caller's own job is cancelled.
 * It waits only for room in the session's own queue. That has no limit unless the app gives Ktor one, so a peer that has stopped reading holds
 * up no send, and only kuilt's pacing finds it.
 *
 * **close:** closes the underlying session. Idempotent — Ktor's
 * [io.ktor.websocket.close] is a no-op once the session is already closing.
 *
 * **abort:** cancels the session. A close frame would wait its turn behind everything queued for the peer.
 *
 * **flush:** the answer depends on the Ktor engine under the session.
 *
 * - A server session, and a client session on the CIO, Darwin or browser engine, answers
 *   [FlushOutcome.Drained]. That rests on queue order and nothing else: a [close] goes down the session's
 *   own queue behind the frames ahead of it. `session.flush` skips that queue, so a frame can still be
 *   in it when this answers. Closing the `HttpClient`, cancelling the session or exiting the process
 *   instead of closing this connection can still lose such a frame (read from Ktor's source, not run).
 * - **OkHttp answers [FlushOutcome.Unsupported].** Its session ignores what `WebSocket.send` returns, so
 *   a frame past OkHttp's 16 MiB send queue is dropped with no error, and its `flush` is empty. Measured:
 *   3,000 frames of 16 KiB lost frames 3 runs of 3, with every flush saying `Drained`.
 * - **Any other engine answers [FlushOutcome.Unsupported] too**, since nobody has read what a returning
 *   send means on it.
 *
 * The first answers [FlushOutcome.Failed] once this connection has closed, or the session says it has.
 *
 * **[LinkTraits.receives]** is the session's own `maxFrameSize`, as it was when this was made. It bounds what Ktor
 * reads here, and the far end is never told. Ktor sets none by default.
 */
public class WebSocketConnection(
    private val session: DefaultWebSocketSession,
) : Connection {
    // Set by `close` rather than read off the session: an OkHttp session's queue stays open until the
    // far end answers the close, so `isClosedForSend` alone would call a closed link healthy.
    @Volatile
    private var closedHere = false

    private val closed: Boolean get() = closedHere || session.outgoing.isClosedForSend

    override val traits: LinkTraits = LinkTraits(
        sends = FrameLimit.Unknown("a WebSocket end is never told how large a frame the other one reads"),
        receives = session.maxFrameSize.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.let { FrameLimit.AtMost(it.toInt()) }
            ?: FrameLimit.Unknown("the session sets no limit"),
        encrypted = session.encrypted(),
        flush = if (session.canConfirmADrain()) {
            Flush.Confirms(::drain)
        } else {
            Flush.No("this session's engine can drop a queued frame without a word, or nobody has read what it does")
        },
        path = Path.No("a WebSocket session is not told when the network under it goes"),
        native = emptySet(),
    )

    override suspend fun send(frame: ByteArray) {
        // An OkHttp session goes on taking frames after it is cancelled.
        if (closedHere) throw IOException("the WebSocket session is closed")
        try {
            session.send(KtorFrame.Binary(fin = true, data = frame))
        } catch (closed: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("the WebSocket session is closed", closed)
        }
    }

    private suspend fun drain(timeout: Duration): FlushOutcome = flushWithin(timeout) {
        try {
            session.flush()
        } catch (cause: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("the WebSocket session is closed", cause)
        }
        // `flush` also returns normally on a session that has closed, having written nothing.
        if (closed) FlushOutcome.Failed(IOException("the WebSocket session is closed")) else FlushOutcome.Drained
    }

    override val incoming: Flow<ByteArray> = flow {
        while (true) {
            val received = session.incoming.receiveCatching()
            if (received.isClosed) {
                // Our own [abort] cancels the session, which is the end of the link and not a cancellation of the reader.
                val cause = received.exceptionOrNull().takeUnless { it is CancellationException && closedHere }
                cause?.let { throw it }
                break
            }
            when (val frame = received.getOrThrow()) {
                is KtorFrame.Binary -> emit(frame.readBytes())
                else -> throw IllegalArgumentException("unexpected non-binary frame: ${frame::class.simpleName}")
            }
        }
    }

    override suspend fun close() {
        closedHere = true
        session.close()
    }

    override suspend fun abort() {
        closedHere = true
        session.cancel()
    }
}

/**
 * The Ktor client engines whose WebSocket session can back [FlushOutcome.Drained], by class name.
 *
 * - `CIOEngine`: run, against Netty and CIO servers, by the burst in `SeamConformanceSuite`.
 * - `DarwinClientEngine`: read, not run. Its writer awaits each send's completion, and a close frame
 *   takes its turn in the same queue.
 * - `JsClientEngine`: read, not run. A close frame takes its turn in the same queue, and the browser's
 *   `WebSocket.close` sends what it has buffered first.
 *
 * **To let OkHttp answer `Drained` after all, add `OkHttpEngine` here.** That is the whole reversal, and
 * the test pinning the current answer is `flushOnALiveSessionAnswersWhatItsEngineCanConfirm`.
 *
 * Names rather than types because the module has no dependency on most of these engines, and an engine a
 * consumer does not have on its classpath cannot be type-checked against. A name fails the safe way: an
 * engine this list does not recognise, a Ktor rename, or a shrinker renaming the class all give
 * [FlushOutcome.Unsupported], never a claim nobody checked. The cost is that an obfuscated release build
 * can answer `Unsupported` where its debug build answered `Drained`.
 */
private val ENGINES_THAT_CONFIRM_A_DRAIN = setOf("CIOEngine", "DarwinClientEngine", "JsClientEngine")

/** Whether [ENGINES_THAT_CONFIRM_A_DRAIN] names this engine. */
internal fun HttpClientEngine.canConfirmADrain(): Boolean = this::class.simpleName in ENGINES_THAT_CONFIRM_A_DRAIN

private fun DefaultWebSocketSession.encrypted(): Claim =
    encryptedWhenDialledAs((this as? ClientWebSocketSession)?.call?.request?.url?.protocol)

/**
 * What the address says about encryption, where `null` is a server's end. Only the client chose the address: a
 * server cannot see what a proxy in front of it did.
 */
internal fun encryptedWhenDialledAs(protocol: URLProtocol?): Claim = when {
    protocol == null -> Claim.No("a server's end cannot tell whether the client's way here was encrypted")
    protocol.isSecure() -> Claim.Yes
    else -> Claim.No("dialled as ${protocol.name}, which encrypts nothing")
}

// A session that came from no client is a server's: real Netty and CIO servers are what the burst runs on.
private fun DefaultWebSocketSession.canConfirmADrain(): Boolean =
    (this as? ClientWebSocketSession)?.call?.client?.engine?.canConfirmADrain() ?: true
