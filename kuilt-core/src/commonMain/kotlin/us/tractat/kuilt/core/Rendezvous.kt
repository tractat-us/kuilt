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
 * non-null value is meant as a promise, not a hint: the seam's [Seam.selfId] is that value, and the
 * far side sees frames from it under that id. A loom that keeps it does not take the id quietly
 * and present another.
 *
 * A host chooses its id as a [ChosenHostId], which also says what a client too old to read a chosen
 * id is told. A joiner chooses a bare id: it has no old clients to refuse.
 *
 * **Every fabric keeps it except Multipeer (#4187).** A Multipeer joiner invites from the browser
 * that discovered its host, and that browser carries the loom's own id, so a Multipeer seam still
 * presents its own id. That module is being removed rather than moved; Network.framework replaces
 * it. `SeamConformanceSuite.chosenSelfIdIsHonouredAtBothEnds` holds every other fabric's harness
 * to the promise at both ends.
 */
public sealed interface Rendezvous {
    /** The peer id the woven [Seam] presents, or `null` for the loom's own. See [Rendezvous]. */
    public val selfId: PeerId?

    /**
     * Host / start a new session, as [chosenId] when it chooses one.
     *
     * [selfId] is [chosenId]'s id. A host that chooses an id also says what a client too old to read
     * it is told ([ChosenHostId.oldClients]), so a chosen id cannot be passed without that choice.
     */
    public data class New(
        public val pattern: Pattern,
        public val chosenId: ChosenHostId?,
    ) : Rendezvous {
        /**
         * Host as the loom's own identity. Kept as its own constructor so callers compiled before a
         * chosen id existed, and Java callers, still link.
         */
        public constructor(pattern: Pattern) : this(pattern, null)

        override val selfId: PeerId? get() = chosenId?.id
    }

    /** Join an existing session by its advertisement. */
    public data class Existing(
        public val tag: Tag,
        override val selfId: PeerId? = null,
    ) : Rendezvous {
        /** Join as the loom's own identity. Kept for the same reason as [New]'s one-argument form. */
        public constructor(tag: Tag) : this(tag, null)

        init {
            requireUsableSelfId(selfId)
        }
    }
}

/**
 * The id a host chooses to present ([id]), and what it tells a client too old to read a chosen id
 * ([oldClients]). There is no default for the second: whoever chooses an id also decides what an old
 * client hears, so the decision is never made by omission.
 *
 * Only one loom has such clients today. A [MuxServerLoom] room hosted as a chosen id refuses a spoke
 * whose link has not said it reads a room's id, a client older than protocol 16 among them, and on
 * [OldClients.Refuse] sends it the payload. Every other loom carries the value and ignores it: its
 * far side learns the id it presents from the link's own handshake, so it has no old client to refuse.
 *
 * @throws IllegalArgumentException if [id] is blank: a peer with no name, which no loom could present.
 */
public data class ChosenHostId(
    public val id: PeerId,
    public val oldClients: OldClients,
) {
    init {
        requireUsableSelfId(id)
    }

    /** What a host tells a client that cannot read the id it chose. */
    public sealed interface OldClients {
        /**
         * Send [payload], once, on the session's own channel, so the client fails promptly rather
         * than waiting out a deadline. The bytes are the caller's: the loom does not read them.
         * Compared by content.
         *
         * @throws IllegalArgumentException if [payload] is empty: a refusal that says nothing is
         *   [TellNothing].
         */
        public class Refuse(payload: ByteArray) : OldClients {
            private val bytes: ByteArray = payload.copyOf()

            init {
                require(bytes.isNotEmpty()) { "a refusal says something; say nothing with TellNothing" }
            }

            /** The bytes an old client is sent. A fresh copy on every read. */
            public val payload: ByteArray get() = bytes.copyOf()

            override fun equals(other: Any?): Boolean = other is Refuse && bytes.contentEquals(other.bytes)

            override fun hashCode(): Int = bytes.contentHashCode()

            override fun toString(): String = "Refuse(${bytes.size} bytes)"
        }

        /**
         * Tell an old client nothing: it is refused silently and waits out its own deadline. For a
         * session no old client dials, such as a multiplexer's base link, which is never a hub room.
         */
        public data object TellNothing : OldClients
    }
}

/**
 * This rendezvous with its chosen id renamed by [rename], keeping what a host tells old clients. A
 * rendezvous choosing no id is returned as it is. For a loom that weaves other looms on the caller's
 * behalf as ids derived from the caller's, as a composite's plies are.
 */
internal fun Rendezvous.renameChosenId(rename: (PeerId) -> PeerId): Rendezvous = when (this) {
    is Rendezvous.New -> chosenId?.let { copy(chosenId = it.copy(id = rename(it.id))) } ?: this
    is Rendezvous.Existing -> selfId?.let { copy(selfId = rename(it)) } ?: this
}

/**
 * A chosen id is a non-blank one. Refused here, on the type, so no loom meets a blank id it must
 * then either present (a peer with no name) or decline (which the contract gives it no way to do).
 */
private fun requireUsableSelfId(selfId: PeerId?) {
    require(selfId == null || selfId.value.isNotBlank()) { "a chosen peer id must not be blank" }
}
