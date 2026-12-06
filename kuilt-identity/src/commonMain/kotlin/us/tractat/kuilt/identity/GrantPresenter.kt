package us.tractat.kuilt.identity

/**
 * The device presenting a pass to [GrantTrust]: a key it has *proved* it holds, and the persona it
 * presents as, if any.
 *
 * A pass to a key ([GrantSubject.Key]) is good for any presenter that proved that key. A pass to a
 * persona ([GrantSubject.Persona]) is good only for a [PersonaKey] presenting as that persona, and
 * only while the host's own [PersonaCache] ([GrantTrust.personas]) holds the key
 * [valid][PersonaGraph.isValid] for it at the check: a second phone of the same person, but not a
 * device the persona has revoked, nor any device of a retired persona.
 *
 * A presenter carries no graph. Whether its key speaks for the persona is never the presenter's
 * word, nor a graph read once when it said `Hello` and remembered: a revocation that reached the host
 * in between would be missed, and the thief let in.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaGrantTrust
 */
public sealed interface GrantPresenter {
    /** The key the presenter proved it holds. */
    public val key: DidKey

    /** A device presenting as itself. */
    public data class Key(
        override val key: DidKey,
    ) : GrantPresenter

    /** A device presenting as one of [persona]'s devices. */
    public data class PersonaKey(
        override val key: DidKey,
        /** The persona the device presents as. */
        public val persona: PersonaId,
    ) : GrantPresenter
}
