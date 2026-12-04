package us.tractat.kuilt.websocket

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

    /**
     * The statements in the persona graph frame came to more than the hub reads. A frame longer than
     * the graph frame's own bound is refused earlier, by the WebSocket's frame limit, with 1009.
     */
    GraphTooLarge(4413, "persona graph frame too large"),

    /**
     * The hub is too busy to decide the link: its graph frame came, but the hub, judging as many
     * persona claims as it judges at once, did not take it up before its wait ran out; or the hub
     * holds as many spent proof nonces as it can and refused to spend this proof's. Nothing about the
     * device was judged, so the same dial may pass later. Back off before dialling again.
     */
    Busy(4503, "hub busy, back off"),
    ;

    public companion object {
        /** The code [code] names on the wire, or `null` when it is none of these. */
        public fun fromCode(code: Short): HubCloseCode? = entries.firstOrNull { it.code == code }
    }
}
