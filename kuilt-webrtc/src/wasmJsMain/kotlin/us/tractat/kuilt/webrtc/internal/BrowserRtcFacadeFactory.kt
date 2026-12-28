package us.tractat.kuilt.webrtc.internal

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.await
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import us.tractat.kuilt.webrtc.IceConfig
import us.tractat.kuilt.webrtc.IceConnectionState
import us.tractat.kuilt.webrtc.IceServer
import us.tractat.kuilt.webrtc.IceTransportPolicy
import us.tractat.kuilt.webrtc.SignalingMessage
import us.tractat.kuilt.webrtc.iceConnectionStateOf

private val log = KotlinLogging.logger("us.tractat.kuilt.webrtc.internal.BrowserRtcFacadeFactory")

/**
 * Browser-backed [RtcPeerConnectionFacade] factory. Constructs a real
 * [RTCPeerConnection] and wires its callbacks to the [RtcPeerConnectionFacade]
 * interface so the [HandshakeRunner] state machine can drive it.
 *
 * Event handlers are installed via `@JsFun`-annotated bridge functions (e.g.
 * [pcSetOnIceCandidate], [dcSetOnOpen]) rather than direct Kotlin-lambda
 * assignment to external-class vars. The bridge approach is reliable in
 * Kotlin/Wasm because the JS closure extracts primitives / [kotlin.js.JsAny]
 * values before calling the Kotlin handler — avoiding the unreliable
 * external-interface wrapper path that direct assignment uses.
 */
internal class BrowserRtcFacadeFactory : RtcPeerConnectionFacadeFactory {
    override fun create(
        iceConfig: IceConfig,
        hostInitiated: Boolean,
    ): RtcPeerConnectionFacade {
        val pc = RTCPeerConnection(buildConfiguration(iceConfig))
        val dataChannel =
            if (hostInitiated) {
                pc.createDataChannel("kuilt.data", rtcDataChannelInit())
            } else {
                null
            }
        return BrowserRtcFacade(pc, dataChannel)
    }

    private fun buildConfiguration(iceConfig: IceConfig): RTCConfiguration {
        val config = rtcConfiguration()
        val servers = kotlin.js.JsArray<RTCIceServer>()
        iceConfig.iceServers.forEachIndexed { index, server ->
            val js = rtcIceServer()
            when (server) {
                is IceServer.Stun -> js.urls = server.url
                is IceServer.Turn -> {
                    js.urls = server.url
                    js.username = server.username
                    js.credential = server.credential
                }
            }
            servers[index] = js
        }
        config.iceServers = servers
        config.iceTransportPolicy =
            when (iceConfig.iceTransportPolicy) {
                IceTransportPolicy.All -> "all"
                IceTransportPolicy.Relay -> "relay"
            }
        return config
    }
}

/**
 * The browser's `maxMessageSize` as a limit. It is a double, and is infinite where the browser takes any size. No page
 * can make a message of more than [Int.MAX_VALUE] bytes, so a larger limit is no limit.
 */
internal fun maxMessageBytesOf(maxMessageSize: Double): Int? =
    if (maxMessageSize > 0 && maxMessageSize < Int.MAX_VALUE) maxMessageSize.toInt() else null

