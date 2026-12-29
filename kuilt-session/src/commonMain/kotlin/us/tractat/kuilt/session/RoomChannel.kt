package us.tractat.kuilt.session

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.mapCapability
import kotlin.time.Duration

/**
 * Constants and framing helpers for [Room.channel] channel views.
 *
 * ## Reserved prefix
 *
 * Every channel frame begins with [CHANNEL_PREFIX] (`0x63`, ASCII 'c' for
 * "channel"), reserved by [RoomFramePrefix.Channel] — the registry that owns the
 * whole room frame-prefix byte space (#2007). It is distinct from every other
 * claimed byte by construction.
 *
 * This KDoc previously claimed `0x63` is safe because it sits "outside the CBOR
 * major-type-7 range (`0xe0`–`0xff`) used by serialization". **That was false.**
 * CBOR text-string headers are `0x60 or len`, so a bare 3-character CBOR string
 * begins `0x63` — and the same is true of every other prefix in the registry. The
 * real collision band is `0x60..0x7f`; see [RoomFramePrefix] for the full table.
 * Channel views add framing; raw Room sends do not.
 *
 * Raw [Room.broadcast] and [Room.sendTo] refuse payloads of 3 bytes or more starting with
 * `0x63` with [ReservedRoomPrefix]. A 1- or 2-byte payload starting with `0x63` remains ordinary
 * application data. Channel views supply their header through an internal send path, so any
 * application payload is valid inside it. [Room.broadcast] documents all reserved families.
 *
 * ## Wire format
 *
 * ```
 * [0x63][hi byte of subId][lo byte of subId][application payload …]
 * ```
 *
 * The 2-byte sub-id is derived from the channel name via [channelSubId]. Both peers
 * compute the same sub-id independently — no registration handshake is needed. The
 * 3-byte overhead keeps the channel-frame header small.
 */
public object RoomChannel {

    /**
     * First byte of every channel frame.
     *
     * Value: `0x63` (ASCII 'c' for "channel"). The class-level documentation
     * describes the byte space this belongs to — note that the registry asserts
     * **distinctness** between frame families and explicitly cannot assert safety
     * against an application payload that happens to lead with the same byte.
     */
    public val CHANNEL_PREFIX: Byte = RoomFramePrefix.Channel.byte

    /**
     * Bytes every channel frame spends on its header: [CHANNEL_PREFIX] plus the 2-byte sub-id.
     *
     * Doubles as the classifier's minimum length — a payload shorter than a whole header cannot be
     * a channel frame — and as what a channel view holds back from the room's own payload budget
     * (#2047).
     */
    internal const val HEADER_BYTES: Int = 3

    /**
     * Derive a 2-byte wire sub-id from a channel [name].
     *
     * The derivation is:
     * 1. Compute a stable polynomial hash of the UTF-8 bytes of [name].
     * 2. Fold the result into a [Short] (the low 16 bits of the hash).
     *
     * Collision probability is ~1/65536 per distinct pair of channel names. For
     * typical deployments (< 100 channels), the probability of any collision is
     * negligible. Colliding channels receive each other's frames; name collisions
     * are documented as application-level responsibility.
     *
     * The algorithm is **not** cryptographic — it exists solely for deterministic,
     * coordination-free tag assignment.
     */
    public fun channelSubId(name: String): Short {
        var hash = 5381
        for (byte in name.encodeToByteArray()) {
            hash = hash * 31 + (byte.toInt() and 0xFF)
        }
        return hash.toShort()
    }

    /** Returns `true` if [bytes] is a channel frame (starts with [CHANNEL_PREFIX]). */
    internal fun isChannelFrame(bytes: ByteArray): Boolean =
        bytes.size >= HEADER_BYTES && bytes[0] == CHANNEL_PREFIX

