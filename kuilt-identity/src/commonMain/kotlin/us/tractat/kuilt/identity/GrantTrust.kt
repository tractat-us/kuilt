package us.tractat.kuilt.identity

/**
 * What a host makes of a [Grant] a device presents: good here and now, or the first reason it is not.
 *
 * Only [Valid] lets the device back in without being vetted. Every other verdict means the device is
 * treated as a newcomer, and which one tells the host why.
 */
public sealed interface GrantVerdict {
    /**
     * Issued by this host, signed by it, to this device or its persona, for this room, not revoked,
     * not dated ahead, not expired.
     */
    public data object Valid : GrantVerdict

    /**
     * Issued by someone this host does not trust now. A grant is good only with the host that issued
     * it: after a host change, a returning device's old pass is this, and the device goes through
     * ordinary admission. A host hosting as a persona also answers this for a pass its persona issued
     * from a device that no longer speaks for it: revoked since, or the persona retired.
     */
    public data object UntrustedIssuer : GrantVerdict

    /** Names a trusted issuer, but the signature is not that issuer's signer's over these exact terms. */
    public data object BadSignature : GrantVerdict

    /**
     * A good grant, but not for this presenter: its subject is not the key the presenter proved it
     * holds, nor a persona that key speaks for now.
     */
    public data object WrongSubject : GrantVerdict

    /** A good grant for another room this host runs: a [GrantScope.Room] whose id is not this room's. */
    public data object WrongScope : GrantVerdict

    /** Issued before the host revoked its subject, a key or a persona, or, on a pass to a persona, the presenting key: see [RevocationList]. */
    public data object Revoked : GrantVerdict

    /**
     * Dated in the future: its [Grant.issuedAt] is more than [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS]
     * past the time it was checked at. The issuing clock ran ahead when it issued the pass, or has
     * since been set back. The pass is refused rather than trusted, and the device goes through
     * ordinary admission, which the host's policy may refuse.
     *
     * The fresh pass ordinary admission hands the device replaces the bad one, although it is older:
     * a room keeps the pass on its `Welcome` with [DeviceKeyStore.keepFreshGrant], which gives up a
     * held grant dated beyond this allowance past it (#3221).
     */
    public data object NotYetValid : GrantVerdict

    /** Past its [Grant.notAfter]. */
    public data object Expired : GrantVerdict

    /**
     * Good otherwise, but given to an agent on its person's delegation ([Grant.basis]), and the check was
     * not told of a good one from that person for the same scopes. Shown again beside one, it is [Valid].
     */
    public data object DelegationNotShown : GrantVerdict
}

