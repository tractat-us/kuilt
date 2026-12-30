package us.tractat.kuilt.websocket

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * A WebSocket client that is a bare socket, so it does nothing that a test does not write. It answers no Close and no
 * ping, which every real client library does by itself. Its reads block: call them on a thread that may wait.
 */
internal class RawClient(port: Int, target: String) : AutoCloseable {

    /** What the server did with this client's socket. */
    data class End(val closeCode: Int?, val socketEnded: Boolean)

    private val socket = Socket(InetAddress.getByName(LOOPBACK_HOST), port)
    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()

    init {
        output.write(
            (
                "GET $target HTTP/1.1\r\nHost: $LOOPBACK_HOST:$port\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
                    "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n"
                ).toByteArray(),
        )
        val answer = ByteArrayOutputStream()
        while (!answer.toString().endsWith("\r\n\r\n")) answer.write(input.readUnsignedByte())
        check(answer.toString().startsWith("HTTP/1.1 101")) { "no upgrade: $answer" }
    }

    fun binary(payload: ByteArray) = output.write(headerOf(payload.size.toLong()) + payload)

    /** The header of a binary frame of [length] bytes, and none of the bytes. */
    fun onlyTheHeaderOf(length: Long) = output.write(headerOf(length))

    /** An empty frame of a type that no WebSocket has. */
    fun ofNoKnownType() = output.write(byteArrayOf((FIN or UNKNOWN).toByte(), MASKED.toByte(), 0, 0, 0, 0))

    /** Returns once the server has answered a ping. Its handler is running by then: Ktor starts it as soon as it reads frames. */
    fun awaitPong() {
        // A control frame has to give its length the short way.
        output.write(byteArrayOf((FIN or PING).toByte(), MASKED.toByte(), 0, 0, 0, 0))
        while (readFrame().first != PONG) Unit
    }

    /**
     * Sends [FLOOD] bytes of pings and reads nothing, so the answers fill the socket. Returns once the server has ended
     * the socket, which a client that does not read can tell only by writing.
     */
    fun pingUntilCutOff() {
        val ping = ByteArray(PING_BYTES).also {
            it[0] = (FIN or PING).toByte()
            it[1] = (MASKED or LONGEST_PING).toByte()
        }
        val many = ByteArray(PINGS * PING_BYTES) { ping[it % PING_BYTES] }
        try {
            repeat(FLOOD / many.size) { output.write(many) }
            while (true) {
                output.write(ping)
                Thread.sleep(PROBE_MILLIS)
            }
        } catch (_: IOException) {
            return
        }
    }

    /** The payload of the next data frame. */
    fun nextFrame(): ByteArray {
        while (true) readFrame().let { (opcode, payload) -> if (opcode == BINARY) return payload }
    }

    /** Reads until the server ends the socket, for [atMost]. */
    fun end(atMost: Duration): End {
        val since = TimeSource.Monotonic.markNow()
        var closeCode: Int? = null
        try {
            while (true) {
                socket.soTimeout = (atMost - since.elapsedNow()).inWholeMilliseconds.toInt().coerceAtLeast(1)
                val (opcode, payload) = readFrame()
                if (opcode == CLOSE && payload.size >= 2) closeCode = ByteBuffer.wrap(payload).short.toInt()
            }
        } catch (_: SocketTimeoutException) {
            return End(closeCode, socketEnded = false)
        } catch (_: EOFException) {
            return End(closeCode, socketEnded = true)
        } catch (_: IOException) {
            return End(closeCode, socketEnded = true)
        }
    }

    /** It hangs up with no Close. */
    override fun close() = socket.close()

    private fun readFrame(): Pair<Int, ByteArray> {
        val opcode = input.readUnsignedByte() and 0x0F
        val length = when (val short = input.readUnsignedByte()) {
            LENGTH_IS_SHORT -> input.readUnsignedShort()
            LENGTH_IS_LONG -> input.readLong().toInt()
            else -> short
        }
        return opcode to ByteArray(length).also { input.readFully(it) }
    }

    /** A client masks what it sends. A mask of zeroes leaves the payload as it is. */
    private fun headerOf(length: Long): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES).put((FIN or BINARY).toByte()).put((MASKED or LENGTH_IS_LONG).toByte()).putLong(length).putInt(0).array()

    private companion object {
        const val FIN = 0x80
        const val MASKED = 0x80
        const val BINARY = 0x2
        const val UNKNOWN = 0x3
        const val CLOSE = 0x8
        const val PING = 0x9
        const val PONG = 0xA
        const val LENGTH_IS_SHORT = 126
        const val LENGTH_IS_LONG = 127
        const val HEADER_BYTES = 14
        const val LONGEST_PING = 125
        const val PING_BYTES = 6 + LONGEST_PING
        const val PINGS = 500
        const val FLOOD = 8_000_000
        const val PROBE_MILLIS = 50L
    }
}
