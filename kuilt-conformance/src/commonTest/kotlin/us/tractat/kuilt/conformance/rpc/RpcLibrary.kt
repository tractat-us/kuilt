package us.tractat.kuilt.conformance.rpc

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * The RPC library that `docs/extending-fabrics.md` puts kuilt on. It knows nothing of kuilt. It runs in one process, and otherwise does what such
 * libraries do: it carries whole messages in order, it makes a sender wait while the other end is behind, and **it says that a session is over with a
 * cancellation**, as Ktor's WebSocket session does.
 */
class RpcSession internal constructor(private val leaving: Channel<ByteArray>, private val arriving: Channel<ByteArray>) {
    val maxMessageBytes: Int get() = 1024 * 1024

    /** What the other end sent. It ends when either end is closed. */
    val messages: Flow<ByteArray> = arriving.receiveAsFlow()

    suspend fun send(message: ByteArray) {
        try {
            leaving.send(message.copyOf())
        } catch (e: ClosedSendChannelException) {
            throw CancellationException("the session is over", e)
        }
    }

    /** Neither end can send any more. What has arrived can still be read. It waits for nobody. */
    fun close() {
        leaving.close()
        arriving.close()
    }
}

/** Where sessions come in. [connect] is the caller's side of it. */
class RpcServer(val address: String) {
    private val calls = Channel<RpcSession>(Channel.BUFFERED)

    suspend fun accept(): RpcSession = calls.receive()

    suspend fun connect(): RpcSession {
        val there = Channel<ByteArray>(MESSAGES_IN_FLIGHT)
        val back = Channel<ByteArray>(MESSAGES_IN_FLIGHT)
        calls.send(RpcSession(leaving = back, arriving = there))
        return RpcSession(leaving = there, arriving = back)
    }

    private companion object {
        const val MESSAGES_IN_FLIGHT = 64
    }
}