/**
 * Decides whether a presented [Grant] lets a device back into this host's room now.
 *
 * A device that comes back shows the pass the host gave it. Before letting it skip vetting, the host
 * checks that the pass is its own ([host] issued and signed it), that it names the device presenting
 * it or that device's persona, that it is for this room, that its subject was not revoked since
 * ([revocations]), that it is not dated in the future, and that it has not run out. [verify] answers
 * with the first check that fails, in that order, or [GrantVerdict.Valid]:
 *
 * 1. [GrantVerdict.UntrustedIssuer] — [Grant.issuer] is not [host]. A [GrantHost.Key] trusts only
 *    [GrantAuthority.Key] of its key, so a pass issued in a persona's name is untrusted there. A
 *    [GrantHost.Persona] trusts only [GrantAuthority.Persona] of its persona, and only while the
 *    signer is [valid][PersonaGraph.isValid] in [personas]' graph of that persona: a pass a sibling
 *    issued before the persona revoked it, or before the persona retired, is untrusted, and so is
 *    every pass while [personas] holds no graph of the persona.
 * 2. [GrantVerdict.BadSignature] — the signature is not the issuer's [signer][GrantAuthority.signer]'s
 *    over the grant's terms.
 * 3. [GrantVerdict.WrongSubject] — [Grant.subject] does not name the presenter. A [GrantSubject.Key]
 *    names a presenter that proved that key. A [GrantSubject.Persona] names only a
 *    [GrantPresenter.PersonaKey] presenting as that persona, whose key [personas]' graph of the
 *    persona holds valid at this check.
 * 4. [GrantVerdict.WrongScope] — a [GrantScope.Room] for another room id.
 *    [GrantScope.AnyRoomOfIssuer] is good in every room [host] hosts.
 * 5. [GrantVerdict.Revoked] — [Grant.issuedAt] is before the [subject][Grant.subject]'s
 *    [RevocationList.notBefore], whether that subject is a key or a persona. For a pass to a persona,
 *    also before the cutoff of the presenter's own key: a host that revokes one of a guest's devices
 *    stops that device returning on the guest's persona pass, while the guest's other devices still
 *    can. This is the conservative reading of the spec, failing closed until it is ruled on.
 * 6. [GrantVerdict.NotYetValid] — [Grant.issuedAt] is more than [CLOCK_SKEW_ALLOWANCE_MILLIS] past
 *    `now`. A grant dated up to the allowance ahead is accepted, so a clock nudged back a little
 *    between issuing and checking, or a sibling device's clock a little ahead, does not turn a good
 *    pass away.
 * 7. [GrantVerdict.Expired] — `now` is at or past [Grant.notAfter]. A grant with
 *    [Grant.NO_EXPIRY] never expires, not even at `now = Long.MAX_VALUE`.
 *
 * 8. [GrantVerdict.DelegationNotShown] — [Grant.basis] is not `null`, and is not the `basis` the caller
 *    passed: the pass was given to an agent on its person's delegation, and no matching one is good now.
 *    A caller that checks no delegations passes none, and so refuses every such pass.
 *
 * Checks 6 and 7 are the two ends of the span a grant is good for, and no grant meets both: its
 * [Grant.notAfter] is always after its [Grant.issuedAt], so a grant dated after `now` has not run out.
 *
 * A future-dated grant is refused because of what it does to a revocation. A pass issued while the
 * host's clock ran a year ahead carries an [Grant.issuedAt] a year out. Once the clock is corrected,
 * `revoke(subject, now + 1)` sets a cutoff before that date and does not void the pass. Refusing it
 * as [GrantVerdict.NotYetValid] stops the device returning on it until the clock nears its date.
 * From then on it is good again, so a host that must void such a pass for good still picks a cutoff
 * past the latest [Grant.issuedAt] it gave the device.
 *
 * The only trusted issuer is the host itself. So losing the host's key, or its persona, is the safe
 * direction: every grant the host ever issued becomes [GrantVerdict.UntrustedIssuer], and those
 * devices are vetted again. Losing the revocations is the dangerous one, since revoked devices come
 * back on their old passes.
 *
 * [verify] reads no clock and keeps no state of its own: given the same grant, presenter, room, time,
 * revocations and persona graphs it gives the same verdict. It reads [revocations] and [personas] as
 * they are at the call, never a graph a caller hands it, so a revocation that reaches the host between
 * a device's `Hello` and its check still refuses it.
 *
 * @property host Who the verifying host checks as: its own key, or its persona. A room builds this
 *   from its own device key, so the key that issues grants and the key that checks them cannot differ.
 * @property revocations The host's revocations, consulted on every [verify].
 * @property personas The host's own [PersonaCache], consulted on every [verify] for which keys speak
 *   for a persona now: its own persona's, for a [GrantHost.Persona], and a guest's, for a pass to a
 *   persona. The [DidKey] constructors hold an empty one, so a host built with them trusts no persona
 *   pass, and a pass to a persona is [GrantVerdict.WrongSubject] there.
 * @param scheme The scheme the signature is checked in: the room's own [DeviceKeyStore.keyScheme].
 *   The constructors without one check in [KeyScheme.P256].
 * @sample us.tractat.kuilt.identity.sampleGrantTrust
 * @sample us.tractat.kuilt.identity.samplePersonaGrantTrust
 */
