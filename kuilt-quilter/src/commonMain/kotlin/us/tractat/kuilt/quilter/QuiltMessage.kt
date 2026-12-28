@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.ByteString
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector

/**
 * Wire messages exchanged between [Quilter] instances.
 *
 * [Delta] carries a lattice fragment tagged with the sender's monotonic sequence
 * number. [Ack] tells the sender that the acker has absorbed all deltas through
 * its `seq`, enabling GC of the delta buffer. [FullState] ships the entire current
 * state — on first contact with a new peer, in reply to a [FullStateRequest], and in reply to a
 * [Resend] that the state answers in fewer bytes than the deltas would.
 * [StateReply] ships it too, in answer to a [FullState] that landed behind.
 * [VectorDigest] is what the anti-entropy tick sends instead of the state: a hash of it, and what
 * its sender has seen. A recipient whose own hash differs asks for what it lacks.
 *
 * **Two layers, read two ways.** The three kinds that carry a state hold it as a byte string: the
 * state as the app's own `binaryFormat` wrote it. The message around it is always kuilt's own CBOR,
 * and a field it does not know is skipped, so a later version can add an optional one. The state is
 * read by the app's format, which refuses an unknown field unless the app says otherwise. A replica
 * that skipped part of a state would merge something else than its peers did, and never agree with
 * them again.
 *
 * **`needs`** is on those three kinds. It is the version of the state's *meaning* that a reader has
 * to know, `0` for what every build with this field knows. A [Quilter] that knows less neither reads
 * nor acks the state, and names the sender in [Quilter.peersAhead].
 */
@Serializable
public sealed class QuiltMessage {

    /**
     * A lattice delta broadcast by [sender], tagged with [sender]'s
     * monotonic per-seam sequence number. [delta] and [needs] are as [QuiltMessage] says.
     */
    @Serializable
    @SerialName("delta")
    public class Delta(
        public val sender: ReplicaId,
        public val seq: Long,
        @ByteString public val delta: ByteArray,
        public val needs: Int = 0,
    ) : QuiltMessage()

    /**
     * Acknowledgement: [acker] has absorbed all deltas from [sender] through
     * [seq], so [sender] may GC every pending delta with seq ≤ [seq].
     */
    @Serializable
    @SerialName("ack")
    public class Ack(
        public val acker: ReplicaId,
        public val sender: ReplicaId,
        public val seq: Long,
    ) : QuiltMessage()

    /**
     * The complete current state — sent once on first contact with a peer that
     * has never been seen before. The recipient absorbs it with [us.tractat.kuilt.crdt.Quilted.piece].
     * [state] and [needs] are as [QuiltMessage] says.
     *
     * [upThrough] is [sender]'s own-delta high-water: the snapshot already reflects every
     * delta [sender] has minted with `seq <= upThrough` (`0` when it has minted none).
     * The recipient fast-forwards its per-sender receive cursor past that history, drops
     * buffered inbound deltas the snapshot covers, and acks [upThrough] — without this a
     * receiver whose gap outlives the sender's GC (e.g. a late joiner) can never ack via
     * the delta path, permanently pinning the sender's pending-delta buffer.
     *
     * [collectedThrough] says that [sender] no longer has its own deltas up to that seq, so no
     * [Resend] can bring them (`0` when it has them all). A recipient that cannot read [state] needs
     * to know: it waits for a delta that [sender] still has, and stops asking for one that is gone.
     */
    @Serializable
    @SerialName("fullState")
    public class FullState(
        public val sender: ReplicaId,
        @ByteString public val state: ByteArray,
        public val upThrough: Long = 0L,
        public val needs: Int = 0,
        public val collectedThrough: Long = 0L,
    ) : QuiltMessage()

    /**
     * [sender]'s whole state, sent because a [FullState] from the recipient landed behind it
     * (#3629): [sender] already held everything that state carried, so it pushes its own back. The
     * recipient absorbs it exactly as it absorbs a [FullState] — merge, then resync its receive
     * cursor to [upThrough] — with one difference: when this state lands strictly behind the
     * recipient's in turn, the recipient answers with its digest, never with another whole state.
     * That is what stops two lagged peers that both write bouncing whole states at each other, each
     * answer landing behind the other's newest write.
     *
     * [state] and [needs] are as [QuiltMessage] says, and [collectedThrough] as [FullState] does.
     */
    @Serializable
    @SerialName("stateReply")
    public class StateReply(
        public val sender: ReplicaId,
        @ByteString public val state: ByteArray,
        public val upThrough: Long,
        public val needs: Int = 0,
        public val collectedThrough: Long = 0L,
    ) : QuiltMessage()

