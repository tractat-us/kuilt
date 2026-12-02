package us.tractat.kuilt.identity

/**
 * The rank a key holds in [HonestReference]'s answer. A recovery method is reported as
 * [RECOVERY] once it has signed (rule 1 makes it a root then); a device key is [TRUSTED] or
 * [ORDINARY] (Decided 19).
 */
internal enum class ReferenceRank { ORDINARY, TRUSTED, RECOVERY }

/**
 * One thing an honest owner does to a persona. Keys are plain `Int`s, and a recovery method is a key
 * like any other, named in the inception's [Incept.recovery].
 */
internal sealed interface HonestAction {
    /** The persona's first statement: [key] is the inception key, trusted, and [recovery] the committed recovery methods. */
    data class Incept(val key: Int, val recovery: Set<Int> = emptySet()) : HonestAction

    /** A device endorses [key], as trusted or ordinary. */
    data class Endorse(val by: Int, val key: Int, val trusted: Boolean) : HonestAction

    /** A device revokes [key]; [key]'s endorsements of the keys in [keep] survive it (rule 4). */
    data class Revoke(val by: Int, val key: Int, val keep: Set<Int> = emptySet()) : HonestAction

    /** [by] retires the persona: a recovery method if the persona has one, else a trusted device. */
    data class Retire(val by: Int) : HonestAction

    /** A recovery method endorses [key], trusted. */
    data class RecoverEndorse(val rm: Int, val key: Int) : HonestAction

