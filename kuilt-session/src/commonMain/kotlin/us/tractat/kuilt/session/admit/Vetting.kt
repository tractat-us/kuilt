package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantBasis

/**
 * Whom a joiner was let in as (#4261, #4465): itself, or the agent of a person who delegated to it.
 *
 * A seat, a pass and the policy's answer each hold for one of these, and for no other. Two are equal
 * when they name the same person and the same scopes, or when neither names anyone. That equality is
 * the whole question a returning agent is asked.
 */
internal sealed interface Vetting {
    /** The person and scopes, as a signed [Grant] carries them: `null` for [AsItself]. */
    val basis: GrantBasis?

    /** A device, or a persona acting for nobody. */
    data object AsItself : Vetting {
        override val basis: GrantBasis? get() = null
    }

    /** The agent of [basis]'s person, with its scopes. */
    data class For(override val basis: GrantBasis) : Vetting
}

/** Whom this pass was given to its holder as. */
internal val Grant.vetting: Vetting get() = basis?.let(Vetting::For) ?: Vetting.AsItself
