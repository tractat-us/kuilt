package us.tractat.kuilt.identity

/**
 * The device presenting a pass to [GrantTrust], as the host knows it: a key it has *proved* it
 * holds, and, for a device acting as a persona, that persona's graph.
 *
 * A pass to a key ([GrantSubject.Key]) is good for any presenter that proved that key. A pass to a
 * persona ([GrantSubject.Persona]) is good only for a [PersonaKey] presenter whose
 * [graph][PersonaKey.graph] is that persona's and holds the presenter's key
 * [valid][PersonaGraph.isValid]: a second phone of the same person, but not a device the persona has
 * revoked, nor any device of a retired persona.
 */
public sealed interface GrantPresenter {
    /** The key the presenter proved it holds. */
    public val key: DidKey

    /** A device presenting as itself. */
    public data class Key(
        override val key: DidKey,
    ) : GrantPresenter

    /**
     * A device presenting as one of [graph]'s persona's devices. [graph] must be one the host built
     * from statements it checked, such as its [PersonaCache]'s graph after merging the presenter's
     * proof, and never one taken from the presenter whole.
     *
     * Two of these are equal only when they name one key and the same graph instance.
     */
    public class PersonaKey(
        override val key: DidKey,
        /** The host's graph of the persona the presenter acts as. */
        public val graph: PersonaGraph,
    ) : GrantPresenter {
        override fun toString(): String = "GrantPresenter.PersonaKey(key=${key.value}, persona=${graph.persona})"
    }
}