    /** Returns `true` if [swatch] carries a channel frame. Does not allocate. */
    internal fun isChannelFrame(swatch: Swatch): Boolean =
        swatch.payloadSize >= HEADER_BYTES && swatch.byteAt(0) == CHANNEL_PREFIX

    /** Extracts the sub-id from a channel frame (bytes 1–2). Requires [isChannelFrame]. */
    internal fun subIdOf(bytes: ByteArray): Short =
        ((bytes[1].toInt() and 0xFF) shl 8 or (bytes[2].toInt() and 0xFF)).toShort()

    /** Extracts the sub-id from a channel frame (bytes 1–2). Does not allocate. */
    internal fun subIdOf(swatch: Swatch): Short =
        ((swatch.byteAt(1).toInt() and 0xFF) shl 8 or (swatch.byteAt(2).toInt() and 0xFF)).toShort()

    /** Wraps [payload] in channel framing for sub-id [subId]. */
    internal fun frame(subId: Short, payload: ByteArray): ByteArray {
        val out = ByteArray(payload.size + HEADER_BYTES)
        out[0] = CHANNEL_PREFIX
        out[1] = (subId.toInt() ushr 8).toByte()
        out[2] = subId.toByte()
        payload.copyInto(out, destinationOffset = HEADER_BYTES)
        return out
    }

    /** Strips the 3-byte channel header from [swatch], returning the payload-only [Swatch]. */
    internal fun stripped(swatch: Swatch): Swatch = swatch.dropFirst(HEADER_BYTES)
}

/**
 * A [Seam] view over a [Room]'s underlying transport, scoped to a single channel.
 *
 * - `peers` reflects the admitted roster (+ self), keeping the admit gate intact.
 * - `incoming` delivers de-framed payloads from admitted peers on this channel only.
 * - `broadcast`/`sendTo` prepend channel framing and delegate to [room]. Once `state` is `Torn` they throw [SeamTorn].
 * - `state` forwards the delegate seam's state.
 * - `close` is a no-op — the Room owns the lifecycle.
 *
 * ## The upstream carries both inbound routes, and must stay a `SharedFlow`
 *
 * [sharedRaw] is `SeamRoom`'s channel-frame stream: the frames that arrived directly **and** the
 * ones the host relayed on a co-spoke's behalf, unioned by their two producers (#1994). That
 * split is deliberate and asymmetric — a channel view must see a co-spoke's host-relayed frames,
 * while the per-peer liveness detectors (which collect the direct stream alone) must **not**; a
 * detector treats any inbound frame as proof of liveness, so feeding it relayed data would mask a
 * dead direct edge. Data is relayed; liveness is not.
 *
 * The `SharedFlow` type is **load-bearing, not incidental**: collecting one registers the
 * subscription synchronously on first collect, whereas collecting a combinator over it (`merge`,
 * say) subscribes from a launched child and so lands a dispatch turn later. The stream is
 * `replay = 0`, so anything emitted in that window is dropped — which is #2104, where a
 * `Quilter`'s first delta was lost and its peer converged only via the ~30 s anti-entropy
 * backstop. Widen this parameter to `Flow` and the guarantee is gone with no compiler complaint.
 *
 * The stream is hot and started eagerly, so frames emitted before [incoming] is first collected
 * are not held in a buffer. A genuinely *late* subscriber — one that collects after traffic has
 * flowed — uses `replay = 0` and may still miss frames; that is safe for
 * [us.tractat.kuilt.quilter.Quilter] (gaps heal via FullState + resend), and is a different claim
 * from the one above: it is about when you subscribe, not about a delay the plumbing imposed.
 *
 * Construction should go through [SeamRoom.channel], which caches instances by id.
 */
