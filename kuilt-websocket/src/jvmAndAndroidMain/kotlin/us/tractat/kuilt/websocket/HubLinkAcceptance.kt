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
 * One frame from a link, read once by a hub's session-aware accept before the link is emitted: the
 * whole of the link a decision may see beyond its request, so a decision cannot read on into the
 * frames the mesh owns.
 *
 * **Read it only before the accept answers.** A second [read] throws, which stops a decision
 * reading on, but nothing stops an accept that kept this reader and calls it for the first time
 * after answering: that read races the mesh's own collector for the same frames, and whichever
 * wins takes the frame from the other.
 */
public fun interface HubFirstFrame {
    /**
     * The link's first binary frame, waiting as long as it takes; `null` when the link closed first,
     * its first frame was not binary, or Ktor refused it as longer than the session's frame limit.
     * Read it at most once.
     */
    public suspend fun read(): ByteArray?
}
