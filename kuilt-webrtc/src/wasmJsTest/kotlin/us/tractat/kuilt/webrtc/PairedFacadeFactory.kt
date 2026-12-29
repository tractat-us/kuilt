package us.tractat.kuilt.webrtc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import us.tractat.kuilt.webrtc.internal.ArrivedMessages
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacadeFactory
import us.tractat.kuilt.webrtc.internal.SdpType

/**
 * Paired in-memory facades. Frames sent on one end appear on the other.
 * Offer / answer / ICE round-trip is faked (the SDP and ICE strings are
 * never parsed; whatever the local description "is" is what gets handed
 * to the remote).
 *
 * Wire up via [PairedFacadeFactory] which returns two factories whose
 * created facades are connected to each other.
 *
 * It behaves as a browser does where a link can tell: a send never waits, a send on a closed channel or of a message
 * over `maxMessageBytes` throws, and a close at either end closes both.
 */
internal class PairedFacadeFactory private constructor(
    private val side: Side,
    private val wire: Wire,
    private val maxMessageBytes: Int?,
    private val dataChannelOpen: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>,
) : RtcPeerConnectionFacadeFactory {
    /** The data channel. Each side has what has arrived for it. */
    class Wire {
        val left = ArrivedMessages()
        val right = ArrivedMessages()
        var open = true
            private set

        /** Close the channel under both sides. Returns how many heard of it now. */
        fun close(): Int {
            open = false
            return listOf(left, right).count { it.end() }
        }
    }

    private enum class Side { Left, Right }

    /**
     * This side's live ICE state, shared by every facade this factory creates.
     *
     * Starts `null` — "nothing observed" — deliberately, and **not** at
     * [IceConnectionState.Connected]. A fake pre-wired to a connected reading would hand every
     * seam a live verdict for free: `WebRTCPeerLinkCapabilityTest`'s tracking assertions would
     * pass against an implementation that only ever read the value once at construction, and
     * `WebRTCConformanceTest`'s `watchesPath` branch would be satisfied by
     * nothing at all. The unobserved floor is the only starting value at which those assertions
     * can still fail. Drive it with [emitIceConnectionState].
     */
    private val _iceConnectionState = MutableStateFlow<IceConnectionState?>(null)

    /**
     * Test hook for #1544: drive a live ICE transition (checks starting, a candidate pair
     * succeeding, connectivity dropping, the agent giving up) directly, under virtual time. Sets
     * the latest-value ICE STATE for every facade this factory has created or will create; the
     * seam folds it into its live [us.tractat.kuilt.core.Seam.capability]. `null` restores
     * "nothing observed".
     *
     * The fake twin of `BrowserRtcFacade`'s `oniceconnectionstatechange` handler — that the
     * browser actually *emits* is provable only in a real `RTCPeerConnection`, never here.
     */
    fun emitIceConnectionState(state: IceConnectionState?) {
        _iceConnectionState.value = state
    }

    /**
     * Kill the data channel under **both** sides of this pair with no `close()` anywhere: each side's messages end,
     * which is what a browser's `onclose` does when the connection dies.
     *
     * @return the number of sides **actually** severed (0, 1 or 2), never a bare `true`. The obligation this serves
     *   reads only the terminal state, so it would pass just as happily on a pair that was already dead.
     */
    fun dropTransport(): Int = wire.close()

    override fun create(
        iceConfig: IceConfig,
        hostInitiated: Boolean,
    ): RtcPeerConnectionFacade {
        val (localOpen, remoteOpen) =
            when (side) {
                Side.Left -> dataChannelOpen.first to dataChannelOpen.second
                Side.Right -> dataChannelOpen.second to dataChannelOpen.first
            }
        val (inbound, outbound) =
            when (side) {
                Side.Left -> wire.left to wire.right
                Side.Right -> wire.right to wire.left
            }
        return FakeFacade(wire, outbound, inbound, maxMessageBytes, localOpen, remoteOpen, _iceConnectionState.asStateFlow())
    }

    companion object {
        /** Returns (leftFactory, rightFactory). One facade created from each pairs with the other. */
        fun pair(
            maxMessageBytes: Int? = CHROME_MAX_MESSAGE_BYTES,
            farMaxMessageBytes: Int? = maxMessageBytes,
        ): Pair<PairedFacadeFactory, PairedFacadeFactory> {
            val wire = Wire()
            val opens = CompletableDeferred<Unit>() to CompletableDeferred<Unit>()
            val left = PairedFacadeFactory(Side.Left, wire, maxMessageBytes, opens)
            val right = PairedFacadeFactory(Side.Right, wire, farMaxMessageBytes, opens)
            return left to right
        }
    }
}

/** What Chrome says for a connection to another Chrome. */
private const val CHROME_MAX_MESSAGE_BYTES = 256 * 1024

private class FakeFacade(
    private val wire: PairedFacadeFactory.Wire,
    private val outbound: ArrivedMessages,
    private val inbound: ArrivedMessages,
    override val maxMessageBytes: Int?,
    private val localOpen: CompletableDeferred<Unit>,
    private val remoteOpen: CompletableDeferred<Unit>,
    override val iceConnectionState: StateFlow<IceConnectionState?>,
) : RtcPeerConnectionFacade {
    private val iceCandidates = Channel<SignalingMessage.IceCandidate>(Channel.UNLIMITED)
    private val failure = CompletableDeferred<Throwable>()

    override val localIceCandidates: Flow<SignalingMessage.IceCandidate> = iceCandidates.consumeAsFlow()
    override val incomingBytes: Flow<ByteArray> = inbound.incoming

    override suspend fun awaitDataChannelOpen() {
        // Both sides must call createOffer/createAnswer + setLocalDescription
        // before "open" fires. We approximate by completing as soon as both
        // sides have produced an SDP — which the test setup does in order.
        localOpen.await()
    }

    override suspend fun awaitInboundOverrun(): Throwable = inbound.awaitOverrun()

    override suspend fun awaitConnectionFailure(): Throwable = failure.await()

    override suspend fun createOffer(): String = "fake-offer-sdp"

    override suspend fun createAnswer(): String = "fake-answer-sdp"

    override suspend fun setLocalDescription(
        sdp: String,
        type: SdpType,
    ) {
        // Both sides setting local description = data channel becomes open.
        // We tie 'open' to setLocalDescription on this side AND remote side.
        markLocalReady()
    }

    override suspend fun setRemoteDescription(
        sdp: String,
        type: SdpType,
    ) {
        // Receiving the remote description means our partner has finished
        // its setLocalDescription. Flip the partner's local-open flag.
        markRemoteReady()
    }

    override suspend fun addIceCandidate(candidate: SignalingMessage.IceCandidate) {
        // No-op for the fake.
    }

    override suspend fun sendBytes(bytes: ByteArray) {
        check(wire.open) { "the fake data channel is not open" }
        require(maxMessageBytes == null || bytes.size <= maxMessageBytes) { "${bytes.size} bytes in one message, of $maxMessageBytes at most" }
        outbound.arrived(bytes)
    }

    override suspend fun close() {
        wire.close()
    }

    private fun markLocalReady() {
        if (!localOpen.isCompleted) localOpen.complete(Unit)
    }

    private fun markRemoteReady() {
        if (!remoteOpen.isCompleted) remoteOpen.complete(Unit)
    }
}
