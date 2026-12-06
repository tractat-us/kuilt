package us.tractat.kuilt.identity

/** The rank a valid key holds in [HonestReference]'s answer (Decided 19). A recovery method is never a valid key. */
internal enum class ReferenceRank { ORDINARY, TRUSTED }

/**
 * One thing an honest owner does to a persona. Keys are plain `Int`s, and a recovery method is a key
 * like any other, named in the inception's [Incept.recovery].
 */
internal sealed interface HonestAction {
    /** The persona's first statement: [key] is the inception key, trusted, and [recovery] the committed recovery methods. */
    data class Incept(val key: Int, val recovery: Set<Int> = emptySet()) : HonestAction

    /** A device endorses [key], as trusted or ordinary. */
    data class Endorse(val by: Int, val key: Int, val trusted: Boolean) : HonestAction

    /** A device revokes [key]. [keep] matters only when [key] is the first key (rule 5). */
    data class Revoke(val by: Int, val key: Int, val keep: Set<Int> = emptySet()) : HonestAction

    /** [by] retires the persona: a recovery method if the persona has one, else a trusted device. */
    data class Retire(val by: Int) : HonestAction

    /** A recovery method endorses [key], trusted. */
    data class RecoverEndorse(val rm: Int, val key: Int) : HonestAction

    /** A recovery method revokes [key]. [keep] matters only when [key] is the first key (rule 5). */
    data class RecoverRevoke(val rm: Int, val key: Int, val keep: Set<Int> = emptySet()) : HonestAction
}

/** An honest run: actions applied in order, each by an owner who knows everything before it. */
internal data class HonestRun(val actions: List<HonestAction>) {
    constructor(vararg actions: HonestAction) : this(actions.toList())
}

/**
 * The persona's valid keys after an honest run, worked out by direct simulation and nothing else.
 * It is property P11's reference: the rule engine must give the same answer on every honest run,
 * so a rule set that answers "nobody" cannot pass.
 *
 * Written from the spec's prose (§ Persona graph, the six rules, and § *How an honest device
 * writes*). The review of #4010 found the previous [valid] a near transcription of the engine's
 * carrier loop, so a misreading the two shared would pass P11; it is now written in another shape:
 * the engine grows a set of carriers forward from the roots, and this searches backwards from each
 * key for a chain to a root. `SixMutant.KeepOnAnyKey` (Reading 1 of #3971 Q5, the likeliest
 * misreading of rule 5) is the control: the engine carries it, this does not, and P11 reds. On an
 * honest run every statement's context is everything before it, so causality is the run's order
 * and needs no modelling, and the rules come out sequential:
 *
 * - *Standing* (rules 1, 2) is checked at each step against the state so far. A step that would not
 *   stand is refused, because an honest device signs only what counts.
 * - *Killing* (rule 3) happens at two moments. A revocation of `K` kills every endorsement of `K`
 *   before it, since it has seen them all. An endorsement of `K` is killed as it is signed when an
 *   earlier revocation of `K` was signed by a recovery method, or by a key still trusted now: the
 *   two contexts joined are simply the state before the endorsement.
 * - *Validity* (rules 4, 5) is reachability along trusted, unkilled endorsements from the first key
 *   and the recovery methods. A killed endorsement carries nothing, and `keep` matters only on a
 *   revocation of the first key (#3971 Q5, Reading 2).
 *
 * Re-endorsing a revoked key is honest: it stands, and counts only if rule 3 spares it.
 *
 * A run an honest owner could not have written is refused with an [IllegalArgumentException]
 * naming the step, never skipped.
 */
internal object HonestReference {
    fun valid(run: HonestRun): Map<Int, ReferenceRank> {
        val first = run.actions.firstOrNull()
        require(first is HonestAction.Incept) { "step 0: an honest run starts with the inception, not $first" }
        require(first.key !in first.recovery) { "step 0: the inception key is not a recovery method" }
        val state = State(first.key, first.recovery)
        run.actions.drop(1).forEachIndexed { index, action -> state.apply(index + 1, action) }
        return state.valid()
    }

    private class Endorsement(val by: Int, val key: Int, val trusted: Boolean, var killed: Boolean)

    private class Revocation(val by: Int, val key: Int, val keep: Set<Int>, val byRecovery: Boolean)

    private class State(val first: Int, val recovery: Set<Int>) {
        private val endorsements = mutableListOf<Endorsement>()
        private val revocations = mutableListOf<Revocation>()
        private var retired = false

        /** Keys the run has mentioned: the first key, the recovery methods, every endorsed key. */
        private val mentioned = (setOf(first) + recovery).toMutableSet()

