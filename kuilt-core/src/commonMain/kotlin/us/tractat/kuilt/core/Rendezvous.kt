package us.tractat.kuilt.core

/**
 * Describes the role a [Loom] peer takes when weaving a session.
 *
 * Pass to [Loom.weave] instead of calling the individual [Loom.host] /
 * [Loom.join] helpers. ADR-002.
 *
 * ## Choosing this session's peer id
 *
 * [selfId] picks the [PeerId] the woven [Seam] presents, for this session only. One loom can then
 * weave a session as one identity and the next as another, with no second loom and nothing on the
 * first torn down; a room joined as two different personas is the case it exists for.
 *
 * `null` means the loom's own identity: the `selfId` it was built with, or the one it mints. A
 * non-null value is a promise every loom keeps, not a hint: the seam's [Seam.selfId] is that value,
 * and the far side sees frames from it under that id. A loom that cannot keep it does not take
 * the id quietly and present another. `SeamConformanceSuite` holds every fabric to it.
 */
public sealed interface Rendezvous {
    /** The peer id the woven [Seam] presents, or `null` for the loom's own. See [Rendezvous]. */
    public val selfId: PeerId?

    /** Host / start a new session. */
    public data class New(
        public val pattern: Pattern,
        override val selfId: PeerId? = null,
    ) : Rendezvous {
        init {
            requireUsableSelfId(selfId)
        }
    }

    /** Join an existing session by its advertisement. */
    public data class Existing(
        public val tag: Tag,
        override val selfId: PeerId? = null,
    ) : Rendezvous {
        init {
            requireUsableSelfId(selfId)
        }
    }
}

/**
 * A chosen id is a non-blank one. Refused here, on the type, so no loom meets a blank id it must
 * then either present (a peer with no name) or decline (which the contract gives it no way to do).
 */
private fun requireUsableSelfId(selfId: PeerId?) {
    require(selfId == null || selfId.value.isNotBlank()) { "a chosen peer id must not be blank" }
}

/**
 * This rendezvous with [selfId] chosen in place of whatever it carried. For a loom that weaves
 * another loom on the caller's behalf, such as a multiplexer's base or a composite's plies.
 */
public fun Rendezvous.withSelfId(selfId: PeerId?): Rendezvous = when (this) {
    is Rendezvous.New -> copy(selfId = selfId)
    is Rendezvous.Existing -> copy(selfId = selfId)
}