    /** A recovery method revokes [key], keeping none of its endorsements. */
    data class RecoverRevoke(val rm: Int, val key: Int) : HonestAction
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
 * Written from the spec's prose alone (§ Persona graph, rules 1–10, and § *How an honest device
 * writes*), without reading the engine, so the two cannot share a mistake. On an honest run every
 * statement's context is everything before it, so causality is the run's order and needs no
 * modelling: the state is a set of edges, the cuts revocations made in them, and the removed keys,
 * and validity is reachability over that.
 *
 * A run an honest owner could not have written is refused with an [IllegalArgumentException]
 * naming the step, never skipped. An honest device signs only what counts, so a statement that
 * would not count — no authority, an unseen key, a removed key brought back, anything after a
 * retirement — is not honest.
 *
 * One reading of the spec is load-bearing here. Rule 5 says a valid key is reached "through no
 * removed key", while rule 4 says a revocation of `R` spares `R`'s edges to the keys in its `keep`,
 * and that "replacing the first device keeps the others' edges". Read literally, rule 5 would make
 * every kept edge useless, since every one of them starts at a removed key. So this reference reads
 * rule 5 as: a removed key is never itself valid, and validity passes through it only along the
 * edges its revocations kept. H2 forces only the root case. Passing validity (and trust) through a
 * removed non-root key along kept edges is this reference's choice, pending a spec ruling (see the
 * decision issue linked in the PR).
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

    private class State(val inception: Int, val recovery: Set<Int>) {
        /** Every device key the run has named, so the only keys a revocation may name (rule 2). */
        private val known = mutableSetOf(inception)

        /** Recovery methods that have signed: rule 1's roots beside the inception key. */
        private val revealed = mutableSetOf<Int>()

        /** Endorsement edges, endorser to endorsee, `true` where the endorsement made it trusted. */
        private val edges = mutableMapOf<Pair<Int, Int>, Boolean>()

        /** Edges a revocation of their endorser cut (rule 4). */
        private val cut = mutableSetOf<Pair<Int, Int>>()

        /** Keys a revocation removed; removal is permanent (rule 3). */
        private val removed = mutableSetOf<Int>()

        private var retired = false

        fun apply(step: Int, action: HonestAction) {
            require(!retired) { "step $step: $action after a retirement, which is final (rule 10)" }
            when (action) {
                is HonestAction.Incept -> throw IllegalArgumentException("step $step: a second inception")
                is HonestAction.Endorse -> {
                    requireTrustedDevice(step, action.by, action)
                    requireEndorsable(step, action.key, action)
                    endorse(action.by, action.key, action.trusted)
                }
                is HonestAction.Revoke -> {
                    requireTrustedDevice(step, action.by, action)
                    requireRevocable(step, action.key, action)
                    require(action.keep.all { it in known }) { "step $step: $action keeps a key it has not seen (rule 2)" }
                    val recoveryRooted = reach(revealed).keys
                    require(action.key !in recoveryRooted || action.by in recoveryRooted) {
                        "step $step: $action: only recovery, or a key it restored, revokes a key recovery restored (rule 7)"
                    }
                    revoke(action.key, action.keep)
                }
                is HonestAction.Retire -> {
                    if (recovery.isEmpty()) {
                        requireTrustedDevice(step, action.by, action)
                    } else {
                        require(action.by in recovery) {
                            "step $step: $action: a persona with a recovery method is retired only by one (Decided 23)"
                        }
                        revealed += action.by
                    }
                    retired = true
                }
                is HonestAction.RecoverEndorse -> {
                    requireRecovery(step, action.rm, action)
                    requireEndorsable(step, action.key, action)
                    revealed += action.rm
                    endorse(action.rm, action.key, trusted = true)
                }
                is HonestAction.RecoverRevoke -> {
                    requireRecovery(step, action.rm, action)
                    requireRevocable(step, action.key, action)
                    revealed += action.rm
                    revoke(action.key, keep = emptySet())
                }
            }
        }

        fun valid(): Map<Int, ReferenceRank> {
            if (retired) return emptyMap()
            return reach(revealed + inception).filterKeys { it !in removed }
        }

        private fun endorse(by: Int, key: Int, trusted: Boolean) {
            known += key
            edges[by to key] = trusted || edges[by to key] == true
        }

        private fun revoke(key: Int, keep: Set<Int>) {
            removed += key
            // An edge from `key` survives only if every revocation of `key` keeps it, so a later
            // revocation can cut what an earlier one kept, and never restore what one cut.
            edges.keys.filter { (from, to) -> from == key && to !in keep }.forEach { cut += it }
        }

        /**
         * The keys reachable from [roots] along uncut edges, where every endorser on the path is
         * trusted (rule 5), each with the highest rank any such path gives it. A removed key is
         * reached like any other, so its kept edges carry on; [valid] drops it from the answer.
         */
        private fun reach(roots: Set<Int>): Map<Int, ReferenceRank> {
            val trusted = roots.toMutableSet()
            val frontier = ArrayDeque(roots.sorted())
            while (frontier.isNotEmpty()) {
                val from = frontier.removeFirst()
                for ((edge, isTrusted) in edges) {
                    if (edge.first == from && edge !in cut && isTrusted && trusted.add(edge.second)) {
                        frontier.addLast(edge.second)
                    }
                }
            }
            val ordinary = edges.filter { (edge, _) -> edge.first in trusted && edge !in cut }
                .keys.map { it.second }.filter { it !in trusted }
            return buildMap {
                ordinary.forEach { put(it, ReferenceRank.ORDINARY) }
                trusted.forEach { put(it, if (it in revealed) ReferenceRank.RECOVERY else ReferenceRank.TRUSTED) }
            }
        }

        private fun requireTrustedDevice(step: Int, by: Int, action: HonestAction) {
            require(by !in recovery) { "step $step: $action: a recovery method signs only as recovery" }
            require(valid()[by] == ReferenceRank.TRUSTED) {
                "step $step: $action: $by is not a valid trusted key, so it has no authority (rule 2, Decided 19)"
            }
        }

        private fun requireRecovery(step: Int, rm: Int, action: HonestAction) {
            require(rm in recovery) { "step $step: $action: $rm is not a recovery method the inception commits" }
        }

        private fun requireEndorsable(step: Int, key: Int, action: HonestAction) {
            require(key !in recovery) { "step $step: $action: a recovery method is never endorsed" }
            require(key !in removed) { "step $step: $action: $key was removed, and removal is permanent (rule 3)" }
        }

        private fun requireRevocable(step: Int, key: Int, action: HonestAction) {
            require(key !in recovery) { "step $step: $action: no revocation names a recovery method (rule 6)" }
            require(key in known) { "step $step: $action: revokes a key it has not seen (rule 2)" }
        }
    }
}
