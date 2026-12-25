package us.tractat.kuilt.identity

/**
 * A host's signed word that something happened to one member of its room: it left, its link went quiet, or
 * it is back (#4426). Every other member checks it before it changes its roster. A member that was
 * replaced by another process of its own device is told so with one too, in a notice or in the refusal of
 * its next Hello.
 *
 * It names the [admission] it is about, and its own [number] among the host's notices of that admission.
 * So one about an earlier stay of the same peer id says nothing of this one, and an old "paused" shown
 * after the "unpaused" is seen to be old. What a member concludes from the two is not this type's to say.
 *
 * Its [wire] form is the layout below, then a signer list of one, as a [HostWelcomeV3]'s is. The signer
 * must be [hostKey].
 *
 * ```
 * Layout tag "kuilt/member-notice", version 1, eight fields in this order:
 *   room id (UTF-8) ‖ host key (33-byte compressed point) ‖
 *   run (16 bytes) ‖ admission (8 bytes, from 1) ‖ peer id (UTF-8) ‖
 *   notice number (4 bytes, from 1) ‖ kind (1 byte) ‖ detail
 *     kind 0x01 left: detail empty
 *     kind 0x02 left, its window ran out: detail empty
 *     kind 0x03 superseded: the successor's peer id (UTF-8)
 *     kind 0x04 paused: the deadline (8 bytes, epoch milliseconds on the host's clock)
 *     kind 0x05 unpaused: detail empty
 * then the signer list.
 * ```
 *
 * Nothing sends one yet: it is part of the wire change for #4425 and #4426.
 *
 * [decode] reads the form only; [isSignedByHost] checks the signature. Neither says whether [hostKey] is
 * the host of the room a member is in: that is the member's to check, against the key its host proved.
 */