public class GrantTrust @IdentityInternalApi constructor(
    public val host: GrantHost,
    public val revocations: RevocationList,
    public val personas: PersonaCache,
    private val scheme: KeyScheme,
) {
    /** A trust that checks signatures in [KeyScheme.P256]: ECDSA through the platform's provider. */
    public constructor(host: GrantHost, revocations: RevocationList, personas: PersonaCache) :
        this(host, revocations, personas, KeyScheme.P256)

    /**
     * A host checking as its own key [hostKey], [GrantHost.Key] of it, in [scheme], knowing no
     * persona: it trusts key passes alone.
     */
    @IdentityInternalApi
    public constructor(hostKey: DidKey, revocations: RevocationList, scheme: KeyScheme) :
        this(GrantHost.Key(hostKey), revocations, PersonaCache.inMemory(bound = 1, scheme), scheme)

    /** A host checking as its own key [hostKey], in [KeyScheme.P256], knowing no persona: it trusts key passes alone. */
    public constructor(hostKey: DidKey, revocations: RevocationList) : this(hostKey, revocations, KeyScheme.P256)

    /**
     * The verdict on [grant], presented by [presenter], to the room [roomId], at [now] in epoch
     * milliseconds. [presenter]'s key must be one it has *proved* it holds, not one it merely claims.
     * [basis] is the delegation the presenter showed beside it, once a [DelegationTrust] found it
     * [DelegationVerdict.Valid] at the same [now], or `null` for none. It matters only to a grant with a
     * [Grant.basis]: a grant given to its subject as itself is good with one or without, and whether to
     * let the presenter in as that person's agent is then the caller's question.
     *
     * Never throws on a bad grant: every defect is a verdict. It throws [IllegalStateException] only
     * when this platform's cryptographic provider cannot run at all.
     */
    public suspend fun verify(grant: Grant, presenter: GrantPresenter, roomId: String, now: Long, basis: GrantBasis?): GrantVerdict = when {
        !trustsIssuer(grant.issuer) -> GrantVerdict.UntrustedIssuer
        !grant.isSignedByIssuer(scheme) -> GrantVerdict.BadSignature
        !grant.subject.names(presenter) -> GrantVerdict.WrongSubject
        !grant.scope.covers(roomId) -> GrantVerdict.WrongScope
        grant.isRevokedFor(presenter) -> GrantVerdict.Revoked
        grant.isPostDatedAt(now) -> GrantVerdict.NotYetValid
        grant.isExpiredAt(now) -> GrantVerdict.Expired
        grant.basis != null && grant.basis != basis -> GrantVerdict.DelegationNotShown
        else -> GrantVerdict.Valid
    }

    /**
     * [verify] told of no delegation: a grant given on one ([Grant.basis]) is
     * [GrantVerdict.DelegationNotShown].
     */
    public suspend fun verify(grant: Grant, presenter: GrantPresenter, roomId: String, now: Long): GrantVerdict =
        verify(grant, presenter, roomId, now, basis = null)

    /** [verify] for a device presenting as itself, with the key [subject] it proved it holds: [GrantPresenter.Key]. */
    public suspend fun verify(grant: Grant, subject: DidKey, roomId: String, now: Long): GrantVerdict =
        verify(grant, GrantPresenter.Key(subject), roomId, now)

    override fun toString(): String = "GrantTrust(host=$host)"

    /**
     * Whether [issuer] is [host] now. For a persona, the signer must speak for it in [personas] this
     * instant: [PersonaGraph.isValid], never [PersonaGraph.hasAuthorityAsDevice], which a revoked device
     * keeps in its own context.
     */
    private fun trustsIssuer(issuer: GrantAuthority): Boolean = when (val host = host) {
        is GrantHost.Key -> issuer == GrantAuthority.Key(host.key)
        is GrantHost.Persona -> issuer is GrantAuthority.Persona &&
            issuer.persona == host.persona &&
            speaksFor(host.persona, issuer.signer)
    }

    /** Whether this subject names [presenter]: its proved key, or the persona it presents as, which that key speaks for now. */
    private fun GrantSubject.names(presenter: GrantPresenter): Boolean = when (this) {
        is GrantSubject.Key -> key == presenter.key
        is GrantSubject.Persona -> presenter is GrantPresenter.PersonaKey &&
            presenter.persona == persona &&
            speaksFor(persona, presenter.key)
    }

    /** Whether [key] speaks for [persona] now in [personas]: false for a persona it does not hold. */
    private fun speaksFor(persona: PersonaId, key: DidKey): Boolean = personas.graph(persona)?.isValid(key) == true

    /** Whether a grant in this scope, already known to be [host]'s, is good in the room [roomId]. */
    private fun GrantScope.covers(roomId: String): Boolean = when (this) {
        is GrantScope.Room -> this.roomId == roomId
        GrantScope.AnyRoomOfIssuer -> true
    }

    /**
     * Whether this grant was issued before its subject's cutoff, a key's or a persona's, or, for a
     * pass to a persona, before the cutoff of [presenter]'s own key.
     */
    private fun Grant.isRevokedFor(presenter: GrantPresenter): Boolean {
        val keyCutoff = if (subject is GrantSubject.Persona) revocations.notBefore(GrantSubject.Key(presenter.key)) else null
        return listOfNotNull(revocations.notBefore(subject), keyCutoff).any { issuedAt < it }
    }

    /** Whether this grant is dated more than the allowance past [now]. */
    private fun Grant.isPostDatedAt(now: Long): Boolean = isPostDated(issuedAt, now)

    private fun Grant.isExpiredAt(now: Long): Boolean = notAfter != Grant.NO_EXPIRY && now >= notAfter

    public companion object {
        /**
         * How far past `now`, in milliseconds, a grant's [Grant.issuedAt] may lie and still be
         * accepted: five minutes. One millisecond further and [verify] answers
         * [GrantVerdict.NotYetValid].
         *
         * A host hosting as its key checks only grants it issued itself, so the one clock in play is
         * its own, read twice: when it issued the pass and when the pass comes back. Between the two
         * a time sync can set that clock back, usually by well under a second, and on a device left
         * unsynced for weeks by a minute or two. A host hosting as a persona also checks passes its
         * sibling devices issued, each dated by that device's clock, so two clocks are in play, and
         * the same five minutes covers the drift between them. A pass dated further ahead was issued
         * while a clock was badly wrong, and is refused until its date comes near.
         */
        public const val CLOCK_SKEW_ALLOWANCE_MILLIS: Long = 5 * 60 * 1000L
    }
}

/**
 * Whether something dated [issuedAt] is dated more than [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] past
 * [now]: what [GrantTrust] refuses a pass as [GrantVerdict.NotYetValid] for, and [DelegationTrust] a
 * delegation as [DelegationVerdict.NotYetValid]. Saturates rather than wraps.
 */
internal fun isPostDated(issuedAt: Long, now: Long): Boolean {
    val allowance = GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
    val latestAccepted = if (now > Long.MAX_VALUE - allowance) Long.MAX_VALUE else now + allowance
    return issuedAt > latestAccepted
}
