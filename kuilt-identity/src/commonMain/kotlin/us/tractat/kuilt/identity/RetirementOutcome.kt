package us.tractat.kuilt.identity

/**
 * What retiring a persona through a [PersonaStore] did: [Retired], with what the app does next, or
 * [Refused], with nothing signed and nothing changed.
 *
 * A retirement ends a persona for good: once a host hears it, no key of the persona gets in there
 * again, and every pass the persona holds or issued is void. It completes on the device alone, with
 * no host reachable, so an app whose persona ends with a board (a bee host serves one board and ends
 * with it) retires it offline.
 *
 * @sample us.tractat.kuilt.identity.sampleRetirePersona
 */
public sealed interface RetirementOutcome {
    /**
     * The persona is retired on this device, and the passes naming it are erased.
     *
     * **A host hears the retirement only when someone shows it.** One that never does still admits a
     * device of the persona holding an unexpired pass from it (spec § *What this protects against*). So
     * show the [tombstone] to each of [hostsToTell]: a room joined as the persona carries it, since
     * the persona's statements go with every admission. A host that has admitted the persona keeps the
     * retirement even when it refuses the room that showed it.
     *
     * Read once, at the call: [hostsToTell] names passes the retirement then erases, so nothing on
     * the device can answer it again. Keep it until each host has been told. It can name one host too
     * many, as [RevocationOutcome.Revoked] says. The pass that named it may then be another persona's,
     * and stays.
     *
     * **When the retirement is kept and the call then throws, there is no [Retired], and the hosts
     * are lost**: the erase fails or the process dies, a second call is [Refused] because the persona
     * is retired, and the next [PersonaStore.open] erases the passes they would be read from. #4177
     * tracks keeping them across that.
     */
    public class Retired internal constructor(
        /** The retirement, as signed. Send it to the persona's other devices. */
        public val retirement: Retirement,
        /**
         * What a host must see to know the persona is retired: its inception, the retirement and the
         * statements that retirement stands on. This device keeps it ([PersonaStore.tombstone]) after
         * the persona is forgotten.
         */
        public val tombstone: PersonaGraph,
        /**
         * The issuer of every pass the persona held on this device, each once, in the order the key
         * store lists the passes: the hosts that may let one of its devices back in until they hear.
         * Empty when no host had let the persona in.
         */
        public val hostsToTell: List<GrantAuthority>,
        /**
         * The recovery methods recorded on this device for this persona and no other it holds
         * ([PersonaStore.recoveryMethodsServingOnly]), in `did:key` order: what the app may offer to
         * remove now that nothing needs them (spec Decided 23).
         */
        public val recoveryMethodsToOffer: List<DidKey>,
    ) : RetirementOutcome {
        init {
            require(tombstone.isRetired) { "a tombstone is a retired graph" }
        }

        override fun toString(): String =
            "RetirementOutcome.Retired(${tombstone.persona.value}, ${hostsToTell.size} hosts to tell, ${recoveryMethodsToOffer.size} recovery methods to offer)"
    }

    /**
     * Nothing was signed, and nothing changed: the persona is retired already, the signer has no
     * authority to retire it, or it commits a recovery method and a device asked
     * ([PersonaStore.retireAsRecovery] is the way). [reason] says which.
     */
    public class Refused internal constructor(public val reason: String) : RetirementOutcome {
        override fun toString(): String = "RetirementOutcome.Refused($reason)"
    }
}
