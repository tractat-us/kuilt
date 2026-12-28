package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch

/**
 * The way to the app of a mesh, which all its links share. Frames that wait for the app take turns, in the order they
 * came to wait, and each gets its number as its turn comes. So the numbers are in the order of delivery.
 *
 * It also tells whether the app is what a frame waits for ([awaitAppAfter]).
 */
internal class AppInbox(policy: DeliveryPolicy) {
    private val spool = Spool<Swatch>(policy)

    /** One frame at a time, first come, first served. Nothing but a delivery is ever done under it. */
    private val turn = Mutex()
    private var sequence = 0L

    private val waiting = MutableStateFlow(0)
    private val delivered = MutableStateFlow(0L)

    val incoming: Flow<Swatch> = spool.incoming

    /** How many frames have gone to the app. For [awaitAppAfter]. */
    val deliveredSoFar: Long get() = delivered.value

    /** Give the app [frame] from [sender], a [MeshWireFrame.Data], as its next. Suspends while the app has no room. */
    suspend fun deliver(sender: PeerId, frame: ByteArray) {
        waiting.update { it + 1 }
        try {
            turn.withLock {
                // The type byte goes without a copy of the rest.
                spool.deliver(Swatch(payload = frame, sender = sender, sequence = ++sequence).dropFirst(MeshWire.TYPE_BYTES))
                delivered.value++
            }
        } finally {
            waiting.update { it - 1 }
        }
    }

    /**
     * Suspends until the app is known to go on: a frame has gone to it since [mark], a [deliveredSoFar], or there is none
     * for it to take. While frames wait and it takes none, it has stopped, and this does not return.
     */
    suspend fun awaitAppAfter(mark: Long) {
        combine(waiting, delivered) { waiting, delivered -> waiting == 0 || delivered != mark }.first { it }
    }

    /** What [awaitAppAfter] waits for, as it is now. */
    fun appGoesOnSince(mark: Long): Boolean = waiting.value == 0 || delivered.value != mark

    fun close() = spool.close()
}
