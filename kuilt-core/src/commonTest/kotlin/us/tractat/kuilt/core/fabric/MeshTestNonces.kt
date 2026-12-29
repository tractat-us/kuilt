package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.PeerId
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

/** A nonce of the wire's width whose first bytes are [leading] and the rest zero, so that a test picks which link wins. */
internal fun meshNonce(vararg leading: Byte): ByteArray =
    ByteArray(ReplaceableSettings.NONCE_BYTES).also { leading.copyInto(it) }

// ── a far end played by hand: what it puts on the raw link, and what it finds there ──

/** Says all that a mesh's greeting waits for, both frames at once. The far end takes in what its [Connection.traits] say. */
internal suspend fun Connection.greetMesh(id: PeerId, nonce: ByteArray, drops: Long = 0, heard: Long = 0) =
    meshGreeting(id, nonce, drops, heard, takes = traits.largestPacedFrame).forEach { send(it) }

/** The two frames of [greetMesh]: the Hello and the `Open`. */
internal fun meshGreeting(
    id: PeerId,
    nonce: ByteArray,
    drops: Long = 0,
    heard: Long = 0,
    takes: Int = DEFAULT_PACED_FRAME_BYTES,
): List<ByteArray> {
    val settings = LinkSettings(offers = setOf(Paced, Replaceable), needs = emptySet())
    val hello = LinkHello(id, settings.offers)
    val open = AgreedFeatures(hello, hello).open(OwnEnd(settings.window, takes, ReplaceableSettings(nonce, drops, heard)))
    return listOf(Hello.encode(hello), requireNotNull(open))
}

/** Who a mesh said it is. Fails by name if [frame] is no Hello. */
internal fun meshHelloOf(frame: ByteArray): LinkHello = Hello.read(frame)

/** [payload] as a mesh's far end puts it on the link. One piece, so it must be small. */
internal fun meshData(payload: ByteArray): ByteArray = onePiece(MeshWire.encodeData(payload))

/** The end of a drained link's tail, as [meshData]. */
internal fun meshGoodbye(): ByteArray = onePiece(MeshWire.encodeGoodbye())

private fun onePiece(frame: ByteArray): ByteArray {
    require(frame.size <= MAX_PIECE_BYTES) { "${frame.size} bytes take more than one piece" }
    return PacedFrame.piece(frame, 0, frame.size)
}

/** The consumer's payload in a frame a mesh sent, or null for a greeting, a report or a goodbye. */
internal fun meshPayloadOrNull(frame: ByteArray): ByteArray? {
    val piece = PacedFrame.decode(frame) as? PacedFrame.Piece ?: return null
    val whole = piece.payload
    if (MeshWire.decode(whole) != MeshWireFrame.Data) return null
    return whole.copyOfRange(MeshWire.TYPE_BYTES, whole.size)
}

/** The next payload a mesh put on the link, past the greeting and any report. */
internal suspend fun Connection.nextMeshPayload(): ByteArray = incoming.mapNotNull(::meshPayloadOrNull).first()

/** A far end that greets for real and reads all it is sent, so it is never taken for one that has stopped. */
internal fun CoroutineScope.launchReadingFarEnd(conn: Connection, id: PeerId, nonce: ByteArray, dispatcher: CoroutineContext) =
    launch { greetAndRead(conn, id, nonce, dispatcher) }

/** The whole life of that far end. It throws if it is not let in. */
internal suspend fun greetAndRead(conn: Connection, id: PeerId, nonce: ByteArray, dispatcher: CoroutineContext) {
    val settings = LinkSettings(offers = setOf(Paced, Replaceable), needs = setOf(Paced, Replaceable))
    FormedLink.greet(conn, LinkMemory(id), settings, LinkAdmission.AcceptAll, dispatcher, Always(nonce)).connection.incoming.collect {}
}

/** Draws [bytes] every time, so that a test picks which link wins a tie. */
internal class Always(private val bytes: ByteArray) : Random() {
    override fun nextBits(bitCount: Int): Int = 0
    override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
        array.also { bytes.copyInto(it, fromIndex, 0, toIndex - fromIndex) }
}