private class BrowserRtcFacade(
    private val pc: RTCPeerConnection,
    initialDataChannel: RTCDataChannel?,
) : RtcPeerConnectionFacade {
    private val iceCandidatesChan = Channel<SignalingMessage.IceCandidate>(Channel.UNLIMITED)

    private val arrived = ArrivedMessages()

    private val dataChannelOpen = CompletableDeferred<Unit>()
    private val connectionFailed = CompletableDeferred<Throwable>()

    private var dataChannel: RTCDataChannel? = initialDataChannel?.also(::installDataChannelHandlers)

    override val localIceCandidates: Flow<SignalingMessage.IceCandidate> =
        iceCandidatesChan.consumeAsFlow()
    override val incomingBytes: Flow<ByteArray> = arrived.incoming
    override val maxMessageBytes: Int? get() = maxMessageBytesOf(pcMaxMessageSize(pc))

    // The #1544 live-capability observer. Seeded from the peer connection's CURRENT
    // `iceConnectionState` rather than from `null`: the property is readable synchronously and is
    // always populated (it starts at "new"), so a seam woven here has a real reading immediately
    // and only falls back to the unobserved floor if the browser reports a state outside the W3C
    // vocabulary. `oniceconnectionstatechange` below keeps it live from then on.
    private val _iceConnectionState = MutableStateFlow(iceConnectionStateOf(pc.iceConnectionState))
    override val iceConnectionState: StateFlow<IceConnectionState?> = _iceConnectionState.asStateFlow()

    init {
        pcSetOnIceCandidate(pc) { cand ->
            log.debug { "rtc localIceCandidate sdpMid=${sdpMidString(cand)}" }
            iceCandidatesChan.trySend(
                SignalingMessage.IceCandidate(
                    candidate = candidateString(cand),
                    sdpMid = sdpMidString(cand),
                    sdpMLineIndex = sdpMLineIndexInt(cand),
                ),
            )
        }
        pcSetOnIceConnectionStateChange(pc) { state ->
            log.debug { "rtc iceConnectionState=$state dataChannelOpenCompleted=${dataChannelOpen.isCompleted}" }
            // Publish EVERY transition, including one we cannot name: `iceConnectionStateOf`
            // returns null for a string outside the W3C vocabulary, which the seam folds back to
            // the honest Unknown floor. Freezing the previous reading instead would leave a stale
            // verdict standing on a connection whose state we have demonstrably lost track of.
            val parsed = iceConnectionStateOf(state)
            if (parsed == null) log.warn { "rtc unrecognised iceConnectionState=$state — reporting Unknown" }
            _iceConnectionState.value = parsed
            if (state == "failed" && !dataChannelOpen.isCompleted) {
                connectionFailed.complete(IllegalStateException("ICE failed before data channel opened"))
            }
        }
        pcSetOnDataChannel(pc) { ch ->
            log.debug { "rtc ondatachannel readyState=${ch.readyState}" }
            dataChannel = ch
            installDataChannelHandlers(ch)
        }
    }

    private fun installDataChannelHandlers(ch: RTCDataChannel) {
        ch.binaryType = "arraybuffer"
        dcSetOnOpen(ch) {
            log.debug { "rtc dc.onopen — dataChannelOpen.complete" }
            if (!dataChannelOpen.isCompleted) dataChannelOpen.complete(Unit)
        }
        dcSetOnClose(ch) {
            log.debug { "rtc dc.onclose" }
            arrived.end()
        }
        dcSetOnError(ch) { message ->
            log.warn { "rtc dc.onerror message=$message readyState=${ch.readyState}" }
        }
        dcSetOnMessage(ch) { data ->
            arrived.arrived(data.toByteArray())
        }
    }

    override suspend fun awaitDataChannelOpen() {
        dataChannelOpen.await()
    }

    override suspend fun awaitInboundOverrun(): Throwable = arrived.awaitOverrun()

    override suspend fun awaitConnectionFailure(): Throwable = connectionFailed.await()

    override suspend fun createOffer(): String = sdpString(pc.createOffer().await())

    override suspend fun createAnswer(): String = sdpString(pc.createAnswer().await())

    override suspend fun setLocalDescription(
        sdp: String,
        type: SdpType,
    ) {
        val init = rtcSessionDescriptionInit()
        init.type = if (type == SdpType.Offer) "offer" else "answer"
        init.sdp = sdp
        pc.setLocalDescription(RTCSessionDescription(init)).await()
    }

    override suspend fun setRemoteDescription(
        sdp: String,
        type: SdpType,
    ) {
        val init = rtcSessionDescriptionInit()
        init.type = if (type == SdpType.Offer) "offer" else "answer"
        init.sdp = sdp
        pc.setRemoteDescription(RTCSessionDescription(init)).await()
    }

    override suspend fun addIceCandidate(candidate: SignalingMessage.IceCandidate) {
        val init = rtcIceCandidateInit()
        init.candidate = candidate.candidate
        init.sdpMid = candidate.sdpMid
        init.sdpMLineIndex = candidate.sdpMLineIndex
        pc.addIceCandidate(RTCIceCandidate(init)).await()
    }

    override suspend fun sendBytes(bytes: ByteArray) {
        val ch = dataChannel ?: error("Data channel not yet established")
        ch.send(bytes.toArrayBuffer())
    }

    override suspend fun close() {
        dataChannel?.close()
        pc.close()
        arrived.end()
        iceCandidatesChan.close()
    }
}
