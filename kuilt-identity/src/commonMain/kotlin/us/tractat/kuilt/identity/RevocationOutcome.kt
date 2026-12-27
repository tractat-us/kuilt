package us.tractat.kuilt.identity

/**
 * What revoking a key through a [PersonaStore] did: [Revoked], with the hosts to tell, or [Refused],
 * with nothing kept.
 *
 * A revocation reaches a host only when one of the persona's devices shows it there: the person's
 * devices carry it, and no server announces it. A host that never hears it admits the revoked key
 * until the key's pass from it runs out, so **the pass lifetime is the ceiling** on how long a
 * revoked key stays admitted at a host the person never rejoins, and the app picks short terms.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaWrites
 */
public sealed interface RevocationOutcome {
    /**
     * The revocation is signed and kept on this device.
     *
     * **A host hears the revocation only when someone shows it.** Rejoin each of [hostsToTell] as
     * the persona: the admission carries the persona's statements, this revocation among them, and
     * from then on the host turns the revoked key away.
     *
     * [hostsToTell] can name only the hosts this device holds passes from. A host that only the
     * revoked device visited is not among them, since its pass lives on that device (a lost phone's,
     * say); nothing on this device can name it, and there the pass lifetime is the only bound.
     *
     * It can also name one host too many. When another persona's key does not read back on this device,
     * a pass to a key both personas' graphs name may be that other persona's, and its host is named
     * anyway. Rejoining there shows it a persona it never let in, and tells it that both personas are on one
     * device. An app that must keep them apart asks the person before rejoining.
     */
    public class Revoked internal constructor(
        /** The revocation, as signed. Send it to the persona's other devices. */
        public val revocation: Revocation,
        /**
         * The issuer of every pass the persona held on this device when the revocation was asked
         * for, each once, in the order the key store lists the passes: the hosts that let the
         * persona in and may still let the revoked key in until they hear. Empty when no host had
         * let the persona in from this device.
         */
        public val hostsToTell: List<GrantAuthority>,
    ) : RevocationOutcome {
        override fun toString(): String = "RevocationOutcome.Revoked(${revocation.key.value}, ${hostsToTell.size} hosts to tell)"
    }

    /**
     * Nothing that counts was signed, and nothing was kept, for [reason], which says what to do
     * differently. No host needs telling.
     */
    public class Refused internal constructor(public val reason: String) : RevocationOutcome {
        override fun toString(): String = "RevocationOutcome.Refused($reason)"
    }
}
