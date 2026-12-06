package us.tractat.kuilt.identity

/**
 * Who issued a [Grant], and the key whose signature it carries.
 *
 * A host issues a pass either as itself, a [Key], or as one of its persona's devices, a [Persona]:
 * then the pass is the persona's, and [signer] is the device key that signed for it. Either way the
 * grant's signature is [signer]'s, so [Grant.isSignedByIssuer] checks it against [signer].
 *
 * Whether a persona's pass is still good depends on [signer] being valid for [Persona.persona] at
 * the time it is checked; that is the checker's question, not this type's.
 *
 * Two authorities are equal when their arms and values are.
 *
 * @sample us.tractat.kuilt.identity.sampleIssuePersonaGrant
 */
public sealed interface GrantAuthority {
    /** The key that signed the grant. */
    public val signer: DidKey

    /** The host issued the pass as itself: the key that signed is the issuer. */
    public data class Key(
        override val signer: DidKey,
    ) : GrantAuthority

    /** The host issued the pass as [persona], signed by its device key [signer]. */
    public data class Persona(
        /** The persona the pass is issued in the name of. */
        public val persona: PersonaId,
        override val signer: DidKey,
    ) : GrantAuthority
}
