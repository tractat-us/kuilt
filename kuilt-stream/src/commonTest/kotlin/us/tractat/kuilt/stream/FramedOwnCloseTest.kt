package us.tractat.kuilt.stream

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.io.Buffer
import kotlinx.io.EOFException
import kotlinx.io.RawSource
import kotlinx.io.buffered
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.runCatchingCancellable
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * How `incoming` ends when this side closes, wherever its reader is at that moment (#4800).
 *
 * The stream comes one byte at a time, and the close lands inside the reader's own read of one chosen byte. So every
 * point is reached on purpose: between two frames, in a length prefix, behind it, and in a body.
 */
class FramedOwnCloseTest {
    /** As a socket does whose reader the close wakes: the read that is waiting gets the end of the stream. */
    @Test
    fun aCloseThatEndsTheReadEndsIncoming() = runTest {
        assertEquals(everyByte { wholeFrames(it) to CLEAN_END }, everyByte { endOf(WIRE, closeAt = it, wakes = true) { close() } })
    }

    /**
     * The read still gets its byte. It is the next one that finds the source closed.
     *
     * A source that is closed drops what it holds of a frame. A reader inside that frame then fills up with what comes
     * behind it, and that must not come out as a frame.
     */
    @Test
    fun aCloseBetweenTwoReadsEndsIncoming() = runTest {
        assertEquals(everyByte { wholeFrames(it) to CLEAN_END }, everyByte { endOf(WIRE, closeAt = it, wakes = false) { close() } })
    }

    @Test
    fun anAbortEndsIncomingAsACloseDoes() = runTest {
        assertEquals(everyByte { wholeFrames(it) to CLEAN_END }, everyByte { endOf(WIRE, closeAt = it, wakes = true) { abort() } })
    }

    /** The control: nobody closed here, so a stream that stops inside a frame was cut, and says so. */
    @Test
    fun aStreamTheFarEndCutIsAnErrorAnywhereInsideAFrame() = runTest {
        assertEquals(
            everyByte { wholeFrames(it) to if (it % FRAME_BYTES == 0) CLEAN_END else EOFException::class.simpleName },
            everyByte { endOf(WIRE.copyOf(it), closeAt = null, wakes = false) { } },
        )
    }

    /**
     * The frames from [incoming][Connection.incoming], and what it failed with, or [CLEAN_END]. The close, if any, comes
     * in the read of byte [closeAt].
     */
    private suspend fun TestScope.endOf(
        wire: ByteArray,
        closeAt: Int?,
        wakes: Boolean,
        end: suspend Connection.() -> Unit,
    ): Outcome {
        lateinit var link: Connection
        val source = ByteByByte(wire) { at ->
            if (at == closeAt) now { link.end() }
            at == closeAt && wakes
        }
        link = framed(source = source.buffered(), sink = Buffer())
        val frames = mutableListOf<List<Byte>>()
        val ending = runCatchingCancellable { link.incoming.collect { frames += it.toList() } }
        return frames to ending.fold(onSuccess = { CLEAN_END }, onFailure = { it::class.simpleName })
    }

    private fun CoroutineScope.now(block: suspend () -> Unit) =
        check(launch(start = CoroutineStart.UNDISPATCHED) { block() }.isCompleted) { "rig: the close waited" }

    /** Gives one byte for each read. [ended] is asked first, with the index of that byte, and can end the stream there. */
    private class ByteByByte(private val wire: ByteArray, private val ended: (Int) -> Boolean) : RawSource {
        private var next = 0

        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            if (ended(next) || next == wire.size) return -1
            sink.writeByte(wire[next++])
            return 1
        }

        override fun close() = Unit
    }

    private companion object {
        const val CLEAN_END = "a clean end"
        const val FRAME_BYTES = 6

        /** Two frames of two bytes each. */
        val WIRE = byteArrayOf(0, 0, 0, 2, 7, 7, 0, 0, 0, 2, 8, 8)

        /** One entry for each byte of [WIRE], and one for its end. */
        inline fun everyByte(outcome: (Int) -> Outcome): Map<Int, Outcome> = (0..WIRE.size).associateWith { outcome(it) }

        /** The frames that [WIRE] has whole in its first [bytes]. */
        fun wholeFrames(bytes: Int) = listOf<List<Byte>>(listOf(7, 7), listOf(8, 8)).take(bytes / FRAME_BYTES)
    }
}

private typealias Outcome = Pair<List<List<Byte>>, String?>
