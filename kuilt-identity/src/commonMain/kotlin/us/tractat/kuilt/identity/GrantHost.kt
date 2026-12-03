package us.tractat.kuilt.identity

/**
 * Who a host checks passes as, for [GrantTrust]: its own device key, or a persona.
 *
 * A host that runs a room from one device trusts the passes that device's key issued, as it always
 * has: a [Key]. A host that runs a room as a persona is one face on several devices, so it trusts a
 * pass any of its devices issued in the persona's name, while that device still speaks for it: a
 * [Persona].
 */
public sealed interface GrantHost {
    /** The host trusts the passes [key] issued as itself ([GrantAuthority.Key]), and no others. */
    public data class Key(
        /** The host's own device key. */
        public val key: DidKey,
    ) : GrantHost

    /**
     * The host trusts a pass issued in [persona]'s name ([GrantAuthority.Persona]) while its signer
     * speaks for [persona] at the check: [cache]'s [graph][PersonaCache.graph] of [persona] holds the
     * signer [valid][PersonaGraph.isValid]. Read afresh on every check, so a sibling device revoked
     * since it issued a pass voids that pass at once, and a retired persona's passes are all void.
     *
     * [cache] must hold [persona]'s own graph: a host merges its persona's statements into it as it
     * does an admitted guest's. While [cache] knows nothing of [persona], no pass is trusted.
     *
     * Two of these are equal only when they name one persona and the same cache instance.
     */
    public class Persona(
        /** The persona the host speaks as. */
        public val persona: PersonaId,
        /** Where the host reads which keys speak for [persona] now. */
        public val cache: PersonaCache,
    ) : GrantHost {
        override fun toString(): String = "GrantHost.Persona(persona=$persona)"
    }
}
