package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkTraits

/**
 * Two [Connection]s joined in memory, whose room for unread bytes comes back in steps, as a TCP socket's does.
 *
 * [connectionPair] frees room for one frame each time the far end reads one, so a sender there always sees a slow
 * reader move. A real transport is not like that (#4546). Once its buffer has filled, it takes nothing more until
 * the reader has freed a good part of it. So one [Connection.send] can wait for many frames to be read, and look
 * the same as a send to a peer that has stopped.
 *
 * Each direction holds [roomBytes]. When it has filled, it takes nothing until [stepBytes] are free. A frame larger
 * than the room goes in part by part as the far end reads, and [Connection.incoming] gives it whole. The far end
 * reads only while something collects its `incoming`, and not while that collector is busy.
 *
 * What it does not show: loss, delay, and what one frame's header costs. An empty frame takes one byte of room.
 *
 * @param stepBytes by default half the room.
 * @param maxFrameBytes what each end reports as the most its link [sends][LinkTraits.sends]. Reported, not enforced.
 */
public fun steppedConnectionPair(
    roomBytes: Int,
    stepBytes: Int = (roomBytes / 2).coerceAtLeast(1),
    maxFrameBytes: Int? = null,
): Pair<SteppedConnection, SteppedConnection> {
    require(roomBytes > 0) { "roomBytes must be positive, was $roomBytes" }
    require(stepBytes in 1..roomBytes) { "stepBytes must be from 1 to roomBytes ($roomBytes), was $stepBytes" }
    val there = SteppedPipe(roomBytes, stepBytes)
    val back = SteppedPipe(roomBytes, stepBytes)
    return SteppedConnection(out = there, inn = back, maxFrameBytes) to SteppedConnection(out = back, inn = there, maxFrameBytes)
}

/**
 * One end of a [steppedConnectionPair].
 *
 * [close] lets the far end read what was sent, and [abort] throws it away. Both end a send that is waiting, at
 * either end, with an ordinary failure.
 */
public class SteppedConnection internal constructor(
    private val out: SteppedPipe,
    private val inn: SteppedPipe,
    maxFrameBytes: Int?,
) : Connection {
    override val traits: LinkTraits = testLinkTraits(sends = frameLimit(maxFrameBytes))

    /** Bytes this end has sent that the far end has not read. */
    public val unreadBytes: Int get() = out.state.value.unread

    /** Whether a send of this end is waiting for room now. A test asserts this before it says that one waited. */
    public val isSendWaiting: Boolean get() = out.state.value.waiting

    override suspend fun send(frame: ByteArray): Unit = out.put(frame)

    override val incoming: Flow<ByteArray> = inn.frames

    override suspend fun close() {
        out.end(discard = false)
        inn.end(discard = false)
    }

    override suspend fun abort() {
        out.end(discard = true)
        inn.end(discard = true)
    }
}

/** One direction. The channel carries the parts in order, and [state] says how much of the room they take. */
internal class SteppedPipe(private val room: Int, private val step: Int) {
    data class State(val unread: Int = 0, val open: Boolean = true, val waiting: Boolean = false, val ended: Boolean = false)

    /** [frame] is there on the last part of a frame. */
    private class Part(val bytes: Int, val frame: ByteArray?)

    val state = MutableStateFlow(State())
    private val parts = Channel<Part>(Channel.UNLIMITED)
    private val oneFrameAtATime = Mutex()

    val frames: Flow<ByteArray> = flow {
        for (part in parts) {
            state.update { it.copy(unread = it.unread - part.bytes, open = it.open || room - it.unread + part.bytes >= step) }
            part.frame?.let { emit(it) }
        }
    }

    suspend fun put(frame: ByteArray) = oneFrameAtATime.withLock {
        val own = frame.copyOf()
        var left = own.size.coerceAtLeast(1)
        while (left > 0) {
            awaitRoom()
            val part = minOf(left, room - state.value.unread)
            left -= part
            state.update { it.copy(unread = it.unread + part, open = it.unread + part < room) }
            check(parts.trySend(Part(part, own.takeIf { left == 0 })).isSuccess) { "the link has ended" }
        }
    }

    fun end(discard: Boolean) {
        state.update { it.copy(ended = true) }
        parts.close()
        // Not `cancel`, which would reach the reader as a cancellation of its own.
        while (discard && parts.tryReceive().isSuccess) Unit
    }

    private suspend fun awaitRoom() {
        if (!state.value.open) {
            state.update { it.copy(waiting = true) }
            try {
                state.first { it.open || it.ended }
            } finally {
                state.update { it.copy(waiting = false) }
            }
        }
        check(!state.value.ended) { "the link has ended" }
    }
}
