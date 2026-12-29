package us.tractat.kuilt.quilter

import kotlinx.serialization.KSerializer
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector

/** The state [message] carries, read, or `null` for a kind that carries none. */
internal fun <S> QuiltCodec<S>.stateIn(message: QuiltMessage?): S? = when (message) {
    is QuiltMessage.Delta -> decodeState(message.delta)
    is QuiltMessage.FullState -> decodeState(message.state)
    is QuiltMessage.StateReply -> decodeState(message.state)
    else -> null
}

/**
 * What a digest has seen when it shows a write of somebody who is neither its sender nor its reader.
 * No Resend can bring that write, so on a mismatch the reader asks for the whole state.
 */
internal val SEEN_ELSEWHERE: VersionVector = VersionVector.of(mapOf(ReplicaId("somebody-else") to 1L))

/** Every name this module's wire knows for a kind of [QuiltMessage], from the sealed serializer itself. */
internal fun <T> namesOfKinds(serializer: KSerializer<T>): Set<String> {
    val kinds = serializer.descriptor.getElementDescriptor(1)
    return (0 until kinds.elementsCount).map(kinds::getElementName).toSet()
}

/** Whether this message brings a whole state, asked for or not. */
internal fun QuiltMessage.carriesWholeState(): Boolean = this is QuiltMessage.FullState || this is QuiltMessage.StateReply
