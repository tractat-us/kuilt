package us.tractat.kuilt.identity

/**
 * Who a [Grant] lets back in: one key, or every device of one persona.
 *
 * A pass to a [Key] is the pass kuilt has always issued: the device holding that key may come back.
 * A pass to a [Persona] names a person's face rather than a device, so any device that is valid for
 * that persona when it returns may come back on it, a second phone included.
 *
 * The subject names a key or a persona, never the device that holds the key: a host may hold a key on
 * someone else's behalf, and the pass still names the key.
 *
 * Two subjects are equal when their arms and values are.
 *
 * @sample us.tractat.kuilt.identity.sampleIssuePersonaGrant
 */
public sealed interface GrantSubject {
    /** The device holding [key] may come back. */
    public data class Key(
        /** The key the returning device must prove it holds. */
        public val key: DidKey,
    ) : GrantSubject

    /** Any device valid for [persona] when it returns may come back. */
    public data class Persona(
        /** The persona whose devices the pass lets back in. */
        public val persona: PersonaId,
    ) : GrantSubject
}
