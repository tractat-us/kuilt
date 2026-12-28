package us.tractat.kuilt.identity

/**
 * An agent asking a person for a [Delegation]: which [person] it wants to act for, its own [agent]
 * persona, the [scopes] it asks for, and until when, [notAfter]. [PersonaStore.delegate] shows it to
 * the person's [DelegationApprover], and signs only what that answers, or what it answered before.
 *
 * A request is a value, not a wire format, and carries no signature: it travels however the app likes.
 * It needs none, since a delegation is useless to anyone who cannot prove a key of its agent persona,
 * so a request naming someone else's agent gains its sender nothing. [origin] is what the channel that
 * carried it knows of where it came from.
 *
 * [notAfter] is checked when the person's device signs, not here: [PersonaStore.delegate] refuses a
 * request that would live longer than [Delegation.MAX_UNHEARD_LIFETIME_MILLIS] from then.
 *
 * @throws IllegalArgumentException when [agent] is [person], or [scopes] holds more than
 *   [Delegation.MAX_SCOPES]: no delegation could carry either.
 * @sample us.tractat.kuilt.identity.sampleDelegate
 */
public class DelegationRequest(
    /** The person the agent asks to act for: a persona the signing device holds. */
    public val person: PersonaId,
    /** The agent's own persona, which the delegation will name. */
    public val agent: PersonaId,
    scopes: Set<DelegatedScope>,
    /** The first epoch millisecond the delegation asked for is no longer good. */
    public val notAfter: Long,
    /** What the channel that carried this request knows of where it came from. */
    public val origin: RequestOrigin,
) {
    /** The scopes the agent asks for. */
    public val scopes: Set<DelegatedScope> = scopes.toSet()

    init {
        require(agent != person) { "a persona cannot delegate to itself: ${person.value}" }
        require(this.scopes.size <= Delegation.MAX_SCOPES) { "a delegation holds at most ${Delegation.MAX_SCOPES} scopes, not ${this.scopes.size}" }
    }

    override fun toString(): String =
        "DelegationRequest(person=${person.value}, agent=${agent.value}, scopes=${scopes.map { it.value }}, notAfter=$notAfter, origin=${origin.description})"
}

/**
 * What the channel that carried a [DelegationRequest] knows of where it came from: an agent process
 * on this machine, seen over a Unix socket with its process id, say, or an agent a server holds,
 * reached over HTTP.
 *
 * kuilt reads nothing here but [description]. The channel that carried the request implements it with
 * whatever it saw, so an app's [DelegationApprover] can tell the person, and judge, where a request
 * came from. For an agent a server holds, implement [HostHeldOrigin].
 */
public interface RequestOrigin {
    /** A line for the person, saying where the request came from: "Claude Code on this Mac, process 4123", say. */
    public val description: String
}

/**
 * The hook a person's device asks before it signs a [Delegation]: the app answers each
 * [DelegationRequest], usually by asking the person.
 *
 * [PersonaStore.delegate] takes one as a required parameter, and an agent's first delegation always
 * needs its yes. **That yes lasts**: the agent may renew what it was given without being asked about
 * again, until the person revokes it ([PersonaStore.revokeAgent]) or it lapses. Say so where the
 * person is asked. Approving on the person's behalf, without asking, is something an app chooses to
 * build, as an [AutoMode], never a default.
 *
 * @sample us.tractat.kuilt.identity.sampleDelegate
 */
public fun interface DelegationApprover {
    /**
     * The scopes and expiry the person grants, at most those [request] asked for, or `null` to refuse.
     * An answer asking for more than the request did is an error in the approver, and
     * [PersonaStore.delegate] throws on it rather than sign.
     */
    public suspend fun answer(request: DelegationRequest): DelegationAnswer?
}

/**
 * What a [DelegationApprover] grants: the [scopes], each one the request asked for, and [notAfter],
 * no later than the request's. A person may grant fewer scopes, or a shorter time, than were asked for.
 *
 * @throws IllegalArgumentException when [scopes] holds more than [Delegation.MAX_SCOPES].
 */
public class DelegationAnswer(
    scopes: Set<DelegatedScope>,
    /** The first epoch millisecond the delegation is no longer good. */
    public val notAfter: Long,
) {
    /** The scopes granted. */
    public val scopes: Set<DelegatedScope> = scopes.toSet()

    init {
        require(this.scopes.size <= Delegation.MAX_SCOPES) { "a delegation holds at most ${Delegation.MAX_SCOPES} scopes, not ${this.scopes.size}" }
    }

    override fun toString(): String = "DelegationAnswer(scopes=${scopes.map { it.value }}, notAfter=$notAfter)"
}

/**
 * What [PersonaStore.delegate] did with a request: [Delegated], with the delegation it signed and
 * kept; [Declined], when the approver said no; or [Refused], when kuilt would not sign it. Nothing is
 * signed or kept unless it is [Delegated].
 *
 * @sample us.tractat.kuilt.identity.sampleDelegate
 */
public sealed interface DelegationOutcome {
    /** The person's device signed [delegation] and keeps it. Hand it to the agent. */
    public class Delegated internal constructor(
        /** The delegation, as signed. */
        public val delegation: Delegation,
        /**
         * Whether the approver was not asked: the agent asked for no more than it was last given. An app
         * that wants the person to see what was renewed for them shows it from here.
         */
        public val renewed: Boolean,
    ) : DelegationOutcome {
        override fun toString(): String = "DelegationOutcome.Delegated($delegation, renewed=$renewed)"
    }

    /** The approver answered `null`: the person said no. */
    public data object Declined : DelegationOutcome

    /**
     * kuilt would not sign the request, for the [reason] given: a lifetime past
     * [Delegation.MAX_UNHEARD_LIFETIME_MILLIS], an expiry already past, a signing key that does not
     * speak for the person, or a retired person. Each is refused before the approver is asked. After
     * it answers, a grant that ran out meanwhile, one a clock set back would stretch past the ceiling,
     * and a person forgotten meanwhile are refused too.
     */
    public class Refused internal constructor(
        /** Why, for a log. */
        public val reason: String,
    ) : DelegationOutcome {
        override fun toString(): String = "DelegationOutcome.Refused($reason)"
    }
}
