package us.tractat.kuilt.identity

/**
 * What [PersonaCache.hear] made of a person's [PublishedRevocations]: merged, and whether that made
 * the person heard, or why it merged nothing.
 *
 * Only [Heard] makes [DelegationTrust] honour the person's long-lived delegations. [Heard] and
 * [Merged] both merge the list's cutoffs. Every other outcome merges nothing; [Unreadable] and
 * [CutoffsFull] also make the person not heard.
 */
public sealed interface HearOutcome {
    /**
     * Merged, and the person is heard: the carrier proved, in this exchange, a key valid for the
     * person whose list it is. From now on a delegation from the person that outlives
     * [Delegation.MAX_UNHEARD_LIFETIME_MILLIS] is not refused as [DelegationVerdict.Unrevocable].
     */
    public data object Heard : HearOutcome

    /**
     * Merged, without making the person heard: the carrier was nobody, or someone other than the
     * person, such as its agent. More cutoffs are always safe, so the list counts; but an agent could
     * carry an old, empty list anywhere, so only the person's own devices make it heard.
     */
    public data object Merged : HearOutcome

    /**
     * Signed by a key valid for the person, but this build cannot read the list whole: a later
     * build's arm, say. Nothing is merged, and the person is not heard from now on, until one of its
     * devices brings a list this build reads. Skipping what it cannot read could let a revoked agent
     * back in, so it fails closed.
     */
    public data object Unreadable : HearOutcome

    /**
     * Refused unread: the list is longer than [PublishedRevocations.MAX_BYTES], or the person's
     * statements beside it come to more than [DeviceProofGate.MAX_PRESENTED_BYTES] or carry a copy with
     * other than one signature.
     */
    public data object TooLarge : HearOutcome

    /**
     * Merging would leave this cache holding more cutoffs for the person than one list can carry
     * ([PublishedRevocations.MAX_BYTES]'s worth, 377 agents), so nothing is merged, every cutoff held
     * is kept, and the person is not heard: its long-lived delegations are
     * [Unrevocable][DelegationVerdict.Unrevocable] here. A later list from the person makes it heard
     * again only if its agents fit beside the cutoffs held, which a person's store allows only once it
     * has left out an agent whose delegations have all run out. A person that kept publishing new
     * agents to one verifier would otherwise grow what the verifier keeps without end.
     */
    public data object CutoffsFull : HearOutcome

    /** Not a `kuilt/revocations` list at all. */
    public data object Malformed : HearOutcome

    /**
     * The cache holds no entry for the person, so the list is dropped: the heard state lives only
     * beside a cached persona. Admit or pin the person first (see [PersonaCache.hear]).
     */
    public data object NotCached : HearOutcome

    /**
     * The key that signed the list is not valid for the person now, in the cache's graph of it with
     * the presented statements merged on top: revoked, never endorsed, or the person retired.
     */
    public data object SignerNotValid : HearOutcome

    /** The signature is not the signer's over these exact bytes. */
    public data object BadSignature : HearOutcome
}