        fun apply(step: Int, action: HonestAction) {
            require(!retired) { "step $step: $action after a retirement: nothing stands on top of one (rule 6)" }
            when (action) {
                is HonestAction.Incept -> throw IllegalArgumentException("step $step: a second inception")
                is HonestAction.Endorse -> {
                    requireTrustedDevice(step, action.by, action)
                    requireNotRecovery(step, action.key, action)
                    endorse(action.by, action.key, action.trusted)
                }
                is HonestAction.RecoverEndorse -> {
                    requireRecovery(step, action.rm, action)
                    requireNotRecovery(step, action.key, action)
                    endorse(action.rm, action.key, trusted = true)
                }
                is HonestAction.Revoke -> {
                    requireTrustedDevice(step, action.by, action)
                    requireNotRecovery(step, action.key, action)
                    requireMentioned(step, action.keep, action)
                    revoke(action.by, action.key, action.keep, byRecovery = false)
                }
                is HonestAction.RecoverRevoke -> {
                    requireRecovery(step, action.rm, action)
                    requireNotRecovery(step, action.key, action)
                    requireMentioned(step, action.keep, action)
                    revoke(action.rm, action.key, action.keep, byRecovery = true)
                }
                is HonestAction.Retire -> {
                    if (recovery.isEmpty()) {
                        requireTrustedDevice(step, action.by, action)
                    } else {
                        require(action.by in recovery) { "step $step: $action: a persona with a recovery method is retired only by one (rule 2)" }
                    }
                    retired = true
                }
            }
        }

        /**
         * Rules 4, 5 and 6, read key by key. A key is valid when some chain of endorsements leads to
         * it from a root (the first key or a recovery method), each link standing and unkilled, every
         * link but the last trusted; its rank is the best last link any such chain has. Rule 5 is
         * read off the first key alone: once revoked it is never valid, and of its own endorsements
         * only those of a key every revocation of it keeps still count as links.
         */
        fun valid(): Map<Int, ReferenceRank> {
            if (retired) return emptyMap()
            val firstRevocations = revocations.filter { it.key == first }
            val keys = (endorsements.map { it.key } + first).distinct().sorted()
            return keys.mapNotNull { key ->
                when {
                    key in recovery -> null
                    key == first && firstRevocations.isEmpty() -> key to ReferenceRank.TRUSTED
                    key == first -> null
                    else -> bestLink(key, firstRevocations)?.let { key to it }
                }
            }.toMap()
        }

        /** The best rank a link into [key] gives, from a signer a chain of trusted links reaches. */
        private fun bestLink(key: Int, firstRevocations: List<Revocation>): ReferenceRank? {
            val links = endorsements.filter { it.key == key && counts(it, firstRevocations) && reachable(it.by, setOf(key), firstRevocations) }
            return when {
                links.any { it.trusted } -> ReferenceRank.TRUSTED
                links.isNotEmpty() -> ReferenceRank.ORDINARY
                else -> null
            }
        }

        /**
         * Whether a chain of trusted links reaches [signer] from a root, never passing through a key in
         * [path] (so a cycle of endorsements cannot vouch for itself). A revoked first key is still a
         * root for the keys every revocation of it keeps, which [counts] has already decided.
         */
        private fun reachable(signer: Int, path: Set<Int>, firstRevocations: List<Revocation>): Boolean = when {
            signer == first || signer in recovery -> true
            signer in path -> false
            else -> endorsements.any { it.key == signer && it.trusted && counts(it, firstRevocations) && reachable(it.by, path + signer, firstRevocations) }
        }

        /** A link counts when no revocation killed it and, if the first key signed it, every revocation of the first key keeps its key. */
        private fun counts(e: Endorsement, firstRevocations: List<Revocation>): Boolean =
            !e.killed && (e.by != first || firstRevocations.all { e.key in it.keep })

        private fun endorse(by: Int, key: Int, trusted: Boolean) {
            val now = valid()
            val killed = revocations.any { r -> r.key == key && (r.byRecovery || now[r.by] == ReferenceRank.TRUSTED) }
            endorsements += Endorsement(by, key, trusted, killed)
            mentioned += key
        }

        private fun revoke(by: Int, key: Int, keep: Set<Int>, byRecovery: Boolean) {
            endorsements.filter { it.key == key }.forEach { it.killed = true }
            revocations += Revocation(by, key, keep, byRecovery)
        }

        private fun requireTrustedDevice(step: Int, by: Int, action: HonestAction) {
            require(by !in recovery) { "step $step: $action: a recovery method signs only as recovery" }
            require(valid()[by] == ReferenceRank.TRUSTED) { "step $step: $action: $by is not a valid trusted key, so it has no authority (rule 2)" }
        }

        private fun requireRecovery(step: Int, rm: Int, action: HonestAction) {
            require(rm in recovery) { "step $step: $action: $rm is not a recovery method the inception commits" }
        }

        private fun requireNotRecovery(step: Int, key: Int, action: HonestAction) {
            require(key !in recovery) { "step $step: $action: nothing endorses or revokes a recovery method (rule 2)" }
        }

        private fun requireMentioned(step: Int, keep: Set<Int>, action: HonestAction) {
            require(mentioned.containsAll(keep)) { "step $step: $action keeps a key nothing before it mentions (rule 2)" }
        }
    }
}
