@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.KSerializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.BoundedCbor
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.crdt.ReplicaId

/**
 * The highest `needs` this build reads. A change to a state that an older build must not half
 * understand raises it, and is written with that number. A state without the change is still written
 * with the number it had, so older builds go on reading it.
 */
internal const val KNOWN_NEEDS: Int = 0

/**
 * Reads and writes a [Quilter]'s frames, in the two layers [QuiltMessage] describes: the message by
 * kuilt's own tolerant CBOR, and the state in it by the app's format.
 *
 * The two are read apart because a frame says how to treat a state that cannot be read: who wrote
 * it, under which number, and which version it needs.
 */
internal class QuiltCodec<S>(val stateSerializer: KSerializer<S>, stateFormat: BinaryFormat = STATE_FORMAT) {
    private val stateFormat: BinaryFormat = if (stateFormat is Cbor) BoundedCbor(stateFormat) else stateFormat

    fun encode(message: QuiltMessage): ByteArray = ENVELOPE.encodeToByteArray(QuiltMessage.serializer(), message)

    /** The message in [frame]. The state inside is still bytes: read it with [decodeState]. */
    fun decode(frame: Swatch): QuiltMessage = frame.decode(ENVELOPE, QuiltMessage.serializer())

    fun decode(frame: ByteArray): QuiltMessage = ENVELOPE.decodeFromByteArray(QuiltMessage.serializer(), frame)

    fun encodeState(state: S): ByteArray = stateFormat.encodeToByteArray(stateSerializer, state)

    fun decodeState(bytes: ByteArray): S = stateFormat.decodeFromByteArray(stateSerializer, bytes)

    fun delta(sender: ReplicaId, seq: Long, delta: S): QuiltMessage.Delta =
        QuiltMessage.Delta(sender, seq, encodeState(delta))

    fun fullState(sender: ReplicaId, state: S, upThrough: Long = 0L, collectedThrough: Long = 0L): QuiltMessage.FullState =
        QuiltMessage.FullState(sender, encodeState(state), upThrough, collectedThrough = collectedThrough)

    fun stateReply(sender: ReplicaId, state: S, upThrough: Long, collectedThrough: Long = 0L): QuiltMessage.StateReply =
        QuiltMessage.StateReply(sender, encodeState(state), upThrough, collectedThrough = collectedThrough)
}

/**
 * What a [Quilter] writes its state with unless the app gives a format of its own.
 *
 * `alwaysUseByteString`, or a `ByteArray` in the state would be a list of numbers, where every byte outside `-24..23` costs two. That
 * nearly doubled a `HyperLogLog`. Nothing else in a state is written another way because of it.
 *
 * A build from before this setting refuses a `ByteArray` written like this, and this one refuses its.
 */
internal val STATE_FORMAT: BinaryFormat = Cbor { alwaysUseByteString = true }

/**
 * How this module's own messages are read and written: the one around a state, and those of
 * [BoundedCounterTransferCoordinator]. A field it does not know is skipped. Never the app's format,
 * whose settings could refuse such a field.
 */
internal val ENVELOPE: BinaryFormat = BoundedCbor(Cbor { ignoreUnknownKeys = true })