@IdentityInternalApi
public class HostMemberNotice private constructor(
    private val signed: SoleSigned,
    /** The room it happened in. */
    public val roomId: String,
    /** The admission it happened to. */
    public val admission: AdmissionId,
    /** The peer id that admission sits under. */
    public val peerId: String,
    /** Which of the host's notices about [admission] this is, from 1. */
    public val number: Int,
    /** What happened. */
    public val news: News,
) {
    /** What a host says happened to a member. */
    public sealed interface News {
        /** It said goodbye. */
        public data object Left : News

        /** Its link was gone longer than the host holds a seat. */
        public data object Expired : News

        /** Another process of its device took its seat, and sits under the peer id [by]. */
        public data class Superseded(public val by: String) : News

        /** Its link is gone, and its seat is held until [untilEpochMillis] on the host's clock. */
        public data class Paused(public val untilEpochMillis: Long) : News

        /** Its link is back. */
        public data object Unpaused : News
    }

    /** The key the host signed this with. */
    public val hostKey: DidKey get() = signed.signature.signer

    /** The layout followed by the signer list: what is sent. A copy. */
    public val wire: ByteArray get() = signed.wire

    /**
     * Whether the signature is [hostKey]'s over the layout, checked in [scheme]. `false`, never a throw,
     * for a bad one, a [hostKey] whose point is not on the curve, or a signature of a kind no host signs
     * with.
     *
     * @throws IllegalStateException when [scheme] cannot run on this platform at all.
     */
    public suspend fun isSignedByHost(scheme: KeyScheme): Boolean = signed.isSigned(scheme)

    override fun equals(other: Any?): Boolean = other is HostMemberNotice && signed == other.signed

    override fun hashCode(): Int = signed.hashCode()

    override fun toString(): String =
        "HostMemberNotice(roomId=$roomId, hostKey=${hostKey.value}, admission=$admission, peerId=$peerId, number=$number, news=$news)"

    public companion object {
        private const val ROOM_FIELD = 0
        private const val HOST_KEY_FIELD = 1
        private const val RUN_FIELD = 2
        private const val ADMISSION_FIELD = 3
        private const val PEER_FIELD = 4
        private const val NUMBER_FIELD = 5
        private const val KIND_FIELD = 6
        private const val DETAIL_FIELD = 7
        private val FORM = SoleSigned.Form("kuilt/member-notice", version = 1, fieldCount = 8, signerField = HOST_KEY_FIELD)

        private const val LEFT: Byte = 0x01
        private const val EXPIRED: Byte = 0x02
        private const val SUPERSEDED: Byte = 0x03
        private const val PAUSED: Byte = 0x04
        private const val UNPAUSED: Byte = 0x05

        /**
         * The notice [host] signs that [news] happened to [admission], seated in [roomId] under [peerId],
         * as its [number]th about that admission.
         *
         * @throws IllegalArgumentException when [number] is less than 1, or a text field cannot be signed
         *   (an unpaired surrogate, or longer than a layout field).
         * @throws IllegalStateException when [host] cannot sign here, or returns a signature that is not
         *   64 bytes.
         */
        public suspend fun sign(
            host: DeviceKey,
            roomId: String,
            admission: AdmissionId,
            peerId: String,
            number: Int,
            news: News,
        ): HostMemberNotice {
            require(number >= 1) { "an admission's notices count from 1, not $number" }
            val (kind, detail) = encode(news)
            val fields = listOf(
                StatementCodec.text(roomId),
                StatementCodec.key(host.id),
                admission.run.bytes,
                StatementCodec.int64(admission.number),
                StatementCodec.text(peerId),
                StatementCodec.int32(number),
                byteArrayOf(kind),
                detail,
            )
            return checkNotNull(of(FORM.sign(host, fields))) { "kuilt-identity: a member notice just signed does not decode" }
        }

        /**
         * The notice [wire] holds, or `null` when it is not exactly what [sign] writes: this tag and
         * version, every field in its form, a kind this build knows with that kind's detail, and one
         * well-formed signature by the host key the layout names. Does not check the signature: that is
         * [isSignedByHost]. Never throws.
         */
        public fun decode(wire: ByteArray): HostMemberNotice? = FORM.readOrNull(wire)?.let(::of)

        private fun of(signed: SoleSigned): HostMemberNotice? {
            val fields = signed.fields
            return HostMemberNotice(
                signed = signed,
                roomId = StatementCodec.textOrNull(fields[ROOM_FIELD]) ?: return null,
                admission = AdmissionId.ofOrNull(fields[RUN_FIELD], fields[ADMISSION_FIELD]) ?: return null,
                peerId = StatementCodec.textOrNull(fields[PEER_FIELD]) ?: return null,
                number = StatementCodec.int32OrNull(fields[NUMBER_FIELD])?.takeIf { it >= 1 } ?: return null,
                news = newsOrNull(fields[KIND_FIELD], fields[DETAIL_FIELD]) ?: return null,
            )
        }

        private fun encode(news: News): Pair<Byte, ByteArray> = when (news) {
            News.Left -> LEFT to ByteArray(0)
            News.Expired -> EXPIRED to ByteArray(0)
            is News.Superseded -> SUPERSEDED to StatementCodec.text(news.by)
            is News.Paused -> PAUSED to StatementCodec.time(news.untilEpochMillis)
            News.Unpaused -> UNPAUSED to ByteArray(0)
        }

        private fun newsOrNull(kind: ByteArray, detail: ByteArray): News? = when (kind.singleOrNull()) {
            LEFT -> News.Left.takeIf { detail.isEmpty() }
            EXPIRED -> News.Expired.takeIf { detail.isEmpty() }
            SUPERSEDED -> StatementCodec.textOrNull(detail)?.let(News::Superseded)
            PAUSED -> StatementCodec.timeOrNull(detail)?.let(News::Paused)
            UNPAUSED -> News.Unpaused.takeIf { detail.isEmpty() }
            else -> null
        }
    }
}
