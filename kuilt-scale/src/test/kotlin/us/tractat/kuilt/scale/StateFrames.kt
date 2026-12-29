@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.scale

import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.KSerializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.quilter.QuiltMessage

/**
 * The frames a `Quilter` writes for states of one type: the state in [stateFormat], by default the `Quilter`'s own, as a byte string
 * in a message that is always kuilt's own CBOR.
 */
internal class StateFrames<S>(
    private val stateSerializer: KSerializer<S>,
    private val stateFormat: BinaryFormat = Cbor { alwaysUseByteString = true },
) {
    fun fullState(sender: ReplicaId, state: S): ByteArray =
        frameOf(QuiltMessage.FullState(sender, stateFormat.encodeToByteArray(stateSerializer, state)))

    fun delta(sender: ReplicaId, seq: Long, delta: S): ByteArray =
        frameOf(QuiltMessage.Delta(sender, seq, stateFormat.encodeToByteArray(stateSerializer, delta)))

    /** The state in a [frame] that [fullState] wrote. */
    fun stateIn(frame: ByteArray): S {
        val message = Cbor.decodeFromByteArray(QuiltMessage.serializer(), frame) as QuiltMessage.FullState
        return stateFormat.decodeFromByteArray(stateSerializer, message.state)
    }
}

/** [message] as it goes on the wire. */
internal fun frameOf(message: QuiltMessage): ByteArray = Cbor.encodeToByteArray(QuiltMessage.serializer(), message)

/**
 * The frame an anti-entropy tick sends: a hash of the state, and how many writes of each of [writers]
 * the sender has, one here. It is as small for a large state as for a small one, and grows with the
 * number of peers that have written.
 */
internal fun digestFrame(sender: ReplicaId, root: Long, writers: List<ReplicaId> = listOf(sender)): ByteArray =
    frameOf(QuiltMessage.VectorDigest(sender, root, VersionVector.of(writers.associateWith { 1L })))
