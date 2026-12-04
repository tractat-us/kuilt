package us.tractat.kuilt.websocket

import us.tractat.kuilt.core.Principal

/**
 * What a hub decided about a link it accepted, once it read whatever the link had to show: put
 * [Attest]'s principal on it, let it through [Unattested], or [Close] it with a code.
 *
 * A [KtorConnectionSource] built with a session-aware accept emits the link for the first two and
 * never for [Close]. [Unattested] is not a refusal: a hub whose `LinkAdmission` wants a principal
 * refuses the link there, and one that admits every link admits it.
 */
public sealed interface HubLinkAcceptance {
    /** Emit the link carrying [principal]. */
    public data class Attest(
        /** The principal the link carries onto the hub's roster. */
        public val principal: Principal,
    ) : HubLinkAcceptance

    /** Emit the link carrying no principal. */
    public data object Unattested : HubLinkAcceptance

    /** Close the link with [code] and emit nothing. */
    public data class Close(
        /** The close code and reason the link is closed with. */
        public val code: HubCloseCode,
    ) : HubLinkAcceptance
}

/**
 * The WebSocket close codes a hub closes a link with before emitting it, each in the range
 * RFC 6455 leaves to applications (4000 to 4999). A dialler reads [code] off the close frame; the
 * [reason] is for a person reading a log.
 *
 * The codes are wire values: each is fixed for good, and a new refusal takes a new code.
 */
public enum class HubCloseCode(
    /** The close code on the wire. */
    public val code: Short,
    /** The close frame's reason text: short, and the same every time. */
    public val reason: String,
) {
    /** The persona graph frame was not a canonical CBOR array of non-empty byte strings, or not a binary frame at all. */
    GraphMalformed(4400, "persona graph frame malformed"),

    /** The persona graph did not hold the proven key valid for the persona its proof named. */
    PersonaUnproven(4403, "persona not proven for this key"),

    /** No persona graph frame arrived within the hub's wait. */
    GraphTimeout(4408, "no persona graph frame in time"),

    /** The persona graph frame, or the statements in it, came to more than the hub reads. */
    GraphTooLarge(4413, "persona graph frame too large"),
    ;

    public companion object {
        /** The code [code] names on the wire, or `null` when it is none of these. */
        public fun fromCode(code: Short): HubCloseCode? = entries.firstOrNull { it.code == code }
    }
}

/**
 * One frame from a link, read once by a hub's session-aware accept before the link is emitted: the
 * whole of the link a decision may see beyond its request, so a decision cannot read on into the
 * frames the mesh owns.
 */
public fun interface HubFirstFrame {
    /**
     * The link's first binary frame, waiting as long as it takes; `null` when the link closed first
     * or its first frame was not binary. Read it at most once.
     */
    public suspend fun read(): ByteArray?
}