    /**
     * The anti-entropy digest, sent on the tick in place of the state itself (#1955, #3622): a hash
     * of [sender]'s whole state, plus what [sender] has [seen] of every replica's deltas. The
     * recipient compares [root] with its own, so a converged round costs one small frame instead of
     * the entire CRDT. On a mismatch [seen] tells a digest that is merely **stale** or **behind**
     * from one that shows something the recipient is missing.
     *
     * [root] is the hash of the state's own bytes, the ones a [FullState] carries, and of nothing
     * around them.
     *
     * [seen] is in the Quilter's own delta-sequence space, not the CRDT's dots, so it is populated
     * for a dot-less state too. Its [sender] component is the sender's own high-water, as in
     * [FullState.upThrough]; every other component is the highest contiguous seq the
     * sender has received from that replica. On a root match the recipient raises its receive
     * cursors to [seen] and acks the sender's component, because an anti-entropy round must resync
     * the recipient's cursor whether or not it ships state (#1266). On a mismatch it asks for nothing when
     * [seen] is at or below its own vector everywhere, for the missing range by [Resend] when the
     * sender's own component is ahead, and for the whole state otherwise.
     *
     * [root] is advisory, and a collision costs more than a missed heal: the recipient takes the
     * **match** branch, so it also fast-forwards its receive cursors to [seen], acks the sender's, and
     * drops buffered inbound deltas at or below them — the exact harm the mismatch branch refuses to
     * risk, inflicted here on a false match. It stays recoverable: the next state mutation on
     * either side changes both roots, and any [FullState] — from a third peer, the first-contact
     * path, or a later round whose roots then differ — re-merges the state and re-resyncs the
     * cursor. So a stall, never divergence that survives a [FullState].
     *
     * That stall is **not** bounded by the next round, though. Between two *quiescent* peers
     * neither state changes, so the same two roots collide again identically on every subsequent
     * round, in both directions; recovery needs a local mutation or a [FullState] from a third
     * peer. At 2⁻⁶⁴ per pair this is worth recording, not engineering around — but the bound is
     * "until something changes", not "one round".
     */
    @Serializable
    @SerialName("vectorDigest")
    public class VectorDigest(
        public val sender: ReplicaId,
        public val root: Long,
        public val seen: VersionVector,
    ) : QuiltMessage()

    /**
     * Sent by [requester] when a [VectorDigest] from [sender] disagreed with its own root and showed
     * something no [Resend] can bring: please ship the state. The recipient answers with a [FullState].
     *
     * Honored only when the recipient has sent [requester] a digest since the last request
     * it honored, which caps delivery at one full state per peer per anti-entropy interval —
     * exactly the pre-#1955 ceiling — and makes an unsolicited request a no-op.
     */
    @Serializable
    @SerialName("fullStateRequest")
    public class FullStateRequest(
        public val requester: ReplicaId,
        public val sender: ReplicaId,
    ) : QuiltMessage()

    /**
     * Gap retransmission request: [requester] has detected that it is missing
     * deltas from [sender] in the range [[fromSeq]..[toSeq]] inclusive.
     * [sender] should re-broadcast each buffered delta in that range, or answer with one
     * [FullState] when it no longer buffers the whole range, or when those deltas weigh more than
     * its encoded state.
     *
     * With [deltasOnly] the weight does not count: [requester] could not read [sender]'s last whole
     * state, so only the deltas can help it. Left out when false.
     */
    @Serializable
    @SerialName("resend")
    public class Resend(
        public val requester: ReplicaId,
        public val sender: ReplicaId,
        public val fromSeq: Long,
        public val toSeq: Long,
        public val deltasOnly: Boolean = false,
    ) : QuiltMessage()

    /**
     * A delivered-version-vector gossip from [sender] — [sender]'s whole-room
     * contiguous **delivered** [VersionVector] (`author → highest gap-free seq it has
     * applied`), the per-replica row of the matrix clock that decides causal stability
     * for RGA GC (ADR-003 addendum v3, #262).
     *
     * Kept **separate from [Ack]** deliberately: [Ack] is per-author progress on
     * *this* replica's own deltas and rides the delta/ack cadence; [Delivered] is a
     * cross-author whole-room snapshot gossiped on its own cadence (on local apply and
     * on the anti-entropy tick). The recipient stores it as that peer's matrix row.
     */
    @Serializable
    @SerialName("delivered")
    public class Delivered(
        public val sender: ReplicaId,
        public val vector: VersionVector,
    ) : QuiltMessage()
}