internal class RoomChannelSeam(
    private val room: SeamRoom,
    private val subId: Short,
    sharedRaw: SharedFlow<Swatch>,
) : Seam {

    override val selfId: PeerId get() = room.selfId

    /**
     * Admitted roster (+ self) as a [StateFlow] of [PeerId]s.
     *
     * Derived from [SeamRoom.rosterPeers] which maps the roster to ids and adds self.
     */
    override val peers: StateFlow<Roster> get() = room.rosterPeers

    override val state: StateFlow<SeamState> get() = room.seamState

    /**
     * The room's own budget less this view's [RoomChannel.HEADER_BYTES] framing (#2047).
     *
     * A channel view is a [Seam] over a [Room], and both layers add bytes on the way down: the room
     * may wrap the frame in a relay envelope, and this view has already prefixed it with a channel
     * header. Each subtracts its own cost, so the number a `Quilter` over this view reads is one it
     * can actually fill.
     *
     * Like the room's, this is a promise rather than the refusal threshold — see [sendTo] for why
     * enforcement is left to the layer that knows the route.
     */
    override val maxPayloadBytes: Int?
        get() = room.maxPayloadBytes?.let { (it - RoomChannel.HEADER_BYTES).coerceAtLeast(0) }

    /** The fabric's, except that the host passes on what goes to a member this device has no link to. */
    override val capability: StateFlow<TransportCapability> =
        room.capability.mapCapability { it.copy(reach = maxOf(it.reach, Reach.ROUTED)) }

    /**
     * Incoming channel frames from admitted peers, payload de-framed.
     *
     * Filters [sharedRaw] to swatches whose sender is an admitted member and whose
     * payload carries this channel's sub-id, then strips the 3-byte header.
     */
    override val incoming: Flow<Swatch> = sharedRaw
        .filter { swatch ->
            RoomChannel.isChannelFrame(swatch) &&
                RoomChannel.subIdOf(swatch) == subId &&
                room.isAdmitted(swatch.sender)
        }
        .map { swatch -> RoomChannel.stripped(swatch) }

    override suspend fun broadcast(payload: ByteArray) {
        refuseIfTorn()
        room.broadcastChannel(subId, payload)
    }

    /**
     * The room decides whether the frame fits — it is the layer that knows the route and therefore
     * what the frame will really weigh — and this view only re-expresses the refusal in the
     * **caller's** terms, discounting its own header from both numbers.
     *
     * Deliberately not a pre-check against [maxPayloadBytes]. That budget is published
     * conservatively and route-independently (see `SeamRoom.maxPayloadBytes`), so refusing against
     * it here would reject payloads the wire carries fine — the same over-enforcement that stopped
     * a full-mesh room dead. Delegating without the translation would be correct but would report
     * the *framed* size against the *room's* budget: both numbers three larger than the pair this
     * view published, for no reason the caller could see.
     */
    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        refuseIfTorn()
        // This channel is a [Seam], but its delegate is a **Room**, and `Room.sendTo` carries no
        // self-send refusal — `SeamRoom.sendTo` in fact REWRITES the address, relaying through the
        // host as `RelayDest.One(peer)` when there is one. So the Seam contract's refusal (#2428)
        // has to be made here; there is nothing under this call to inherit it from.
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        try {
            room.sendChannelTo(peer, subId, payload)
        } catch (tooLarge: PayloadTooLarge) {
            throw tooLarge.lessFraming(RoomChannel.HEADER_BYTES)
        }
    }

    /** Here, since a room that is over drops a send without a word, as [Room.broadcast] promises, and a [Seam] may not. */
    private fun refuseIfTorn() {
        if (state.value is SeamState.Torn) throw SeamTorn("the seam under the room of $selfId is torn")
    }

    /** For a member with a direct link to this device. What the host passed on from another member counts for the host. */
    override fun arrivedFrom(peer: PeerId): Long? = if (peer in peers.value) room.arrivedFrom(peer) else null

    /** The room's answer: a channel's frames wait in the room's queues, not in one of its own. */
    override suspend fun flush(timeout: Duration): FlushOutcome = room.flush(timeout)

    /** No-op — the Room owns the lifecycle. */
    override suspend fun close(reason: CloseReason) = Unit
}
