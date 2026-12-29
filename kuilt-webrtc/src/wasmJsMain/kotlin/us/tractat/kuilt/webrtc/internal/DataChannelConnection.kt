package us.tractat.kuilt.webrtc.internal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.LossSignalled
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.webrtc.IceConnectionState
import us.tractat.kuilt.webrtc.toAvailability

/**
 * An open data channel as a [Connection]. Everything above it, from the greeting on, is kuilt's shared link layer.
 *
 * Make one only once the channel is open. Before that the browser has not settled the largest message.
 */
internal class DataChannelConnection(private val facade: RtcPeerConnectionFacade) : Connection, LossSignalled {
    override val traits: LinkTraits = LinkTraits(
        sends = facade.maxMessageBytes?.let { FrameLimit.AtMost(it) }
            ?: FrameLimit.Unknown("this browser does not say what the largest message is"),
        receives = FrameLimit.Unknown("the browser tells the far end what it takes in, and does not tell the page"),
        // A data channel always runs over DTLS.
        encrypted = Claim.Yes,
        flush = Flush.No(FLUSH_GAP),
        path = Path.Watched.over(facade.iceConnectionState) { it.toAvailability() },
        native = emptySet(),
    )

    override val incoming: Flow<ByteArray> = facade.incomingBytes

    /**
     * Returns as soon as the browser has the frame, which it then keeps in a buffer of its own. So this never waits
     * for the far end, and only the far end's reports hold a sender back.
     */
    override suspend fun send(frame: ByteArray) {
        try {
            facade.sendBytes(frame)
        } catch (failure: Throwable) {
            // The browser's own error is a `JsException`, which is no `Exception`. A caller's `catch` would miss it.
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("the data channel did not take a frame of ${frame.size} bytes", failure)
        }
    }

    /**
     * The far end sent more than this end keeps, or ICE gave up. After `disconnected` ICE may recover, and the link
     * waits. After `failed` only a restart would help, which kuilt does not do, and the browser leaves the data channel
     * open.
     */
    override suspend fun awaitLoss(): Throwable = merge<Throwable>(
        flow { emit(facade.awaitInboundOverrun()) },
        facade.iceConnectionState
            .filter { it == IceConnectionState.Failed || it == IceConnectionState.Closed }
            .map { IllegalStateException("the path to the far end is gone: ICE is $it") },
    ).first()

    /** Waits for nothing and drains nothing. What the browser still holds may be lost. */
    override suspend fun close() {
        try {
            facade.close()
        } catch (failure: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("the peer connection did not close", failure)
        }
    }

    /** The same as [close]: that neither flushes, nor blocks, nor waits for the far end. */
    override suspend fun abort(): Unit = close()
}

/**
 * Why the browser cannot answer a flush, so that the far end's reports have to. `bufferedAmount` counts what the browser has yet to put on the network. What it
 * has sent and the far end has not acknowledged is in no count, and closing the peer connection stops the resending.
 */
internal const val FLUSH_GAP: String =
    "a browser says how much it has not sent yet, and not whether what it sent has arrived, and a close stops the resending"
