package us.tractat.kuilt.identity

import kotlin.time.TimeSource

private typealias St = RuleStatement<Int, Int>

/**
 * A set of persona rules the model checker can run: the adopted six rules ([SixRules] over
 * [PersonaRules], or a [SixMutant] of them), or a rejected rule set ([TenRules] and its knobbed
 * variants in [ConfigurableRules], or the drafts [FirstDraftRules], [SecondDraftRules] and
 * [ThirdDraftRules]).
 *
 * [authorityContext] is the honest write path: the context an honest key signs from. A rule set
 * that has none of its own writes from everything it holds, which is the third draft's merged
 * context. [removed] is rule 3's set; a rule set that removes more than the keys its counted
 * revocations name (the second draft's descendants) says so. [fixedPoints] is for a rule set
 * defined as a fixed point rather than computed: every consistent answer, so P1 can demand one.
 */
internal fun interface RuleSet {
    fun valid(statements: List<RuleStatement<Int, Int>>): Validity<Int, Int>

    fun authorityContext(statements: List<RuleStatement<Int, Int>>, key: Int): List<Entry<Int, Int>> =
        fullContext(statements)

    fun removed(statements: List<RuleStatement<Int, Int>>): Set<Int> =
        removedByCountedRevocations(statements, valid(statements))

    fun fixedPoints(statements: List<RuleStatement<Int, Int>>): List<Validity<Int, Int>>? = null
}

/**
 * The spec's P1–P11, and [Acts], the checker's own: an honest key the owner stands behind can
 * write something that counts ([PersonaProperties.acts]). [Disjoint] is #4066's: no key a standing
 * reveal names is a valid device ([PersonaProperties.disjoint]).
 */
internal enum class Property { P1, P2, P3, P4, P5, P6, P7, P8, P9, P10, P11, P12, Survival, Acts, Disjoint }

/** A key outside every cast: the stranger P12 and [Feature.StrangerCoSigns] have co-sign copies. */
internal const val OUTSIDER = 61

/**
 * How [PersonaProperties.acts] ends its detail when the key cannot act because a standing statement
 * reveals it as a passkey's. [actsCause] reads its `revealed by its passkey` cause off this text and
 * nothing else, so the cause exists only where Acts' reveal rule ran (the review of #4124, finding 1).
 */
internal const val REVEALED_AS_PASSKEY = "cannot act: a standing statement reveals it as the key behind a passkey"

/**
 * The keys a standing statement in [statements] reveals: the device key behind the inception's
 * recovery method that signed it (#4066), read off the statement as the engine reads it. The one
 * copy Acts, Disjoint and the walk share.
 */
internal fun revealedKeys(statements: List<RuleStatement<Int, Int>>, v: Validity<Int, Int>): Set<Int> {
    val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash } ?: return emptySet()
    val committed = inc.committed.filter { it.role == Committed.Role.Recovery }.map { it.key }.toSet()
    return statements.filter { it.hash in v.counted && it.proposer in committed }.mapNotNullTo(HashSet()) { (it.causal as? RuleCausal.Recovery)?.reveals }
}

/** A signer whose entry never verifies: P12's garbage entry. */
private const val GARBAGE_SIGNER = 62

/** P10's search depth: revocations an owner key may add to answer a theft. */
private const val P10_DEPTH = 3

/** The key id [PersonaProperties.acts] endorses: never one a graph uses. */
private const val FRESH_KEY = 999_999

/** Fresh hashes above every one in [statements], for a property's own answers on a fixed graph. */
private fun freshAbove(statements: List<RuleStatement<Int, Int>>): () -> Int {
    var next = (statements.maxOfOrNull { it.hash } ?: 0) + 1_000_000
    return { next++ }
}

/**
 * What a generated statement exercises. The entries from [StolenRecoveryEndorsed] on are the
 * shapes the review of #3977 found the generator never made; each is generated only where the
 * bound's [ModelBound.shapes] lists it.
 */
internal enum class Feature {
    KeepNonEmpty, Amendment, RecoveryMethod, Fork, ForwardContext, UnheldContext, Receipt, Abandon, Retirement,

    /** The owner's recovery method endorses a fresh key that a thief then holds (N1). */
    StolenRecoveryEndorsed,

    /** A recovery method endorses a device key that already exists. */
    RecoveryReEndorse,

    /** A thief's recovery method amends to add a recovery method: itself (N4a) or a fresh one. */
    RecoveryXAdds,

    /** A thief's recovery method removes every committed recovery method at once, itself included (N4b). */
    RecoveryXMultiRemove,

    /** An adversary device revokes another adversary device. */
    AdversaryRevokesAdversary,

    /** A fork signed from exactly the context its twin had: two tabs, a restored backup. */
    TwinFork,

    /** An adversary statement with a skipped `seq` or a `prev` that is not its own last statement. */
    BrokenChain,

    /** A thief co-signs a copy of an owner's amendment. */
    ThiefCoSignsAmendment,

    /** An owner device signs without having seen another owner device's newest statement. */
    ConcurrentHonest,

    /** A thief endorses an existing owner device (the review of #4005, finding 3). */
    ThiefEndorsesOwner,

    /** The inception device is the stolen key: the owner holds only its recovery method and what O endorsed before (finding 3). */
    InceptionStolen,

    /** The owner endorses a second key the thief then holds (finding 3). */
    SecondStolen,

    /**
     * Any key, a cast key or [OUTSIDER], co-signs a copy of any statement, the inception included;
     * the copy arrives ahead of the original or replaces it (ruling B on #3971). Generated as a
     * graph's last statement, once per graph.
     */
    StrangerCoSigns,

    /** An owner device re-endorses an owner key that already exists: S1's "re-endorsed, not re-keyed". */
    OwnerReEndorse,

    /** An adversary device revokes an owner key its context never mentions, as K3's thief does (the review of #4010, finding 1). */
    RevokesUnseen,

    /**
     * An owner device endorses the device key behind a committed passkey (#4066): the owner's misuse
     * whose accepted cost option B names. Generated only where the rule set names passkeys
     * ([SixRules.passkeys]).
     */
    PasskeyKeyEndorsedByOwner,

    /**
     * An adversary device endorses the device key behind the owner's committed passkey (#4066),
     * before or after its first reveal: the form the Alloy model's P5 control keeps once it excludes
     * the owner's with `ownerEndorsesNoPasskey`. Split from [PasskeyKeyEndorsedByOwner] by the
     * review of #4124, finding 2, so each is asked for on its own.
     */
    PasskeyKeyEndorsedByThief,
    ;

    companion object {
        /** The shapes the review asked for. */
        val reviewShapes: Set<Feature> = entries.filter { it.ordinal >= StolenRecoveryEndorsed.ordinal }.toSet()

        /**
         * The review's shapes a plain bound generates. Measured at (3, 5) on the candidate: 54,616
         * states with none, 106,152 with all, and these four add 12% between them. The rest are
         * each +16–30% at (3, 5), and every shape together runs out of the 512 MB test heap at
         * (3, 6), so they run in the [Scenario]s; RecoveryXAdds and RecoveryXMultiRemove need a
         * fourth key in any case (an owner recovery method beside RMx).
         */
        val defaultShapes: Set<Feature> = setOf(AdversaryRevokesAdversary, TwinFork, ThiefCoSignsAmendment, ConcurrentHonest)

        /** The shapes the review of #4005 found missing, generated only where a bound lists them. */
        val reviewOf4005: Set<Feature> = setOf(ThiefEndorsesOwner, InceptionStolen, SecondStolen)

        /**
         * v1's shapes: the default ones and the review's, less the amendment shape v1 cannot make,
         * with a stranger's co-signed copy (ruling B on #3971), an owner device re-endorsing a key,
         * and a thief revoking a key it never saw.
         */
        val v1Shapes: Set<Feature> = defaultShapes - ThiefCoSignsAmendment + reviewOf4005 + BrokenChain + sixRulesReview

        /**
         * The shapes the review of #4010 and ruling B added, generated only where a bound lists them:
         * `SixRulesModelCheckTest` asserts the six-rule gate visits each.
         */
        val sixRulesReview: Set<Feature> get() = setOf(StrangerCoSigns, OwnerReEndorse, RevokesUnseen)

        /** The two recovery re-endorsement shapes, which reach both of Acts' rule-made causes: v1's every-shape row adds them. */
        val recoveryReEndorsement: Set<Feature> = setOf(RecoveryReEndorse, StolenRecoveryEndorsed)

        /** The shapes only a world with a passkey recovery method makes ([Scenario.PasskeyRecovery]). */
        val passkeyShapes: Set<Feature> = setOf(PasskeyKeyEndorsedByOwner, PasskeyKeyEndorsedByThief)
    }
}

/**
 * How far the enumeration goes. With [graceWindows] off, every inception has a null grace window,
 * as v1 writes it, but a witness may still be committed and still receipt: rule 8 has nothing to
 * time, so this is the space v1 can actually reach. [shapes] lists the review's shapes
 * ([Feature.reviewShapes]) this bound generates.
 */
internal data class ModelBound(
    val keys: Int,
    val statements: Int,
    val graceWindows: Boolean = true,
    val shapes: Set<Feature> = Feature.defaultShapes,
    /**
     * v1's statements only: no amendment, abandon, receipt, witness or grace window, so no
     * thief-named recovery method either. The space [SixRules] and V3e are compared on (#3971 S2).
     */
    val v1Only: Boolean = false,
)

/**
 * The bound the gate rows run at. [TenRules]' full run here is 1,180,098 states: about 100 s alone on a
 * laptop and 190 s on a GitHub runner (#4022); it took 496 s of a runner inside a busy `jvmTest` (#4010), so it runs nightly, in `PersonaModelCheckerNightlyTest` (#4022),
 * not in `jvmTest`. It was 967,282 states in 77–96 s when chosen (#3919), before the checker grew
 * more shapes. It covers C1 as built here (3 keys, 6 statements) but none of the 4- and 5-key counterexamples (C3, C4, H2,
 * FD, B2, K3, K5, K6, F2): each extra key or statement multiplies the space by roughly 3–20, and
 * (4, 6) runs out of a 512 MB heap. `personaModelCheckDeep` runs the larger bounds.
 */
internal val DEFAULT_BOUND = ModelBound(keys = 3, statements = 6)

/** Small enough to run on every target, wasmJs included, in seconds. */
internal val SMOKE_BOUND = ModelBound(keys = 3, statements = 4)

/** What every counterexample on record fits: the deep task runs at it with `-Ppersona.modelcheck.bound=5,7`. */
internal val DEEP_COVER = ModelBound(keys = 5, statements = 7)

/** Who holds a key in a checked graph. The checker's properties are stated over these roles. */
internal enum class KeyRole(val honest: Boolean, val device: Boolean, val letter: String) {
    /** An owner device: honest, writes only through the rule set's authority context. */
    Owner(true, true, "O"),

    /** A trusted (or ordinary) key the owner endorsed and a thief then stole. */
    Stolen(false, true, "T"),

    /** A key the thief made and endorsed from a stolen key. */
    Minted(false, true, "X"),

    /** A recovery method the owner committed. */
    Recovery(true, false, "RM"),

    /** A recovery method the thief named in an amendment. */
    RecoveryX(false, false, "RMx"),

    /** A witness the owner listed. */
    Witness(true, false, "W"),

    /** A witness the thief named in an amendment. */
    WitnessX(false, false, "Wx"),
}

/** One property failure: the graph that broke it, printed one statement per line. */
internal class Violation(val property: Property, val graph: List<RuleStatement<Int, Int>>, val detail: String) {
    override fun toString(): String = buildString {
        appendLine("$property violated: $detail")
        graph.forEach { appendLine("    ${describe(it)}") }
    }
}

/**
 * What a run found. [violations] keeps the three smallest graphs per property (their count is
 * [violationCounts]); [visits] counts the states whose newest statement exercises each [Feature];
 * [preconditionsMet] counts the checks per property whose precondition held, so a zero means the
 * property was never tested at all.
 */
internal class CheckReport(
    val violations: List<Violation>,
    val visits: Map<Feature, Long>,
    val preconditionsMet: Map<Property, Long>,
    val violationCounts: Map<Property, Long> = emptyMap(),
    val states: Long = 0,
    val millis: Long = 0,
    /** Under [SixRules], each Acts failure's cause ([actsCause]) and how often it occurred. */
    val causes: Map<String, Long> = emptyMap(),
    /** The shortest violations whose cause is `other`: what the classification does not explain. */
    val unexplained: List<Violation> = emptyList(),
) {
    fun violationsOf(property: Property): List<Violation> = violations.filter { it.property == property }

    fun summary(): String = buildString {
        appendLine("states=$states millis=$millis")
        appendLine("visits: " + Feature.entries.joinToString { "$it=${visits[it] ?: 0}" })
        appendLine("preconditions: " + Property.entries.joinToString { "$it=${preconditionsMet[it] ?: 0}" })
        appendLine("violations: " + Property.entries.joinToString { "$it=${violationCounts[it] ?: 0}" })
        if (causes.isNotEmpty()) appendLine("causes: $causes")
    }

    override fun toString(): String = summary() + violations.joinToString("")
}

// ---------------------------------------------------------------------------------------------
// Shared helpers over Int graphs.
// ---------------------------------------------------------------------------------------------

internal fun describe(s: RuleStatement<Int, Int>): String {
    val causal = when (val c = s.causal) {
        is RuleCausal.Device -> "@${s.proposer}:${c.seq} prev=${c.prev?.let { "#$it" } ?: "-"} ctx=${ctxString(c.context)}"
        is RuleCausal.Recovery -> "@recovery ctx=${ctxString(c.context)}" + (c.reveals?.let { " reveals=$it" } ?: "")
    }
    val signers = "signers=${listOf(s.proposer) + s.coSigners.sorted()}"
    return "#${s.hash} " + when (s) {
        is RuleStatement.Inception -> "Inception first=${s.first} committed=${s.committed.sortedBy { it.key }.map { "${it.role}:${it.key}" }} grace=${s.graceWindowMillis}"
        is RuleStatement.Endorse -> "Endorse ${s.proposer}→${s.key} ${s.rank} $causal $signers"
        is RuleStatement.Revoke -> "Revoke ${s.key} by ${s.proposer} keep=${s.keep.sorted()} $causal $signers"
        is RuleStatement.Amend -> "Amend +${s.added.sortedBy { it.key }.map { "${it.role}:${it.key}" }} -${s.removed.sortedBy { it.key }.map { "${it.role}:${it.key}" }} $causal $signers"
        is RuleStatement.Retire -> "Retire $causal $signers"
        is RuleStatement.Abandon -> "Abandon #${s.abandoned} $causal $signers"
        is RuleStatement.Receipt -> "Receipt by ${s.witness} of #${s.of} seq=${s.seq} time=${s.time}"
    }
}

private fun ctxString(entries: List<Entry<Int, Int>>): String = entries.joinToString(",", "{", "}") { "${it.replica}:${it.seq}#${it.hash}" }

/** The entry naming [s] in a context: its proposer and seq, or seq 0 for a recovery-signed statement. */
internal fun entryOf(s: RuleStatement<Int, Int>): Entry<Int, Int> = when (val c = s.causal) {
    is RuleCausal.Device -> Entry(s.proposer, c.seq, s.hash)
    is RuleCausal.Recovery -> Entry(s.proposer, 0L, s.hash)
}

/**
 * What P1, P2, P7 and P9 compare between two graphs: the valid keys, retirement, and the recovery
 * methods and witnesses the counted amendments leave committed. Without the commitments, a change
 * that silently strips a recovery method (an ordinary co-signature that lets rule 6 void an
 * amendment, the review on #3977) leaves keys and retirement as they were and reads as no change.
 */
internal data class Observed(val keys: Map<Int, Rank>, val retired: Boolean, val recovery: Set<Int>, val witnesses: Set<Int>) {
    override fun toString(): String = "keys=$keys retired=$retired recovery=${recovery.sorted()} witnesses=${witnesses.sorted()}"
}

/**
 * [Observed] for [statements] under verdict [v], projected on the checker side from what [v]
 * counts, so every rule set is observed alike: the inception's commitments, plus what the counted
 * amendments add, minus what they remove. A retired persona commits nothing.
 */
internal fun observe(statements: List<St>, v: Validity<Int, Int>): Observed {
    val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }
    if (v.retired || inc == null) return Observed(v.keys, v.retired, emptySet(), emptySet())
    val amends = statements.filterIsInstance<RuleStatement.Amend<Int, Int>>().filter { it.hash in v.counted }.distinctBy { it.hash }
    val committed = (inc.committed + amends.flatMap { it.added }) - amends.flatMap { it.removed }.toSet()
    return Observed(
        v.keys,
        false,
        committed.filter { it.role == Committed.Role.Recovery }.map { it.key }.toSet(),
        committed.filter { it.role == Committed.Role.Witness }.map { it.key }.toSet(),
    )
}

/** Keys revoked by a revocation the verdict counts: rule 3's removed set. */
internal fun removedByCountedRevocations(statements: List<St>, v: Validity<Int, Int>): Set<Int> =
    statements.filterIsInstance<RuleStatement.Revoke<Int, Int>>().filter { it.hash in v.counted }.map { it.key }.toSet()

/** Everything below each statement: its context entries' closures and its `prev` chain, itself included. */
internal class Closures(statements: List<St>) {
    private val byHash: Map<Int, St> = statements.filter { it !is RuleStatement.Receipt }.associateBy { it.hash }
    private val memo = HashMap<Int, Set<Int>>()
    private val walking = HashSet<Int>()

    fun down(hash: Int): Set<Int> = memo[hash] ?: compute(hash).also { memo[hash] = it }

    private fun compute(hash: Int): Set<Int> {
        val s = byHash[hash] ?: return setOf(hash)
        // A context cycle (B1's, which a real hash makes impossible) stops at the statement it re-enters.
        if (!walking.add(hash)) return setOf(hash)
        val out = LinkedHashSet<Int>()
        out += hash
        s.causal.context.forEach { out += down(it.hash) }
        (s.causal as? RuleCausal.Device)?.prev?.let { out += down(it) }
        return out
    }

    fun ofEntries(entries: List<Entry<Int, Int>>): Set<Int> = entries.flatMapTo(LinkedHashSet()) { down(it.hash) }
}

/** The context naming everything [statements] hold: one entry per replica, at its latest statement. */
internal fun fullContext(statements: List<St>): List<Entry<Int, Int>> = entriesCovering(statements, statements.filter { it !is RuleStatement.Receipt }.map { it.hash }.toSet())

/**
 * One entry per replica naming its latest statement in [set]: the highest seq for a device key
 * (the smallest hash among forks), or for a recovery method the statement with the largest closure.
 */
internal fun entriesCovering(statements: List<St>, set: Set<Int>): List<Entry<Int, Int>> {
    val closures = Closures(statements)
    val reps = statements.filter { it !is RuleStatement.Receipt && it.hash in set }.distinctBy { it.hash }
    return reps.groupBy { it.proposer }.toList().sortedBy { it.first }.map { (_, own) ->
        val device = own.filter { it.causal is RuleCausal.Device }
        val head = if (device.isNotEmpty()) {
            device.sortedWith(compareByDescending<St> { (it.causal as RuleCausal.Device).seq }.thenBy { it.hash }).first()
        } else {
            own.sortedWith(compareByDescending<St> { closures.down(it.hash).size }.thenBy { it.hash }).first()
        }
        entryOf(head)
    }
}

/** The statements in [set], plus every receipt (they sit outside the causal order). */
internal fun restrict(statements: List<St>, set: Set<Int>): List<St> =
    statements.filter { it is RuleStatement.Receipt || it.hash in set }

// ---------------------------------------------------------------------------------------------
// The properties, as functions over one graph, so a fixed graph and the enumerator share them.
// ---------------------------------------------------------------------------------------------

/**
 * P1–P11 over one graph with a [cast] naming each key's role. Each returns the failure detail, or
 * null when the property holds or its precondition does not. [met] is called once per check whose
 * precondition held.
 */
internal class PersonaProperties(private val rules: RuleSet, private val six: SixRules? = null) {
    /**
     * With [six], the properties as the spec states them for the six rules (#3971 S1): P3 with its
     * still-standing-owner clause, P4 as standing is permanent, P5 as "recovery can always
     * establish a live owner key" (a fresh key endorsed from the method's authority context, after
     * revoking every valid adversary key), and P10 asking for any owner key with authority. P6 and
     * P7 are phase 4's and have no v1 precondition.
     */
    private val restated = six != null
    private val killedMemo = HashMap<List<St>, Set<Int>>()

    /** The device key behind recovery method [rm] when [six] holds it a passkey (#4066), which each statement it signs reveals. */
    private fun revealedBy(rm: Int): Int? = six?.passkeys?.get(rm)

    private fun killed(statements: List<St>): Set<Int> {
        val six = six ?: return emptySet()
        if (killedMemo.size > 50_000) killedMemo.clear()
        return killedMemo.getOrPut(statements) { six.killed(statements) }
    }

    private fun adversary(cast: Map<Int, KeyRole>) = cast.filterValues { it == KeyRole.Stolen || it == KeyRole.Minted }.keys
    private fun honestDevices(cast: Map<Int, KeyRole>) = cast.filterValues { it == KeyRole.Owner }.keys.sorted()

    private fun isHonestStatement(s: St, cast: Map<Int, KeyRole>) = cast[s.proposer]?.honest == true

    /** The two graphs look the same from outside: [Observed], commitments included. */
    private fun same(sa: List<St>, a: Validity<Int, Int>, sb: List<St>, b: Validity<Int, Int>) = observe(sa, a) == observe(sb, b)

    /**
     * P1, order. Through arrival order (reversed), the merge path (every signature its own copy,
     * merged by arriving together), a relabelling of the hashes (real hashes are arbitrary), and
     * the uniqueness of a fixed-point rule set's answer.
     */
    fun p1(statements: List<St>, met: () -> Unit = {}): String? {
        met()
        val v = rules.valid(statements)
        rules.fixedPoints(statements)?.let { points ->
            if (points.size != 1) return "${points.size} consistent answers: ${points.map { it.keys to it.retired }}"
        }
        val reversedStatements = statements.reversed()
        val reversed = rules.valid(reversedStatements)
        if (!same(statements, v, reversedStatements, reversed) || v.counted != reversed.counted) {
            return "arrival order: ${observe(statements, v)} forward, ${observe(reversedStatements, reversed)} reversed"
        }
        val split = statements.flatMap(::splitSigners)
        val mergedStatements = split.filterIndexed { i, _ -> i % 2 == 0 } + split.filterIndexed { i, _ -> i % 2 == 1 }
        val merged = rules.valid(mergedStatements)
        if (!same(statements, v, mergedStatements, merged) || v.counted != merged.counted) {
            return "merge of split signer copies: ${observe(statements, v)} vs ${observe(mergedStatements, merged)}"
        }
        val maxHash = statements.maxOf { it.hash } + 1
        val relabelledStatements = statements.map { relabel(it) { h -> maxHash - h } }
        val relabelled = rules.valid(relabelledStatements)
        val back = relabelled.counted.map { maxHash - it }.toSet()
        if (!same(statements, v, relabelledStatements, relabelled) || v.counted != back) {
            return "hash relabelling: ${observe(statements, v)} vs ${observe(relabelledStatements, relabelled)}"
        }
        return null
    }

    /** P2: removing a statement by an ordinary key (a leaf of the context order), or an ordinary co-signature, changes nothing. */
    fun p2(statements: List<St>, cast: Map<Int, KeyRole>, met: () -> Unit = {}): String? {
        val v = rules.valid(statements)
        val ordinary = ordinaryKeys(statements)
        if (ordinary.isEmpty()) return null
        val named = statements.flatMap { it.causal.context.map { e -> e.hash } + listOfNotNull((it.causal as? RuleCausal.Device)?.prev) }.toSet()
        for (s in statements) {
            if (s is RuleStatement.Inception || s is RuleStatement.Receipt) continue
            if (s.proposer in ordinary && s.hash !in named && s.coSigners.isEmpty()) {
                met()
                val withoutStatements = statements.filter { it !== s && !(it is RuleStatement.Receipt && it.of == s.hash) }
                val without = rules.valid(withoutStatements)
                if (!same(statements, v, withoutStatements, without)) {
                    return "statement #${s.hash} by ordinary key ${s.proposer} changes ${observe(withoutStatements, without)} into ${observe(statements, v)}"
                }
            }
            val ordinaryCo = s.coSigners.filter { it in ordinary }
            if (ordinaryCo.isNotEmpty()) {
                met()
                val strippedStatements = statements.map { if (it === s) withSigners(it, it.proposer, it.coSigners - ordinaryCo.toSet()) else it }
                val stripped = rules.valid(strippedStatements)
                if (!same(statements, v, strippedStatements, stripped)) {
                    return "ordinary co-signature $ordinaryCo on #${s.hash} changes ${observe(strippedStatements, stripped)} into ${observe(statements, v)}"
                }
            }
        }
        return null
    }

    /** P3: once the owner has revoked every stolen key, no adversary key is valid. */
    fun p3(statements: List<St>, cast: Map<Int, KeyRole>, met: () -> Unit = {}): String? {
        val stolen = cast.filterValues { it == KeyRole.Stolen }.keys
        if (stolen.isEmpty()) return null
        val ownerRevoked = statements.filterIsInstance<RuleStatement.Revoke<Int, Int>>().filter { isHonestStatement(it, cast) }.map { it.key }.toSet()
        if (!ownerRevoked.containsAll(stolen)) return null
        met()
        val v = rules.valid(statements)
        val kept = v.keys.keys.filter { it in adversary(cast) }
        if (kept.isNotEmpty() && restated && freshOwnerSponsor(statements, cast, v) != null) return null
        return if (kept.isEmpty()) null else "the owner revoked ${stolen.sorted()} and adversary keys $kept stay valid: ${v.keys}"
    }

    /** P4 along one edge: everything removed in [before] is removed, and not valid, in [after]. */
    /**
     * P3's restated clause: an owner key still standing endorsed an adversary key afresh. The
     * endorsement stands unkilled, its signer is an owner recovery method or an owner device still
     * trusted, and none of the owner's standing revocations of that key had seen it. The last
     * condition is what separates "the owner trusted the thief again" from "the owner's revocation
     * failed to kill an old endorsement" (Q2's graph), which the Alloy form cannot tell apart.
     */
    fun freshOwnerSponsor(statements: List<St>, cast: Map<Int, KeyRole>, v: Validity<Int, Int>): RuleStatement.Endorse<Int, Int>? {
        val closures = Closures(statements)
        val ownerRevocations = statements.filterIsInstance<RuleStatement.Revoke<Int, Int>>().filter { isHonestStatement(it, cast) && it.hash in v.counted }
        val dead = killed(statements)
        return statements.filterIsInstance<RuleStatement.Endorse<Int, Int>>().distinctBy { it.hash }.sortedBy { it.hash }.firstOrNull { e ->
            e.key in adversary(cast) && e.hash in v.counted && e.hash !in dead && isHonestStatement(e, cast) &&
                (cast[e.proposer] == KeyRole.Recovery || v.keys[e.proposer] == Rank.Trusted) &&
                ownerRevocations.none { it.key == e.key && e.hash in closures.down(it.hash) }
        }
    }

    fun p4(before: List<St>, after: List<St>, met: () -> Unit = {}): String? {
        if (restated) {
            // Restated: standing is permanent, and a killed endorsement stays killed.
            val was = rules.valid(before).counted
            if (was.isEmpty()) return null
            met()
            val now = rules.valid(after).counted
            val fell = was.filter { it !in now }.sorted()
            val revived = killed(before).filter { it !in killed(after) }.sorted()
            return if (fell.isEmpty() && revived.isEmpty()) null else "statements $fell stopped standing and endorsements $revived came back to life"
        }
        val removed = rules.removed(before)
        if (removed.isEmpty()) return null
        met()
        val nowRemoved = rules.removed(after)
        val nowValid = rules.valid(after).keys.keys
        val back = removed.filter { it !in nowRemoved || it in nowValid }
        return if (back.isEmpty()) null else "keys $back removed before the newest statement are back: removed ${nowRemoved.sorted()}, valid $nowValid"
    }

    /**
     * P5: with a recovery method in the inception, once it has revoked a stolen key and endorsed
     * an owner key N, N is valid and the persona not retired, whatever else is added, unless the
     * owner itself revoked N or retired the persona.
     *
     * Restated for the six rules (#3971 S1): *recovery can always establish a live owner key*. With
     * an owner recovery method in the inception and the persona not retired, that method, signing
     * each statement from its authority context, revokes every valid adversary key and then
     * endorses a fresh key; the fresh key is trusted and no adversary key is valid. The old form
     * asked that the key recovery endorsed survive, and a thief device revoking it concurrently
     * with recovery's revocation of that device keeps it dead (S1's 11 real failures): standing is
     * settled at signing. Recovery can still endorse another key, which is what this asks.
     */
    fun p5(statements: List<St>, cast: Map<Int, KeyRole>, met: () -> Unit = {}, fresh: () -> Int = freshAbove(statements)): String? {
        val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash } ?: return null
        val rms = inc.committed.filter { it.role == Committed.Role.Recovery && cast[it.key] == KeyRole.Recovery }.map { it.key }.toSet()
        if (restated) return recoveryEstablishes(statements, cast, inc, rms, met, fresh)
        return recoveryHolds(statements, cast, rms, met, "P5 (inception recovery method)")
    }

    /** P5 restated, as [p5] states it. Each recovery method the inception commits must manage it alone. */
    private fun recoveryEstablishes(
        statements: List<St>,
        cast: Map<Int, KeyRole>,
        inc: RuleStatement.Inception<Int, Int>,
        rms: Set<Int>,
        met: () -> Unit,
        fresh: () -> Int,
    ): String? {
        if (rms.isEmpty() || rules.valid(statements).retired) return null
        val adversary = adversary(cast)
        for (rm in rms.sorted()) {
            met()
            var g = statements
            for (t in rules.valid(statements).keys.keys.filter { it in adversary }.sorted()) {
                val ctx = rules.authorityContext(g, rm)
                // Revoking a stolen first key keeps the owner's keys it endorsed, as an owner would.
                val keep = if (t != inc.first) emptySet() else rules.valid(g).keys.keys.filter { cast[it] == KeyRole.Owner && it != t }.toSet()
                g = g + RuleStatement.Revoke(fresh(), RuleCausal.Recovery(ctx, revealedBy(rm)), rm, emptySet(), t, keep)
            }
            val ctx = rules.authorityContext(g, rm)
            g = g + RuleStatement.Endorse(fresh(), RuleCausal.Recovery(ctx, revealedBy(rm)), rm, emptySet(), FRESH_KEY, Rank.Trusted)
            val after = rules.valid(g)
            val left = after.keys.keys.filter { it in adversary }.sorted()
            if (after.retired || after.keys[FRESH_KEY] != Rank.Trusted || left.isNotEmpty()) {
                return "P5: recovery method $rm revoked every valid adversary key and endorsed a fresh key, yet the fresh key is " +
                    "${after.keys[FRESH_KEY] ?: "not valid"} and adversary keys $left stay valid (retired=${after.retired}, keys=${after.keys})"
            }
        }
        return null
    }

    /**
     * P5's survival clause, beside the restated P5 (the review of #4010, finding 1): a key recovery
     * established stays. An owner key `N`, not the first key, that an inception recovery method
     * endorsed after revoking every stolen key itself, from a context in which no adversary key is
     * valid, where the endorsement counts, stays trusted in every superset, whatever an adversary signs: a
     * revocation of `N` the adversary signed from a context that never saw `N` included (K3). Only
     * the owner can take it out: an owner revocation of `N`, or an owner retirement, releases it.
     * Restated P5 checks the instant after recovery writes; this checks every graph after it.
     */
    fun survival(statements: List<St>, cast: Map<Int, KeyRole>, met: () -> Unit = {}): String? {
        if (!restated) return null
        val adversary = adversary(cast)
        if (adversary.isEmpty()) return null
        val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash } ?: return null
        val rms = inc.committed.filter { cast[it.key] == KeyRole.Recovery }.map { it.key }.toSet()
        if (rms.isEmpty()) return null
        val honest = statements.filter { it !is RuleStatement.Receipt && isHonestStatement(it, cast) }
        if (honest.any { it is RuleStatement.Retire }) return null
        val ownerRevoked = honest.filterIsInstance<RuleStatement.Revoke<Int, Int>>().map { it.key }.toSet()
        val v = rules.valid(statements)
        val closures = Closures(statements)
        val established = statements.filterIsInstance<RuleStatement.Endorse<Int, Int>>().distinctBy { it.hash }.filter { en ->
            en.causal is RuleCausal.Recovery && en.proposer in rms && cast[en.key] == KeyRole.Owner && en.key != inc.first &&
                en.key !in ownerRevoked && en.hash in v.counted
        }
        val stolen = cast.filterValues { it == KeyRole.Stolen }.keys
        for (en in established.sortedBy { it.hash }) {
            val seen = closures.ofEntries(en.causal.context)
            val where = rules.valid(restrict(statements, seen))
            if (where.retired || where.keys.keys.any { it in adversary }) continue
            // Recovery after the theft: the method itself revoked every stolen key before endorsing.
            // A key the owner trusts later and a thief then takes is a new theft, not this one.
            val recovered = statements.filterIsInstance<RuleStatement.Revoke<Int, Int>>()
                .filter { it.hash in seen && it.proposer in rms && it.causal is RuleCausal.Recovery && it.hash in where.counted }.map { it.key }.toSet()
            if (!recovered.containsAll(stolen)) continue
            met()
            if (v.keys[en.key] != Rank.Trusted) {
                return "Survival: recovery method ${en.proposer} endorsed ${en.key} (#${en.hash}) where no adversary key was valid, yet ${en.key} is " +
                    "${v.keys[en.key] ?: "not valid"} now (keys=${v.keys}, retired=${v.retired})"
            }
        }
        return null
    }

    /**
     * P6: a recovery method an honest, counted amendment added satisfies P5 against a key stolen
     * after the amendment (every one of its statements has the amendment in its past), and P3
     * against one stolen before it. With [full], P5's half applies whatever the theft's timing
     * (the property Decided 29 narrowed; test-only).
     */
    fun p6(statements: List<St>, cast: Map<Int, KeyRole>, met: () -> Unit = {}, full: Boolean = false): String? {
        val closures = Closures(statements)
        // "Added by a counted amendment" means counted where it was signed. Asking that it still
        // count in the whole graph let a thief who un-counts it (rule 6, a cascade) silence P6.
        val amends = statements.filterIsInstance<RuleStatement.Amend<Int, Int>>().distinctBy { it.hash }.filter {
            isHonestStatement(it, cast) && it.hash in rules.valid(restrict(statements, closures.down(it.hash))).counted
        }
        for (amend in amends) {
            val rms = amend.added.filter { it.role == Committed.Role.Recovery && cast[it.key] == KeyRole.Recovery }.map { it.key }.toSet()
            if (rms.isEmpty()) continue
            val thief = statements.filter { cast[it.proposer] == KeyRole.Stolen }
            val stolenAfter = thief.all { amend.hash in closures.down(it.hash) }
            if (full || stolenAfter) {
                recoveryHolds(statements, cast, rms, met, "P6 (late recovery method, key stolen after it)")?.let { return it }
            } else {
                val acted = statements.any { isRecoverySigned(it, rms) && it is RuleStatement.Revoke }
                if (acted) p3(statements, cast, met)?.let { return "P6 (late recovery method, key stolen before it): $it" }
            }
        }
        return null
    }

    private fun isRecoverySigned(s: St, rms: Set<Int>) = s.causal is RuleCausal.Recovery && (s.coSigners + s.proposer).any { it in rms }

    private fun recoveryHolds(statements: List<St>, cast: Map<Int, KeyRole>, rms: Set<Int>, met: () -> Unit, label: String): String? {
        if (rms.isEmpty()) return null
        val stolen = cast.filterValues { it == KeyRole.Stolen }.keys
        val revokedStolen = statements.filterIsInstance<RuleStatement.Revoke<Int, Int>>().any { isRecoverySigned(it, rms) && it.key in stolen }
        if (!revokedStolen) return null
        // "A new key N": one the recovery method brought in, not an existing key it re-endorsed.
        val firsts = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().map { it.first }.toSet()
        val endorsements = statements.filterIsInstance<RuleStatement.Endorse<Int, Int>>()
        val endorsed = endorsements
            .filter { isRecoverySigned(it, rms) && cast[it.key] == KeyRole.Owner && it.key !in firsts }
            .filter { e -> endorsements.none { it.key == e.key && !isRecoverySigned(it, rms) } }
            .map { it.key }
            .toSet()
        val ownerRevoked = statements.filterIsInstance<RuleStatement.Revoke<Int, Int>>().filter { isHonestStatement(it, cast) }.map { it.key }.toSet()
        val ownerRetired = statements.any { it is RuleStatement.Retire && isHonestStatement(it, cast) }
        if (ownerRetired) return null
        val v = rules.valid(statements)
        for (n in endorsed.sorted()) {
            if (n in ownerRevoked) continue
            met()
            if (v.retired || n !in v.keys) return "$label: recovery revoked ${stolen.sorted()} and endorsed $n, yet $n is not valid (retired=${v.retired}, keys=${v.keys})"
        }
        return null
    }

    /**
     * P7: with a witness listed in the inception, a statement by an adversary key some revocation names,
     * receipted after that revocation's receipt and more than the grace window later, changes
     * nothing: removing it (and what rests on it) leaves the verdict as it is.
     */
    fun p7(statements: List<St>, cast: Map<Int, KeyRole>, met: () -> Unit = {}): String? {
        val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().firstOrNull() ?: return null
        val grace = inc.graceWindowMillis ?: return null
        val witnesses = inc.committed.filter { it.role == Committed.Role.Witness }.map { it.key }.toSet()
        if (witnesses.isEmpty()) return null
        val receipts = statements.filterIsInstance<RuleStatement.Receipt<Int, Int>>().filter { it.witness in witnesses }
        val revokes = statements.filterIsInstance<RuleStatement.Revoke<Int, Int>>()
        val closures = Closures(statements)
        val v = rules.valid(statements)
        for (s in statements) {
            if (s is RuleStatement.Receipt || s is RuleStatement.Inception) continue
            // P7 is about the thief's statements: "a statement by T".
            if (s.proposer !in adversary(cast)) continue
            val late = revokes.any { r ->
                r.key == s.proposer && s.hash !in closures.down(r.hash) && receipts.any { rr ->
                    rr.of == r.hash && receipts.any { rs -> rs.witness == rr.witness && rs.of == s.hash && rs.seq > rr.seq && rs.time - rr.time > grace }
                }
            }
            if (!late) continue
            met()
            val rest = statements.filter { it is RuleStatement.Receipt && it.of != s.hash || it !is RuleStatement.Receipt && s.hash !in closures.down(it.hash) }
            val without = rules.valid(rest)
            if (!same(statements, v, rest, without)) return "late statement #${s.hash} changes ${observe(rest, without)} into ${observe(statements, v)}"
        }
        return null
    }

    /** P8 along one edge: once a retirement counts, the persona stays retired with no key valid. */
    fun p8Edge(before: List<St>, after: List<St>, met: () -> Unit = {}): String? {
        if (!rules.valid(before).retired) return null
        met()
        val v = rules.valid(after)
        return if (v.retired && v.keys.isEmpty()) null else "the persona was retired and is back: retired=${v.retired}, keys=${v.keys}"
    }

    /**
     * P8's second clause: with a recovery method in the inception, no device-signed retirement
     * counts. With [full], any recovery method committed in the graph (the test-only full P8).
     */
    fun p8(statements: List<St>, met: () -> Unit = {}, full: Boolean = false): String? {
        val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().firstOrNull() ?: return null
        val v = rules.valid(statements)
        val inceptionRm = inc.committed.any { it.role == Committed.Role.Recovery }
        val anyRm = inceptionRm || statements.filterIsInstance<RuleStatement.Amend<Int, Int>>()
            .any { it.hash in v.counted && it.added.any { c -> c.role == Committed.Role.Recovery } }
        if (!(if (full) anyRm else inceptionRm)) return null
        val deviceRetires = statements.filter { it is RuleStatement.Retire && it.causal is RuleCausal.Device }
        if (deviceRetires.isEmpty()) return null
        met()
        val counted = deviceRetires.filter { it.hash in v.counted }
        return if (counted.isEmpty()) null else "a device-signed retirement #${counted.first().hash} counts with a recovery method committed"
    }

    /**
     * P9: every fork is reported, and a fork changes no other key's verdict by being a fork: a
     * leaf fork re-signed at a fresh seq on its key's chain leaves every other key as it was.
     */
    fun p9(statements: List<St>, met: () -> Unit = {}): String? {
        val v = rules.valid(statements)
        // Held statements are outside the closed set the verdict is about, so their forks are not "in X".
        val device = statements.filter { it.causal is RuleCausal.Device && it !is RuleStatement.Receipt && it.hash !in v.held }.distinctBy { it.hash }
        val byHash = device.associateBy { it.hash }
        fun seq(s: St) = (s.causal as RuleCausal.Device).seq
        val pairs = mutableListOf<Pair<St, St>>()
        device.groupBy { it.proposer to seq(it) }.toList().sortedWith(compareBy({ it.first.first }, { it.first.second })).forEach { (_, same) ->
            val sorted = same.sortedBy { it.hash }
            sorted.forEachIndexed { i, a -> sorted.drop(i + 1).forEach { b -> pairs += a to b } }
        }
        for ((a, b) in pairs) {
            met()
            if (v.forks.none { it.key == a.proposer && setOf(it.first, it.second) == setOf(a.hash, b.hash) }) {
                return "fork #${a.hash}/#${b.hash} of key ${a.proposer} is not reported: ${v.forks}"
            }
        }
        for (s in device) {
            val c = s.causal as RuleCausal.Device
            val intact = if (c.seq == 1L) c.prev == null else c.prev?.let { byHash[it] }?.let { it.proposer == s.proposer && seq(it) == c.seq - 1 } == true
            if (intact) continue
            met()
            if (v.forks.none { it.key == s.proposer && it.second == s.hash }) return "broken prev on #${s.hash} is not reported: ${v.forks}"
        }
        val named = statements.flatMap { it.causal.context.map { e -> e.hash } + listOfNotNull((it.causal as? RuleCausal.Device)?.prev) }.toSet()
        for ((_, b) in pairs) {
            if (b.hash in named || statements.any { it is RuleStatement.Receipt && it.of == b.hash }) continue
            met()
            val ownHeads = device.filter { it.proposer == b.proposer }
            val top = ownHeads.maxWith(compareBy<St> { seq(it) }.thenBy { -it.hash })
            val freshHash = statements.maxOf { it.hash } + 1
            val unforked = withCausal(b, freshHash, RuleCausal.Device(seq(top) + 1, top.hash, b.causal.context))
            val unforkedStatements = statements.map { if (it === b) unforked else it }
            val u = rules.valid(unforkedStatements)
            val others = (v.keys.keys + u.keys.keys).filter { it != b.proposer }.sorted()
            val diff = others.filter { v.keys[it] != u.keys[it] }
            val ov = observe(statements, v)
            val ou = observe(unforkedStatements, u)
            if (diff.isNotEmpty() || ov.retired != ou.retired || ov.recovery != ou.recovery || ov.witnesses != ou.witnesses) {
                return "fork #${b.hash} of key ${b.proposer} changes keys $diff by being a fork: $ou unforked vs $ov"
            }
        }
        return null
    }

    /**
     * The owner devices the owner still stands behind: trusted in some context, and neither
     * revoked nor made untrusted by an honest statement. A key the owner took out itself (revoked
     * it, or revoked the key it hung from) is not one of the owner's keys any more.
     */
    private fun standingOwnerDevices(statements: List<St>, cast: Map<Int, KeyRole>, closures: Closures): List<Int> {
        val all = statements.filter { it !is RuleStatement.Receipt }.distinctBy { it.hash }
        val honest = all.filter { it !is RuleStatement.Inception && isHonestStatement(it, cast) }
        val ownerRevoked = honest.filterIsInstance<RuleStatement.Revoke<Int, Int>>().map { it.key }.toSet()
        val full = rules.valid(statements)
        return honestDevices(cast).filter { h ->
            // A key trusted in the full verdict always stands, even one the owner removed and then
            // re-endorsed (the review of #4005, finding 1): excluding it hid a real P10 failure.
            if (full.keys[h] == Rank.Trusted) return@filter true
            if (h in ownerRevoked) return@filter false
            val everTrusted = all.any { s -> rules.valid(restrict(statements, closures.down(s.hash))).keys[h] == Rank.Trusted }
            everTrusted && honest.none { s ->
                val down = closures.down(s.hash)
                rules.valid(restrict(statements, down - s.hash)).keys[h] == Rank.Trusted &&
                    rules.valid(restrict(statements, down)).keys[h] != Rank.Trusted
            }
        }
    }

    /** [h]'s next statement's causal: its next `seq` and `prev`, over [entries]. */
    private fun nextCausal(g: List<St>, h: Int, entries: List<Entry<Int, Int>>): RuleCausal.Device<Int, Int> {
        val own = g.filter { it.causal is RuleCausal.Device && it.proposer == h }
        val head = own.maxWithOrNull(compareBy<St> { (it.causal as RuleCausal.Device).seq }.thenBy { -it.hash })
        val seq = head?.let { (it.causal as RuleCausal.Device).seq + 1 } ?: 1L
        return RuleCausal.Device(seq, head?.hash, entries)
    }

    /**
     * P10, the strong reading: every standing owner device ([standingOwnerDevices]) can add
     * revocations, each signed from its authority context as it then stands, that leave no
     * adversary key valid. A bounded search, not one strategy: up to one revocation more than
     * there are adversary keys (at most [P10_DEPTH]), each of any device key the context names,
     * the smallest valid adversary key first. Who must be able to answer, every such key or at
     * least one, is #3971's Q4; this keeps "every", which the F4 and N2 controls rest on.
     */
    fun p10(statements: List<St>, cast: Map<Int, KeyRole>, met: () -> Unit = {}, beforeTheft: Set<Int> = emptySet(), fresh: () -> Int): String? {
        val v = rules.valid(statements)
        val adversary = adversary(cast)
        if (v.retired || v.keys.keys.none { it in adversary }) return null
        val closures = Closures(statements)
        val depth = minOf(adversary.size + 1, P10_DEPTH)
        if (restated) {
            // Restated: some owner key with authority answers, a standing device or an inception recovery method.
            val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash }
            val rms = inc?.committed.orEmpty().filter { cast[it.key] == KeyRole.Recovery }.map { it.key }.sorted()
            val keys = standingOwnerDevices(statements, cast, closures) + rms
            if (keys.isEmpty()) return null
            met()
            return if (keys.any { answers(statements, it, adversary, depth, fresh, recovery = it in rms, honest = honestOf(cast, beforeTheft)) }) {
                null
            } else {
                "no owner key of $keys finds an answer of up to $depth revocations from its authority context; adversary keys stay valid: ${v.keys}"
            }
        }
        for (h in standingOwnerDevices(statements, cast, closures)) {
            met()
            if (!answers(statements, h, adversary, depth, fresh, honest = honestOf(cast, beforeTheft))) {
                return "owner key $h, once trusted, finds no answer of up to $depth revocations from its authority context; adversary keys stay valid: ${v.keys}"
            }
        }
        return null
    }

    private fun answers(g: List<St>, h: Int, adversary: Set<Int>, depth: Int, fresh: () -> Int, recovery: Boolean = false, honest: (St) -> Boolean): Boolean {
        val now = rules.valid(g)
        if (now.keys.keys.none { it in adversary }) return true
        if (depth == 0) return false
        val ctx = if (recovery) rules.authorityContext(g, h) else ownerContext(g, h, honest)
        val cl = Closures(g).ofEntries(ctx)
        val here = rules.valid(restrict(g, cl))
        // A recovery method has authority wherever the persona exists and is not retired.
        val authority = if (recovery) !here.retired && here.counted.isNotEmpty() else here.keys[h] == Rank.Trusted
        if (!authority) return false
        val named = g.filter { it.hash in cl }.flatMap { s ->
            when (s) {
                is RuleStatement.Inception -> listOf(s.first)
                is RuleStatement.Endorse -> listOf(s.key)
                else -> emptyList()
            }
        }.toSet() - h
        val validAdversary = now.keys.keys.filter { it in adversary }.sorted()
        val targets = validAdversary.filter { it in named } + named.filter { it !in validAdversary }.sorted()
        val causal = if (recovery) RuleCausal.Recovery(ctx, revealedBy(h)) else nextCausal(g, h, ctx)
        return targets.any { t -> answers(g + RuleStatement.Revoke(fresh(), causal, h, emptySet(), t, emptySet()), h, adversary, depth - 1, fresh, recovery, honest) }
    }

    private fun honestOf(cast: Map<Int, KeyRole>, beforeTheft: Set<Int>): (St) -> Boolean = { isHonestStatement(it, cast) || it.hash in beforeTheft }

    /**
     * Owner device [h]'s authority context. Under the six rules it is the Alloy model's honest
     * write: [h]'s own path is the endorsements of it an [honest] key signed, the pairings it took
     * part in, never a thief's endorsement of it (the review of #4005, finding 3).
     */
    private fun ownerContext(g: List<St>, h: Int, honest: (St) -> Boolean): List<Entry<Int, Int>> =
        if (six == null) rules.authorityContext(g, h) else ownContext(six, g, h, honest)


    /**
     * Acts, the honest write: once a thief holds a key, every honest key the owner still stands
     * behind can sign something that counts from its authority context. A standing owner device
     * ([standingOwnerDevices]) must be trusted there; a recovery method the inception commits, or
     * an honest amendment added where it counted, and that no honest statement removed, must have
     * a fresh endorsement count there. The generator drops a move that does not count where it is
     * signed; before this property that drop was silent, and it hid N5's precondition.
     *
     * A device whose key a standing statement reveals as a passkey's (#4066) cannot act, whatever
     * its authority context: the device writer refuses to sign with it ([PersonaGraph.revealedAsRecovery]),
     * since what it signed would stand only in a context that leaves the reveal out. A reveal is
     * permanent, so its failure is returned last: every other device and recovery method is still
     * checked in that state.
     */
    fun acts(statements: List<St>, cast: Map<Int, KeyRole>, met: () -> Unit = {}, beforeTheft: Set<Int> = emptySet(), fresh: () -> Int): String? {
        if (cast.values.none { it == KeyRole.Stolen || it == KeyRole.Minted }) return null
        val v = rules.valid(statements)
        if (v.retired) return null
        val closures = Closures(statements)
        val revealed = revealedKeys(statements, v)
        var revealedFailure: String? = null
        for (h in standingOwnerDevices(statements, cast, closures)) {
            met()
            if (h in revealed) {
                revealedFailure = revealedFailure ?: "owner key $h $REVEALED_AS_PASSKEY"
                continue
            }
            val cl = closures.ofEntries(ownerContext(statements, h, honestOf(cast, beforeTheft)))
            val here = rules.valid(restrict(statements, cl))
            if (here.keys[h] != Rank.Trusted) return "owner key $h cannot act: its authority context gives ${here.keys}"
        }
        val honest = statements.filter { it !is RuleStatement.Receipt && isHonestStatement(it, cast) }.distinctBy { it.hash }
        val inc = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().minByOrNull { it.hash } ?: return null
        val added = honest.filterIsInstance<RuleStatement.Amend<Int, Int>>()
            .filter { it.hash in rules.valid(restrict(statements, closures.down(it.hash))).counted }
            .flatMap { it.added }
        val removed = honest.filterIsInstance<RuleStatement.Amend<Int, Int>>().flatMap { it.removed }.map { it.key }.toSet()
        val rms = (inc.committed + added).filter { it.role == Committed.Role.Recovery && cast[it.key] == KeyRole.Recovery && it.key !in removed }.map { it.key }.toSet()
        for (r in rms.sorted()) {
            met()
            val ctx = rules.authorityContext(statements, r)
            val cl = closures.ofEntries(ctx)
            val endorse = RuleStatement.Endorse(fresh(), RuleCausal.Recovery(ctx, revealedBy(r)), r, emptySet(), FRESH_KEY, Rank.Trusted)
            if (endorse.hash !in rules.valid(restrict(statements, cl) + endorse).counted) {
                return "recovery method $r cannot act: an endorsement from its authority context ${ctxString(ctx)} does not count"
            }
        }
        return revealedFailure
    }

    /**
     * Disjoint (#4066): no key a standing statement reveals as the device key behind a passkey is a
     * valid device key. The Alloy model's `Disjoint`, on the whole graph of every state; met once
     * per graph with a standing reveal.
     */
    fun disjoint(statements: List<St>, met: () -> Unit = {}): String? {
        val v = rules.valid(statements)
        val revealed = revealedKeys(statements, v)
        if (revealed.isEmpty()) return null
        met()
        val both = revealed.filter { it in v.keys }.sorted()
        return if (both.isEmpty()) null else "keys $both are revealed as the keys behind passkeys by standing statements, and are valid devices: ${v.keys}"
    }

    /**
     * P12, signer-blindness (ruling B on #3971). Every copy of [statements] goes through the six
     * rules' [SignerMerge], decorated: a stranger's verifying co-signature ([OUTSIDER], twice), every
     * cast key's, a garbage entry, a garbage proposer entry ahead of the good one, and a second
     * verifying proposer signature. The decorated copies arrive ahead of the clean ones, alone, or one
     * statement's at a time, and reach four replicas: in order, reversed, and as two halves synced
     * either way. Three clauses, each a failure of its own:
     *
     * 1. *verdict*: every replica's store judges as the copies stripped to their layouts do (keys,
     *    retirement, counted, held and forks, and every cast key's honest write). The void attack
     *    breaks this.
     * 2. *replicas*: every replica stores the same bytes for every hash. Divergent stores break it.
     * 3. *size*: every stored statement keeps one signature, whatever the decoration. Growth breaks it.
     *
     * The engine's own arm: when [statements] carry co-signed copies ([Feature.StrangerCoSigns]),
     * the engine judges them as it judges their layouts.
     */
    fun p12(statements: List<St>, cast: Map<Int, KeyRole>, met: () -> Unit = {}): String? {
        val merge = six?.merge ?: return null
        val copies = statements.filter { it !is RuleStatement.Receipt }
        if (copies.isEmpty()) return null
        met()
        val layouts = copies.map { it.layout() }.distinctBy { it.hash }.sortedBy { it.hash }
        val keys = (cast.keys + layouts.map { it.proposer }).sorted()
        if (copies.any { it.coSigners.isNotEmpty() }) {
            verdictDiffers(layouts, statements, keys)?.let { return "P12 (engine): co-signed copies $it" }
        }
        fun base(s: St) = s.hash * 1_000L + 500
        fun clean(s: St) = WireCopy(s.layout(), listOf(ListedSignature(s.proposer, base(s), true)) + s.coSigners.sorted().map { ListedSignature(it, base(s) + it, true) })
        fun decorated(s: St) = WireCopy(
            s.layout(),
            listOf(ListedSignature(s.proposer, base(s) - 400, false), ListedSignature(s.proposer, base(s) + 7, true)) +
                (listOf(OUTSIDER, OUTSIDER) + cast.keys.sorted()).filter { it != s.proposer }.mapIndexed { i, k -> ListedSignature(k, base(s) + 10 + i, true) } +
                ListedSignature(GARBAGE_SIGNER, base(s) + 3, false),
        )
        val arrangements = listOf(
            "decorated copies first" to copies.map(::decorated) + copies.map(::clean),
            "decorated copies alone" to copies.map(::decorated),
        ) + copies.distinctBy { it.hash }.map { s -> "#${s.hash} decorated first" to listOf(decorated(s)) + copies.map(::clean) }
        for ((label, arrival) in arrangements) {
            val evens = arrival.filterIndexed { i, _ -> i % 2 == 0 }.fold(emptyMap<Int, StoredStatement>(), merge::receive)
            val odds = arrival.filterIndexed { i, _ -> i % 2 == 1 }.fold(emptyMap<Int, StoredStatement>(), merge::receive)
            val replicas = listOf(
                "in order" to arrival.fold(emptyMap(), merge::receive),
                "reversed" to arrival.reversed().fold(emptyMap(), merge::receive),
                "halves, odds into evens" to merge.sync(evens, odds),
                "halves, evens into odds" to merge.sync(odds, evens),
            )
            for ((replica, store) in replicas) {
                val judged = merge.judged(store)
                // The same input to a deterministic engine is the same verdict: compare only what differs.
                if (judged != layouts) verdictDiffers(layouts, judged, keys)?.let { return "P12 (verdict), $label, replica $replica: $it" }
            }
            val (firstName, firstStore) = replicas.first()
            replicas.drop(1).firstOrNull { it.second != firstStore }?.let { (name, store) ->
                return "P12 (replicas), $label: $firstName stores ${firstStore.values.map { it.signatures }} and $name ${store.values.map { it.signatures }}"
            }
            val grown = replicas.flatMap { (name, store) -> store.values.filter { it.signatures.size > 1 }.map { name to it } }.firstOrNull()
            if (grown != null) return "P12 (size), $label, replica ${grown.first}: #${grown.second.layout.hash} stores ${grown.second.signatures.size} signatures"
        }
        return null
    }

    /** How [got] judges differently from [want], or null when keys, retirement, counted, held, forks and every honest write agree. */
    private fun verdictDiffers(want: List<St>, got: List<St>, keys: List<Int>): String? {
        val a = rules.valid(want)
        val b = rules.valid(got)
        if (listOf(a.keys, a.retired, a.counted, a.held, a.forks) != listOf(b.keys, b.retired, b.counted, b.held, b.forks)) {
            return "judge keys=${b.keys} counted=${b.counted.sorted()} held=${b.held.sorted()}, the layouts keys=${a.keys} counted=${a.counted.sorted()} held=${a.held.sorted()}"
        }
        val differs = keys.firstOrNull { rules.authorityContext(want, it) != rules.authorityContext(got, it) } ?: return null
        return "give key $differs the honest write ${rules.authorityContext(got, differs)}, the layouts ${rules.authorityContext(want, differs)}"
    }

    /** Keys that only ever had ordinary endorsements, and are not a root. */
    private fun ordinaryKeys(statements: List<St>): Set<Int> {
        val endorsements = statements.filterIsInstance<RuleStatement.Endorse<Int, Int>>()
        val firsts = statements.filterIsInstance<RuleStatement.Inception<Int, Int>>().map { it.first }.toSet()
        return endorsements.map { it.key }.toSet().filter { k -> k !in firsts && endorsements.filter { it.key == k }.all { it.rank == Rank.Ordinary } }.toSet()
    }
}

/**
 * P11 on one honest run: the rule set's verdict on [graph] equals [HonestReference]'s on [run].
 * Neither lists a recovery method as a valid key (#3971 B), so nothing is filtered. A reference
 * throw is a failure, never a skip.
 */
internal fun p11(rules: RuleSet, graph: List<St>, run: HonestRun): String? {
    val expected = try {
        HonestReference.valid(run)
    } catch (refused: IllegalArgumentException) {
        return "the reference refuses the run: ${refused.message}"
    }
    val want = expected.mapValues { if (it.value == ReferenceRank.TRUSTED) Rank.Trusted else Rank.Ordinary }
    val got = rules.valid(graph).keys
    return if (got == want) null else "honest run ${run.actions} gives $got, the reference $want"
}

/** The honest actions of a sequential honest graph, in context order. Null if [graph] is not one. */
internal fun honestRunOf(graph: List<St>): HonestRun? {
    val closures = Closures(graph)
    val ordered = graph.filter { it !is RuleStatement.Receipt }.distinctBy { it.hash }.sortedBy { closures.down(it.hash).size }
    val inc = ordered.firstOrNull() as? RuleStatement.Inception<Int, Int> ?: return null
    if (inc.committed.any { it.role == Committed.Role.Witness } || inc.graceWindowMillis != null) return null
    val rms = inc.committed.map { it.key }.toSet()
    val actions = mutableListOf<HonestAction>(HonestAction.Incept(inc.first, rms))
    for (s in ordered.drop(1)) {
        val recovery = s.causal is RuleCausal.Recovery
        actions += when (s) {
            is RuleStatement.Endorse -> if (recovery) HonestAction.RecoverEndorse(s.proposer, s.key) else HonestAction.Endorse(s.proposer, s.key, s.rank == Rank.Trusted)
            is RuleStatement.Revoke -> if (recovery) HonestAction.RecoverRevoke(s.proposer, s.key, s.keep) else HonestAction.Revoke(s.proposer, s.key, s.keep)
            is RuleStatement.Retire -> HonestAction.Retire(s.proposer)
            else -> return null
        }
    }
    return HonestRun(actions)
}

internal fun withSigners(s: St, proposer: Int, coSigners: Set<Int>): St = when (s) {
    is RuleStatement.Endorse -> s.copy(proposer = proposer, coSigners = coSigners)
    is RuleStatement.Revoke -> s.copy(proposer = proposer, coSigners = coSigners)
    is RuleStatement.Amend -> s.copy(proposer = proposer, coSigners = coSigners)
    is RuleStatement.Retire -> s.copy(proposer = proposer, coSigners = coSigners)
    is RuleStatement.Abandon -> s.copy(proposer = proposer, coSigners = coSigners)
    // The inception's proposer is its first key, fixed by the layout.
    is RuleStatement.Inception -> s.copy(coSigners = coSigners)
    is RuleStatement.Receipt -> s
}

private fun withCausal(s: St, hash: Int, causal: RuleCausal<Int, Int>): St = when (s) {
    is RuleStatement.Endorse -> s.copy(hash = hash, causal = causal)
    is RuleStatement.Revoke -> s.copy(hash = hash, causal = causal)
    is RuleStatement.Amend -> s.copy(hash = hash, causal = causal)
    is RuleStatement.Retire -> s.copy(hash = hash, causal = causal)
    is RuleStatement.Abandon -> s.copy(hash = hash, causal = causal)
    is RuleStatement.Inception, is RuleStatement.Receipt -> s
}

/** Every signature as its own copy of the layout: the shape a merge of several peers' copies takes. */
private fun splitSigners(s: St): List<St> = when {
    s.coSigners.isEmpty() -> listOf(s)
    // The proposer is in the layout for both kinds (1.1 wire format), so a copy splits its co-signers only.
    else -> s.coSigners.sorted().map { withSigners(s, s.proposer, setOf(it)) }
}

private fun relabel(s: St, f: (Int) -> Int): St {
    fun c(causal: RuleCausal<Int, Int>): RuleCausal<Int, Int> = when (causal) {
        is RuleCausal.Device -> RuleCausal.Device(causal.seq, causal.prev?.let(f), causal.context.map { it.copy(hash = f(it.hash)) })
        is RuleCausal.Recovery -> RuleCausal.Recovery(causal.context.map { it.copy(hash = f(it.hash)) }, causal.reveals)
    }
    return when (s) {
        is RuleStatement.Inception -> s.copy(hash = f(s.hash))
        is RuleStatement.Endorse -> s.copy(hash = f(s.hash), causal = c(s.causal))
        is RuleStatement.Revoke -> s.copy(hash = f(s.hash), causal = c(s.causal))
        is RuleStatement.Amend -> s.copy(hash = f(s.hash), causal = c(s.causal))
        is RuleStatement.Retire -> s.copy(hash = f(s.hash), causal = c(s.causal))
        is RuleStatement.Abandon -> s.copy(hash = f(s.hash), causal = c(s.causal), abandoned = f(s.abandoned))
        is RuleStatement.Receipt -> s.copy(hash = f(s.hash), of = f(s.of))
    }
}

// ---------------------------------------------------------------------------------------------
// The enumerator.
// ---------------------------------------------------------------------------------------------

/**
 * The bounded model checker: every persona graph the generator below can build within a
 * [ModelBound] of keys and statements (receipts and signer copies count as statements), each
 * checked against P1–P11.
 *
 * **What is generated.** A graph starts from one of four inceptions: plain; with a recovery method
 * `RM`; with a witness `W` and a grace window; with a grace window and no witness (so only a
 * thief-named witness `Wx` can order it, F3's shape). Each step adds one statement:
 *
 * - **Owner devices** (honest) sign only from the rule set's [RuleSet.authorityContext], with the
 *   next `seq` and a correct `prev`, and only while trusted there. They endorse a fresh key (an
 *   owner key, or the one key a thief will steal, either rank), revoke a key their context names
 *   (keeping nothing, or the revoked key's owner endorsees), retire (when the inception commits no
 *   recovery method) and amend once to add a fresh recovery method, co-signed by every key valid
 *   in their context. In a graph with no adversary key, a key the full graph has removed no
 *   longer acts: that is the sequential owner P11 compares against.
 * - **Owner recovery methods** sign recovery statements from their authority context: revoke a
 *   device key, endorse a fresh owner key, retire.
 * - **Witnesses** receipt statements in any order, each receipt at the witness's next sequence
 *   number and either just after its previous receipt or more than the grace window after it, so
 *   rule 8 sees every relative order of a revocation and the statements it races (P7).
 * - **Adversary keys** (the stolen key `T` and keys it mints) sign with any context listed below,
 *   endorse fresh keys, revoke any owner key or recovery method their context names with `keep`
 *   ∅, {itself} or every adversary device key, amend (adding a recovery method `RMx` or a witness
 *   `Wx`, or removing any committed recovery method, alone or co-signed by every adversary key),
 *   retire, and abandon their own amendments. A revocation or retirement may instead fork the
 *   key's last dot. A held revocation and a held amendment carry a forward entry (a real hash at
 *   the wrong seq) or an unheld one (a hash nobody holds).
 * - **Adversary recovery methods** (`RMx`, named in an adversary amendment, counted or not) revoke
 *   owner keys, endorse fresh or adversary keys, retire, remove a committed recovery method, and
 *   re-sign the owner's recovery statements' content (under the 1.1 layout a new statement,
 *   with its own hash). An adversary device co-signs copies of owner recovery statements (#3974).
 *   Two shapes the 1.1 decoder refuses are never generated: a recovery-signed abandon, and an
 *   amendment entry both added and removed.
 * - **The review's shapes** (#3977), each a [Feature] generated where [ModelBound.shapes] lists
 *   it: a recovery method endorsing a key a thief then holds, or re-endorsing an owner key; RMx
 *   adding itself or a fresh recovery method, or removing every recovery method at once; an
 *   adversary device revoking another; a fork from exactly its twin's context; a skipped `seq` or
 *   a `prev` that is not the key's own; a thief co-signing an owner's amendment; and an owner
 *   device writing without having seen another owner device's newest statement.
 *
 * An honest move that would not count where it is signed is still not generated, but it is no
 * longer silent: [PersonaProperties.acts] reports an honest key that cannot act.
 *
 * **The pruning, cut by cut.** Each cut either loses nothing, or loses something stated here.
 *
 * 1. *Graphs, not sequences.* The rules are a function of the set, and P1 checks that separately,
 *    so a set reached by two orders is visited once. Hashes are content-addressed (one layout,
 *    one hash, whatever path built it), so two paths to one set give one state.
 * 2. *Key symmetry.* Fresh keys take the next unused id in order of first use, so no two states
 *    differ only by a renaming of keys.
 * 3. *Honest contexts are not chosen.* An owner key's context is its authority context, a function
 *    of the graph, so honest statements add no context branching. This is the spec's honest write
 *    path, not a cut of it.
 * 4. *One stolen key.* A single device is stolen. C3 needs two (the thief holds two keys the owner
 *    endorsed directly); it is checked as a fixed graph, and the bound does not reach it.
 * 5. *Adversary contexts are principal.* A thief's context is the closure of one statement it
 *    could have seen: any statement's own closure, an honest statement's closure joined with
 *    everything the adversary has signed, its own authority context (a device), or the full graph,
 *    normalised to one entry per replica as the honest writer emits them. When a recovery key has
 *    signed twice, the full graph is also offered with one seq-0 entry per recovery-signed
 *    statement, which the 1.1 wire format admits (#3974). A union of two incomparable closures,
 *    short of the whole graph, is not generated. Every counterexample in the reviews uses a
 *    principal context.
 * 6. *Adversary vocabulary.* `keep` is ∅, {itself} or every adversary key: a key outside the
 *    revoked key's endorsees has no effect on cuts, and owner keys kept by a thief are the owner's
 *    own win. A thief endorses trusted only: an ordinary key can do strictly less, and P2 gets
 *    its ordinary keys from the owner endorsing `T` as ordinary. A thief never re-endorses an
 *    owner key.
 * 7. *Receipts only where rule 8 reads them:* of revocations, and of statements whose signer some
 *    revocation names. A receipt of anything else is never consulted.
 * 8. *Forks only of revocations and retirements*, the two statement kinds whose double the reviews
 *    found (B2). Held statements only as a revocation and an amendment over the full context: a
 *    held statement is never judged, and those are the two kinds whose mere presence the engine
 *    reads (an amendment names a recovery method even uncounted).
 * 9. *No second inception.* A second inception has a different hash, so it is another persona,
 *    refused before the rules.
 */
internal object PersonaModelChecker {
    fun check(rules: RuleSet, bound: ModelBound): CheckReport = Enumeration(rules, bound, emptySet(), null).run()

    /** As [check], but every graph extends [scenario]'s fixed prefix, within the scenario's bound. */
    fun check(rules: RuleSet, scenario: Scenario, until: Set<Property> = emptySet(), baseline: RuleSet? = null, bound: ModelBound = scenario.bound): CheckReport =
        Enumeration(rules, bound, until, baseline, scenario).run()

    /**
     * As [check], but stops at the first violation of a property in [until]: for a positive control,
     * which needs one counterexample rather than the whole space. Its counts are partial. With a
     * [baseline], a violation is recorded only where the baseline holds the same property on the
     * same graph, so a mutant is caught by what it changed rather than by a hole it shares.
     */
    fun check(rules: RuleSet, bound: ModelBound, until: Set<Property>, baseline: RuleSet? = null): CheckReport =
        Enumeration(rules, bound, until, baseline).run()

    /**
     * Every property on one fixed graph: the state properties on each prefix of [statements] (in
     * the order given), the edge properties (P4, P8) between consecutive prefixes, and P11 against
     * [run] when one is given. Returns the first violation per property, and the properties whose
     * precondition some prefix met. [beforeTheft] is what a stolen key signed while the owner still
     * held it, honest as in the enumerator's InceptionStolen worlds; P10 and Acts read it.
     */
    fun checkGraph(
        rules: RuleSet,
        statements: List<RuleStatement<Int, Int>>,
        cast: Map<Int, KeyRole>,
        run: HonestRun? = null,
        full: Boolean = false,
        beforeTheft: Set<Int> = emptySet(),
    ): GraphVerdict {
        val props = PersonaProperties(rules, rules as? SixRules)
        val found = LinkedHashMap<Property, String>()
        val met = LinkedHashSet<Property>()
        var fresh = 2_000_000_000
        fun tick(p: Property): () -> Unit = { met += p }
        fun note(p: Property, detail: String?) { if (detail != null && p !in found) found[p] = detail }
        for (n in 1..statements.size) {
            val g = statements.take(n)
            note(Property.P1, props.p1(g, tick(Property.P1)))
            note(Property.P2, props.p2(g, cast, tick(Property.P2)))
            note(Property.P3, props.p3(g, cast, tick(Property.P3)))
            note(Property.P5, props.p5(g, cast, tick(Property.P5)) { fresh-- })
            note(Property.P6, props.p6(g, cast, tick(Property.P6), full))
            note(Property.P7, props.p7(g, cast, tick(Property.P7)))
            note(Property.P8, props.p8(g, tick(Property.P8), full))
            note(Property.P9, props.p9(g, tick(Property.P9)))
            note(Property.P10, props.p10(g, cast, tick(Property.P10), beforeTheft) { fresh-- })
            note(Property.Acts, props.acts(g, cast, tick(Property.Acts), beforeTheft) { fresh-- })
            note(Property.P12, props.p12(g, cast, tick(Property.P12)))
            note(Property.Survival, props.survival(g, cast, tick(Property.Survival)))
            note(Property.Disjoint, props.disjoint(g, tick(Property.Disjoint)))
            if (n > 1) {
                val before = statements.take(n - 1)
                note(Property.P4, props.p4(before, g, tick(Property.P4)))
                note(Property.P8, props.p8Edge(before, g, tick(Property.P8)))
            }
        }
        if (run != null) {
            met += Property.P11
            note(Property.P11, p11(rules, statements, run))
        }
        return GraphVerdict(found, met)
    }
}

/** [PersonaModelChecker.checkGraph]'s answer: the first violation of each property, and which preconditions held. */
internal class GraphVerdict(val violations: Map<Property, String>, val met: Set<Property>) {
    fun breaks(p: Property): Boolean = p in violations
    override fun toString(): String = if (violations.isEmpty()) "no violation (met: $met)" else violations.entries.joinToString("\n") { "${it.key}: ${it.value}" }
}

private const val GRACE = 100L

/** [h]'s six-rule authority context over its own path: the endorsements of [h] an [honest] key signed. */
private fun ownContext(six: SixRules, g: List<St>, h: Int, honest: (St) -> Boolean): List<Entry<Int, Int>> =
    six.authorityContext(g, h, g.filter { it is RuleStatement.Endorse && it.key == h && honest(it) }.map { it.hash }.toSet())

private class World(
    val statements: List<St>,
    /** Key id to role; ids are 1, 2, … in order of first use. */
    val cast: Map<Int, KeyRole>,
    /** Each device key's chain head. */
    val heads: Map<Int, Int>,
    /** Each witness's last receipt: (seq, time). */
    val clocks: Map<Int, Pair<Long, Long>>,
    /** Statements held for ever: those with a forward or unheld entry. */
    val poisoned: Set<Int>,
    /** Statements a key signed before the thief took it ([Feature.InceptionStolen]): honest, whatever the key's role now. */
    val beforeTheft: Set<Int> = emptySet(),
    /** A [Feature.StrangerCoSigns] graph: checked, never extended. */
    val decorated: Boolean = false,
) {
    val nextKey: Int get() = cast.size + 1
    val inception: RuleStatement.Inception<Int, Int> get() = statements.first() as RuleStatement.Inception<Int, Int>
    fun keysOf(role: KeyRole): List<Int> = cast.filterValues { it == role }.keys.sorted()
}

private class Move(
    val statement: St,
    val newKey: KeyRole? = null,
    val advances: Boolean = false,
    val clock: Pair<Long, Long>? = null,
    val poisoned: Boolean = false,
    val features: Set<Feature> = emptySet(),
)

/**
 * A scenario-scoped enumeration, as the Alloy model scopes its theft and recovery runs: a fixed
 * prefix, its honest statements signed from the rule set's authority context, then every graph
 * the generator can add within [bound]. Each reaches a property the plain bound reaches rarely or
 * never (P5 is met 0 times at (3, 6), P6's recovery half never, P7 only on the last statement),
 * and carries the review shapes that bound leaves out, each where its property lives.
 *
 * The bounds are what the default gate can afford: `RecoveryAfterLoss` at 4 keys and 6
 * statements with every shape was 1,607,182 states in 303 s on its own, so each scenario stops at
 * the shortest graph its property and mutants need. The deep task runs them larger.
 */
internal enum class Scenario(val bound: ModelBound, val passkeys: Map<Int, Int> = emptyMap()) {
    /**
     * `inc(O, RM)`; O→T. RM revokes T and endorses N (P5's precondition is four statements), and T
     * revokes N first (mutant 7's graph is five). Mutants 1 and 7.
     */
    RecoveryAfterLoss(ModelBound(keys = 4, statements = 5, graceWindows = false, shapes = Feature.defaultShapes + Feature.RecoveryReEndorse)),

    /** `inc(O, RM)`. RM endorses a key a thief then holds, which O revokes (N1, rule 7). */
    RecoveryEndorsedTheft(ModelBound(keys = 4, statements = 5, graceWindows = false, shapes = Feature.defaultShapes + Feature.StolenRecoveryEndorsed)),

    /**
     * `inc(O, RM)`; O→T; T: rev(O, keep{O, T}); T: amend(+RMx). The F2/N4/N5 family: RM answers,
     * RMx amends (N4a adds itself, N4b removes every recovery method), five keys and seven statements.
     */
    TheftWithRecoveryMethod(
        ModelBound(keys = 5, statements = 7, graceWindows = false, shapes = Feature.defaultShapes + Feature.RecoveryXAdds + Feature.RecoveryXMultiRemove),
    ),

    /** `inc(O)`; O: amend(+RM). A recovery method added later, then O→T, RM revokes T and endorses N: P6. */
    LateRecovery(ModelBound(keys = 4, statements = 5, graceWindows = false, shapes = Feature.defaultShapes)),

    /**
     * `inc(O, W, grace)`; O→T; O: rev(T); W receipts it. T's later statements, receipted late: P7
     * and mutant 8. Broken chains live here, where a thief's statements are few.
     */
    Witness(ModelBound(keys = 4, statements = 6, graceWindows = true, shapes = Feature.defaultShapes + Feature.BrokenChain)),

    // The v1-only scenarios the review of #4005 asked for (findings 2 and 3). Their bounds are v1's
    // space, so the gate over the original five leaves them out; the six-rule comparison runs them.

    /** `inc(O, RM)`. A recovery method endorses a key a thief then holds and re-endorses owner keys: the review's P10 hole needs both. */
    RecoveryReEndorseTheft(ModelBound(keys = 4, statements = 6, graceWindows = false, shapes = Feature.v1Shapes + Feature.RecoveryReEndorse + Feature.StolenRecoveryEndorsed, v1Only = true)),

    /** `inc(O, RM)`; O→A; then the thief holds O. A thief holding the inception key can kill endorsements before recovery acts. */
    InceptionStolen(ModelBound(keys = 4, statements = 6, graceWindows = false, shapes = Feature.v1Shapes + Feature.RecoveryReEndorse, v1Only = true)),

    /** `inc(O, RM)`; O→T1; O→T2; the thief holds both. */
    TwoDeviceTheft(ModelBound(keys = 5, statements = 6, graceWindows = false, shapes = Feature.v1Shapes, v1Only = true)),

    /**
     * `inc(O, RM)`, where RM is a passkey with owner key K (3) behind it (#4066); O→T. The owner or
     * the thief may endorse K, and every statement RM signs reveals it: the reveal rules and option
     * B's honest write. Run it with [passkeys], [SixRules.passkeys]'s map, which the enumeration
     * checks. Mutants `RevealUnchecked` (Disjoint) and `RecoveryWritesAll` (P5). Every world here
     * holds the thief, so P11, whose honest reference has no reveals, never runs in it.
     */
    PasskeyRecovery(
        ModelBound(keys = 5, statements = 6, graceWindows = false, shapes = Feature.v1Shapes + Feature.recoveryReEndorsement + Feature.passkeyShapes, v1Only = true),
        passkeys = mapOf(2 to 3),
    ),
    ;

    companion object {
        /** The five scenarios #4005 gates the candidate on: every statement kind, grace windows where they need them. */
        val original: List<Scenario> = entries.filter { !it.bound.v1Only }
    }
}

private class Enumeration(
    rules: RuleSet,
    private val bound: ModelBound,
    private val until: Set<Property>,
    baseline: RuleSet?,
    private val scenario: Scenario? = null,
) {
    private val six = rules as? SixRules
    private val rules = MemoRules(rules)

    init {
        // A passkey scenario's key ids are fixed by its prefix: rules that name other passkeys, or
        // none, would enumerate a world whose recovery method reveals nothing.
        if (six != null && scenario != null) require(six.passkeys == scenario.passkeys) { "$scenario needs SixRules(passkeys = ${scenario.passkeys}), not $six" }
    }

    /** The device keys behind the passkeys the rule set names: what [Feature.passkeyShapes] endorse. */
    private val passkeyKeys: List<Int> = six?.passkeys?.values.orEmpty().sorted()
    private val props = PersonaProperties(this.rules, six)
    private val base = baseline?.let { PersonaProperties(MemoRules(it), it as? SixRules) }
    private val causes = LinkedHashMap<String, Long>()
    private val unexplained = mutableListOf<Violation>()
    private val baseRules = baseline
    private val layouts = HashMap<List<Any?>, Int>()
    private var nextHash = 1
    private val byHash = HashMap<Int, St>()
    private val downMemo = HashMap<Int, Set<Int>>()
    private val visited = HashSet<Fingerprint>()
    private val visits = Feature.entries.associateWith { 0L }.toMutableMap()
    private val met = Property.entries.associateWith { 0L }.toMutableMap()
    private val counts = Property.entries.associateWith { 0L }.toMutableMap()
    private val kept = Property.entries.associateWith { mutableListOf<Violation>() }
    private var states = 0L
    private var freshAnswer = 1_000_000_000

    fun run(): CheckReport {
        val started = TimeSource.Monotonic.markNow()
        val o = 1
        when {
            scenario != null -> visit(prefix(scenario))
            bound.v1Only -> {
                visit(initial(o, emptyMap(), null))
                visit(initial(o, mapOf(2 to KeyRole.Recovery), null))
                // The thief holds the inception key from the start: the owner has only its recovery method.
                if (Feature.InceptionStolen in bound.shapes) visit(recast(initial(o, mapOf(2 to KeyRole.Recovery), null), o, KeyRole.Stolen))
            }
            bound.graceWindows -> {
                visit(initial(o, emptyMap(), null))
                visit(initial(o, mapOf(2 to KeyRole.Recovery), null))
                visit(initial(o, mapOf(2 to KeyRole.Witness), GRACE))
                visit(initial(o, emptyMap(), GRACE))
            }
            else -> {
                visit(initial(o, emptyMap(), null))
                visit(initial(o, mapOf(2 to KeyRole.Recovery), null))
                visit(initial(o, mapOf(2 to KeyRole.Witness), null))
            }
        }
        return CheckReport(
            violations = Property.entries.flatMap { kept.getValue(it) },
            visits = visits.toMap(),
            preconditionsMet = met.toMap(),
            violationCounts = counts.toMap(),
            states = states,
            millis = started.elapsedNow().inWholeMilliseconds,
            causes = causes.toMap(),
            unexplained = unexplained.toList(),
        )
    }

    private fun initial(o: Int, committed: Map<Int, KeyRole>, grace: Long?): World {
        val commitments = committed.map { (k, role) -> Committed(k, if (role == KeyRole.Recovery) Committed.Role.Recovery else Committed.Role.Witness) }.toSet()
        val payload = listOf(o, commitments.sortedBy { it.key }, grace)
        val hash = layouts.getOrPut(listOf<Any?>("inception", payload)) { nextHash++ }
        val inc = RuleStatement.Inception<Int, Int>(hash, o, commitments, grace)
        byHash[hash] = inc
        val cast = linkedMapOf(o to KeyRole.Owner) + committed
        return World(listOf(inc), cast, mapOf(o to hash), emptyMap(), emptySet())
    }

    /**
     * [s]'s prefix, statement by statement, through the walk's own builder, so a prefix statement
     * and the same statement reached by the walk share one hash. Keys are numbered as the walk
     * numbers them: O is 1, the inception's commitment 2, then in order of first use.
     */
    private fun prefix(s: Scenario): World {
        val o = 1
        return when (s) {
            Scenario.RecoveryAfterLoss -> honest(initial(o, mapOf(2 to KeyRole.Recovery), null), o, KeyRole.Stolen) { h, c -> RuleStatement.Endorse(h, c, o, emptySet(), 3, Rank.Trusted) }
            Scenario.RecoveryEndorsedTheft -> initial(o, mapOf(2 to KeyRole.Recovery), null)
            Scenario.TheftWithRecoveryMethod -> {
                val t = 3
                var w = honest(initial(o, mapOf(2 to KeyRole.Recovery), null), o, KeyRole.Stolen) { h, c -> RuleStatement.Endorse(h, c, o, emptySet(), t, Rank.Trusted) }
                w = thief(w, t, null) { h, c -> RuleStatement.Revoke(h, c, t, emptySet(), o, setOf(o, t)) }
                thief(w, t, KeyRole.RecoveryX) { h, c -> RuleStatement.Amend(h, c, t, emptySet(), setOf(Committed(4, Committed.Role.Recovery)), emptySet()) }
            }
            Scenario.LateRecovery -> honest(initial(o, emptyMap(), null), o, KeyRole.Recovery) { h, c ->
                RuleStatement.Amend(h, c, o, emptySet(), setOf(Committed(2, Committed.Role.Recovery)), emptySet())
            }
            Scenario.Witness -> {
                val t = 3
                var w = honest(initial(o, mapOf(2 to KeyRole.Witness), GRACE), o, KeyRole.Stolen) { h, c -> RuleStatement.Endorse(h, c, o, emptySet(), t, Rank.Trusted) }
                w = honest(w, o, null) { h, c -> RuleStatement.Revoke(h, c, o, emptySet(), t, emptySet()) }
                val revocation = w.statements.last()
                val hash = layouts.getOrPut(listOf("receipt", 2, revocation.hash, 1L, 1L)) { nextHash++ }
                val receipt = RuleStatement.Receipt<Int, Int>(hash, 2, revocation.hash, 1L, 1L)
                byHash.getOrPut(hash) { receipt }
                apply(w, Move(receipt, clock = 1L to 1L))
            }
            Scenario.RecoveryReEndorseTheft -> initial(o, mapOf(2 to KeyRole.Recovery), null)
            Scenario.InceptionStolen -> {
                val w = honest(initial(o, mapOf(2 to KeyRole.Recovery), null), o, KeyRole.Owner) { h, c -> RuleStatement.Endorse(h, c, o, emptySet(), 3, Rank.Trusted) }
                recast(w, o, KeyRole.Stolen)
            }
            Scenario.TwoDeviceTheft -> {
                val w = honest(initial(o, mapOf(2 to KeyRole.Recovery), null), o, KeyRole.Stolen) { h, c -> RuleStatement.Endorse(h, c, o, emptySet(), 3, Rank.Trusted) }
                honest(w, o, KeyRole.Stolen) { h, c -> RuleStatement.Endorse(h, c, o, emptySet(), 4, Rank.Trusted) }
            }
            Scenario.PasskeyRecovery -> {
                // K, the owner's key behind the passkey, is cast from the start, endorsed by nobody yet.
                val (rm, k) = s.passkeys.entries.single().toPair()
                val base = initial(o, mapOf(rm to KeyRole.Recovery), null)
                val w = World(base.statements, base.cast + (k to KeyRole.Owner), base.heads, base.clocks, base.poisoned)
                honest(w, o, KeyRole.Stolen) { h, c -> RuleStatement.Endorse(h, c, o, emptySet(), w.nextKey, Rank.Trusted) }
            }
        }
    }

    /** Owner device [k]'s authority context; under the six rules, from its own honest path as the properties read it. */
    private fun ownerContext(w: World, k: Int): List<Entry<Int, Int>> =
        if (six == null) rules.authorityContext(w.statements, k) else ownContext(six, w.statements, k) { w.cast[it.proposer]?.honest == true || it.hash in w.beforeTheft }

    /** [w] with [key] now held by [role]: the owner's device passing to the thief. */
    private fun recast(w: World, key: Int, role: KeyRole): World =
        World(w.statements, w.cast + (key to role), w.heads, w.clocks, w.poisoned, w.beforeTheft + w.statements.filter { it.proposer == key }.map { it.hash })

    /** An owner device's prefix statement, signed from its authority context. */
    private fun honest(w: World, k: Int, newKey: KeyRole?, make: (Int, RuleCausal<Int, Int>) -> St): World {
        val causal = deviceCausal(w, k, ownerContext(w, k), fork = false) ?: error("no causal for $k")
        return apply(w, Move(build("prefix", k, causal, null) { make(it, causal) }, newKey, advances = true))
    }

    /** A thief's prefix statement, signed from everything it holds. */
    private fun thief(w: World, a: Int, newKey: KeyRole?, make: (Int, RuleCausal<Int, Int>) -> St): World {
        val causal = deviceCausal(w, a, entriesCovering(w.statements, usable(w).map { it.hash }.toSet()), fork = false) ?: error("no causal for $a")
        return apply(w, Move(build("prefix", a, causal, null) { make(it, causal) }, newKey, advances = true))
    }

    // ---- the walk ----

    private fun done(): Boolean = until.any { counts.getValue(it) > 0 }

    private fun visit(w: World) {
        if (done()) return
        if (!visited.add(stateKey(w))) return
        states++
        checkState(w)
        if (w.decorated || w.statements.size >= bound.statements) return
        for ((child, features) in children(w)) {
            checkEdge(w, child)
            if (stateKey(child) !in visited) features.forEach { visits[it] = visits.getValue(it) + 1 }
            visit(child)
        }
    }

    /** The statements, as a set, and every key's role: one endorsement makes an owner key or the stolen one. */
    private fun stateKey(w: World): Fingerprint =
        Fingerprint.of(w.statements.map(::codeOf).sorted() + w.cast.map { (k, role) -> -(k.toLong() * 16 + role.ordinal) })

    private fun record(property: Property, graph: List<St>, detail: String) {
        counts[property] = counts.getValue(property) + 1
        if (detail.startsWith("[Acts: other")) {
            unexplained += Violation(property, graph, detail)
            unexplained.sortBy { it.graph.size }
            while (unexplained.size > 3) unexplained.removeAt(unexplained.size - 1)
        }
        val list = kept.getValue(property)
        if (list.size < 3 || graph.size < list.maxOf { it.graph.size }) {
            list += Violation(property, graph, detail)
            list.sortBy { it.graph.size }
            while (list.size > 3) list.removeAt(list.size - 1)
        }
    }

    private fun tick(property: Property): () -> Unit = { met[property] = met.getValue(property) + 1 }

    /** Checks [property] with [test]; with a baseline, a violation the baseline shares is not recorded. */
    private fun test(property: Property, graph: List<St>, cast: Map<Int, KeyRole> = emptyMap(), beforeTheft: Set<Int> = emptySet(), test: (PersonaProperties, () -> Unit) -> String?) {
        // A stopping run checks only the properties it stops on; its other counts stay zero.
        if (until.isNotEmpty() && property !in until) return
        val detail = test(props, tick(property)) ?: return
        if (base != null && test(base) {} != null) return
        // Under the six rules an Acts failure is classified by its cause, as P11's are.
        val cause = when {
            six == null -> null
            property == Property.Acts -> "Acts: " + actsCause(rules, six, graph, cast, beforeTheft, detail)
            else -> null
        }
        if (cause != null) causes[cause] = (causes[cause] ?: 0L) + 1
        record(property, graph, if (cause == null) detail else "[$cause] $detail")
    }

    private fun checkState(w: World) {
        val g = w.statements
        val cast = w.cast
        test(Property.P1, g) { p, t -> p.p1(g, t) }
        test(Property.P2, g) { p, t -> p.p2(g, cast, t) }
        test(Property.P3, g) { p, t -> p.p3(g, cast, t) }
        test(Property.P5, g, cast) { p, t -> p.p5(g, cast, t) { freshAnswer++ } }
        test(Property.P6, g) { p, t -> p.p6(g, cast, t) }
        test(Property.P7, g) { p, t -> p.p7(g, cast, t) }
        test(Property.P8, g) { p, t -> p.p8(g, t) }
        test(Property.P9, g) { p, t -> p.p9(g, t) }
        test(Property.P10, g) { p, t -> p.p10(g, cast, t, w.beforeTheft) { freshAnswer++ } }
        test(Property.Acts, g, cast, w.beforeTheft) { p, t -> p.acts(g, cast, t, w.beforeTheft) { freshAnswer++ } }
        test(Property.P12, g) { p, t -> p.p12(g, cast, t) }
        test(Property.Survival, g) { p, t -> p.survival(g, cast, t) }
        test(Property.Disjoint, g) { p, t -> p.disjoint(g, t) }
        if ((until.isEmpty() || Property.P11 in until) && honestOnly(w) && sequential(g)) {
            val run = honestRunOf(g)
            if (run != null) {
                tick(Property.P11)()
                p11(rules, g, run)?.let { detail ->
                    if (baseRules == null || p11(baseRules, g, run) == null) {
                        record(Property.P11, g, detail)
                    }
                }
            }
        }
    }

    private fun checkEdge(before: World, after: World) {
        val a = after.statements
        test(Property.P4, a) { p, t -> p.p4(before.statements, a, t) }
        test(Property.P8, a) { p, t -> p.p8Edge(before.statements, a, t) }
    }

    private fun honestOnly(w: World) = w.cast.values.all { it.honest && it != KeyRole.Witness } &&
        w.statements.none { it is RuleStatement.Amend || it is RuleStatement.Receipt }

    private fun sequential(g: List<St>): Boolean {
        val ordered = g.distinctBy { it.hash }.map { down(it.hash) }.sortedBy { it.size }
        return ordered.withIndex().all { (i, d) -> d.size == i + 1 && (i == 0 || d.containsAll(ordered[i - 1])) }
    }

    // ---- closures and contexts ----

    private fun down(hash: Int): Set<Int> {
        downMemo[hash]?.let { return it }
        val s = byHash[hash] ?: return setOf(hash)
        val out = LinkedHashSet<Int>()
        out += hash
        s.causal.context.forEach { out += down(it.hash) }
        (s.causal as? RuleCausal.Device)?.prev?.let { out += down(it) }
        downMemo[hash] = out
        return out
    }

    private fun closureOf(entries: List<Entry<Int, Int>>): Set<Int> = entries.flatMapTo(LinkedHashSet()) { down(it.hash) }

    private fun validIn(w: World, set: Set<Int>): Validity<Int, Int> = rules.valid(restrict(w.statements, set))

    /** Keys a closure mentions as device keys: the first key and every endorsed key. */
    private fun devicesIn(w: World, set: Set<Int>): Set<Int> = w.statements.filter { it.hash in set }.flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> listOf(s.first)
            is RuleStatement.Endorse -> listOf(s.key)
            else -> emptyList()
        }
    }.toSet()

    private fun committedIn(w: World, set: Set<Int>): Set<Int> = w.statements.filter { it.hash in set }.flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> s.committed.map { it.key }
            is RuleStatement.Amend -> s.added.map { it.key }
            else -> emptyList()
        }
    }.toSet()

    private fun usable(w: World): List<St> =
        w.statements.filter { it !is RuleStatement.Receipt && it.hash !in w.poisoned }.distinctBy { it.hash }

    /**
     * Cut 5's contexts for an adversary key, as closures, smallest first: everything the thief's
     * keys have signed, joined with the closure of one owner statement (how much of the owner's
     * history it claims to have seen); and the whole graph.
     */
    private fun adversaryContexts(w: World, a: Int): List<Pair<Set<Int>, List<Entry<Int, Int>>>> {
        val theirs = usable(w).filter { w.cast[it.proposer]?.honest == false }.flatMapTo(LinkedHashSet()) { down(it.hash) }
        val options = LinkedHashSet<Set<Int>>()
        options += usable(w).map { it.hash }.toSet()
        usable(w).filter { w.cast[it.proposer]?.honest == true }.forEach { options += down(it.hash) + theirs }
        // Normalised through the entries the honest writer would emit: one per replica.
        val principal = options.map { entriesCovering(w.statements, it) }
            .map { closureOf(it) to it }
            .filter { (cl, _) -> w.inception.hash in cl && cl.none { h -> h in w.poisoned } }
            .distinctBy { it.first }
            .sortedWith(compareBy<Pair<Set<Int>, List<Entry<Int, Int>>>> { it.first.size }.thenBy { it.first.sorted().joinToString(",") })
        // The wire admits several seq-0 entries for one recovery key (#3974's codec): the whole graph
        // again, naming every recovery-signed statement, when some recovery key has signed twice.
        val recovery = usable(w).filter { it.causal is RuleCausal.Recovery }
        val multi = if (recovery.groupBy { it.proposer }.any { it.value.size > 1 }) {
            val full = usable(w).map { it.hash }.toSet()
            val entries = (entriesCovering(w.statements, full) + recovery.map(::entryOf)).distinct().sortedWith(compareBy({ it.replica }, { it.seq }, { it.hash }))
            listOf(closureOf(entries) to entries)
        } else {
            emptyList()
        }
        return principal + multi
    }

    // ---- statement builders: one layout, one hash ----

    /**
     * One layout, one hash. The layout is the statement with its co-signers dropped: every kind,
     * device- or recovery-signed, names its proposer (the 1.1 wire format puts a recovery
     * statement's signer in its layout, `0x02 · signer · context`), so copies by two different
     * recovery keys are two statements, and only co-signatures merge into one.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun build(kind: String, proposer: Int, causal: RuleCausal<Int, Int>, payload: Any?, make: (Int) -> St): St {
        val unsigned = make(0)
        val layout = listOf<Any?>(withSigners(unsigned, unsigned.proposer, emptySet()))
        val hash = layouts.getOrPut(layout) { nextHash++ }
        val s = make(hash)
        if (hash !in byHash) byHash[hash] = s
        return s
    }

    private fun deviceCausal(w: World, key: Int, entries: List<Entry<Int, Int>>, fork: Boolean): RuleCausal<Int, Int>? {
        val head = w.heads[key]?.let { byHash[it] }
        val headCausal = head?.causal as? RuleCausal.Device
        return if (fork) {
            headCausal?.let { RuleCausal.Device(it.seq, it.prev, entries) }
        } else {
            RuleCausal.Device((headCausal?.seq ?: 0L) + 1, head?.hash, entries)
        }
    }

    private fun apply(w: World, m: Move): World {
        val s = m.statement
        val cast = if (m.newKey != null) w.cast + (w.nextKey to m.newKey) else w.cast
        val heads = if (m.advances) w.heads + (s.proposer to s.hash) else w.heads
        val clocks = if (m.clock != null) w.clocks + (s.proposer to m.clock) else w.clocks
        val poisoned = if (m.poisoned) w.poisoned + s.hash else w.poisoned
        return World(w.statements + s, cast, heads, clocks, poisoned, w.beforeTheft)
    }

    private fun featuresOf(s: St, fork: Boolean = false): Set<Feature> = buildSet {
        when (s) {
            is RuleStatement.Revoke -> if (s.keep.isNotEmpty()) add(Feature.KeepNonEmpty)
            is RuleStatement.Amend -> add(Feature.Amendment)
            is RuleStatement.Retire -> add(Feature.Retirement)
            is RuleStatement.Abandon -> add(Feature.Abandon)
            is RuleStatement.Receipt -> add(Feature.Receipt)
            else -> {}
        }
        if (s.causal is RuleCausal.Recovery && s !is RuleStatement.Receipt) add(Feature.RecoveryMethod)
        if (fork) add(Feature.Fork)
    }

    // ---- moves ----

    private fun children(w: World): List<Pair<World, Set<Feature>>> {
        val moves = mutableListOf<Move>()
        val roomForKey = w.cast.size < bound.keys
        moves += ownerMoves(w, roomForKey)
        moves += recoveryMoves(w, roomForKey)
        for (x in w.keysOf(KeyRole.Witness) + w.keysOf(KeyRole.WitnessX)) moves += receipts(w, x)
        for (a in w.keysOf(KeyRole.Stolen) + w.keysOf(KeyRole.Minted)) moves += adversaryDevice(w, a, roomForKey)
        for (a in w.keysOf(KeyRole.RecoveryX)) moves += adversaryRecovery(w, a, roomForKey)
        return moves.map { apply(w, it) to it.features } + strangerCoSigns(w)
    }

    /**
     * [Feature.StrangerCoSigns]: one copy of one statement, co-signed by a cast key or [OUTSIDER],
     * ahead of the original or in its place. It takes the graph's last statement slot, so the copy
     * is checked against every property and P12's engine arm, and the graph is not extended.
     */
    private fun strangerCoSigns(w: World): List<Pair<World, Set<Feature>>> {
        if (Feature.StrangerCoSigns !in bound.shapes || w.statements.size != bound.statements - 1) return emptyList()
        if (w.statements.any { it.coSigners.isNotEmpty() }) return emptyList()
        val out = mutableListOf<Pair<World, Set<Feature>>>()
        for ((i, s) in w.statements.withIndex()) {
            if (s is RuleStatement.Receipt || s.hash in w.poisoned) continue
            for (k in (w.cast.keys + OUTSIDER).sorted()) {
                if (k == s.proposer) continue
                val copy = withSigners(s, s.proposer, setOf(k))
                val ahead = w.statements.take(i) + copy + w.statements.drop(i)
                val instead = w.statements.take(i) + copy + w.statements.drop(i + 1)
                for (statements in listOf(ahead, instead)) {
                    out += World(statements, w.cast, w.heads, w.clocks, w.poisoned, w.beforeTheft, decorated = true) to setOf(Feature.StrangerCoSigns)
                }
            }
        }
        return out
    }

    private fun ownerMoves(w: World, roomForKey: Boolean): List<Move> {
        val moves = mutableListOf<Move>()
        val v = rules.valid(w.statements)
        val honestWorld = w.cast.values.all { it.honest }
        val incRm = w.inception.committed.any { it.role == Committed.Role.Recovery }
        val honestRevoked = w.statements.filterIsInstance<RuleStatement.Revoke<Int, Int>>()
            .filter { it.hash in v.counted && w.cast[it.proposer]?.honest == true }.map { it.key }.toSet()
        val honestAmends = w.statements.count { it is RuleStatement.Amend && w.cast[it.proposer]?.honest == true }
        val revealed = revealedKeys(w.statements, v)
        for (k in w.keysOf(KeyRole.Owner)) {
            if (k in honestRevoked) continue
            // The device writer refuses to sign with a key a standing statement reveals as a passkey's
            // (#4066). Under the six rules it reaches no graph the walk would not: what the key signs
            // from a context that leaves the reveal out, it could sign before the reveal, and a graph
            // is a set (cut 1). Measured on #4124: PasskeyRecovery is 104,753 states with this line
            // and without it. Under a mutant it prunes (RevealUnchecked 106,789 against 106,885).
            if (k in revealed) continue
            if (honestWorld && v.keys[k] != Rank.Trusted) continue
            val ctx = ownerContext(w, k)
            val cl = closureOf(ctx)
            if (Feature.ConcurrentHonest in bound.shapes) moves += concurrentOwnerMoves(w, k, cl)
            val vc = validIn(w, cl)
            if (vc.keys[k] != Rank.Trusted) continue
            val causal = deviceCausal(w, k, ctx, fork = false) ?: continue
            fun dev(kind: String, payload: Any?, newKey: KeyRole? = null, extra: Set<Feature> = emptySet(), make: (Int) -> St) {
                val s = build(kind, k, causal, payload, make)
                if (countsWhereSigned(w, cl, s)) moves += Move(s, newKey, advances = true, features = featuresOf(s) + extra)
            }
            if (roomForKey) {
                val n = w.nextKey
                val stolen = w.keysOf(KeyRole.Stolen).size
                val roles = if (stolen == 0 || (stolen == 1 && Feature.SecondStolen in bound.shapes)) listOf(KeyRole.Owner, KeyRole.Stolen) else listOf(KeyRole.Owner)
                for (role in roles) for (rank in listOf(Rank.Trusted, Rank.Ordinary)) {
                    val extra = if (role == KeyRole.Stolen && stolen == 1) setOf(Feature.SecondStolen) else emptySet()
                    dev("endorse", listOf(n, rank), role, extra) { RuleStatement.Endorse(it, causal, k, emptySet(), n, rank) }
                }
            }
            val removedHere = removedByCountedRevocations(restrict(w.statements, cl), vc)
            for (t in devicesIn(w, cl).sorted()) {
                if (t == k || t in removedHere) continue
                val ownerEndorsees = w.statements.filterIsInstance<RuleStatement.Endorse<Int, Int>>()
                    .filter { it.hash in cl && it.proposer == t && w.cast[it.key] == KeyRole.Owner }.map { it.key }.toSet()
                for (keep in listOf(emptySet(), ownerEndorsees).distinct()) {
                    dev("revoke", listOf(t, keep.sorted())) { RuleStatement.Revoke(it, causal, k, emptySet(), t, keep) }
                }
            }
            if (Feature.OwnerReEndorse in bound.shapes) {
                // S1's promise: an owner's device a thief killed is re-endorsed, not re-keyed. Any
                // owner key the context names, once per signer.
                val already = w.statements.filterIsInstance<RuleStatement.Endorse<Int, Int>>().filter { it.proposer == k }.map { it.key }.toSet()
                for (t in devicesIn(w, cl).filter { it != k && w.cast[it] == KeyRole.Owner && it !in already }.sorted()) {
                    dev("endorse", listOf(t, Rank.Trusted), extra = setOf(Feature.OwnerReEndorse)) { RuleStatement.Endorse(it, causal, k, emptySet(), t, Rank.Trusted) }
                }
            }
            if (Feature.PasskeyKeyEndorsedByOwner in bound.shapes) {
                // The owner's misuse option B accepts: endorsing the key behind its own passkey.
                val already = w.statements.filter { it is RuleStatement.Endorse && it.proposer == k }.map { (it as RuleStatement.Endorse).key }.toSet()
                for (behind in passkeyKeys.filter { it != k && it !in already }) {
                    dev("endorse", listOf(behind, Rank.Trusted), extra = setOf(Feature.PasskeyKeyEndorsedByOwner)) { RuleStatement.Endorse(it, causal, k, emptySet(), behind, Rank.Trusted) }
                }
            }
            if (!incRm) dev("retire", null) { RuleStatement.Retire(it, causal, k, emptySet()) }
            if (roomForKey && honestAmends == 0 && !bound.v1Only) {
                val added = setOf(Committed(w.nextKey, Committed.Role.Recovery))
                val co = vc.keys.keys - k
                dev("amend", listOf(added.toList(), emptyList<Committed<Int>>()), KeyRole.Recovery) {
                    RuleStatement.Amend(it, causal, k, co, added, emptySet())
                }
            }
        }
        return moves
    }

    /**
     * [Feature.ConcurrentHonest]: owner key [k] signs from [cl], its authority context, minus the
     * newest statement of another owner device that nothing else in [cl] has seen yet, as if the
     * two devices wrote at once. Only a fresh trusted endorsement and revocations keeping nothing:
     * the race between two honest writers, not every honest move again.
     */
    private fun concurrentOwnerMoves(w: World, k: Int, cl: Set<Int>): List<Move> {
        val out = mutableListOf<Move>()
        val inCl = w.statements.filter { it.hash in cl && it !is RuleStatement.Receipt }.distinctBy { it.hash }
        for (j in w.keysOf(KeyRole.Owner)) {
            if (j == k) continue
            val leaf = w.heads[j]?.let { byHash[it] } ?: continue
            if (leaf is RuleStatement.Inception || leaf.hash !in cl) continue
            if (inCl.any { it.hash != leaf.hash && leaf.hash in down(it.hash) }) continue
            val narrower = cl - leaf.hash
            val vc = validIn(w, narrower)
            if (vc.keys[k] != Rank.Trusted) continue
            val entries = entriesCovering(w.statements, narrower)
            val causal = deviceCausal(w, k, entries, fork = false) ?: continue
            fun dev(kind: String, payload: Any?, newKey: KeyRole? = null, make: (Int) -> St) {
                val s = build(kind, k, causal, payload, make)
                if (countsWhereSigned(w, narrower, s)) out += Move(s, newKey, advances = true, features = featuresOf(s) + Feature.ConcurrentHonest)
            }
            if (w.cast.size < bound.keys) {
                val n = w.nextKey
                dev("endorse", listOf(n, Rank.Trusted), KeyRole.Owner) { RuleStatement.Endorse(it, causal, k, emptySet(), n, Rank.Trusted) }
            }
            val removedHere = removedByCountedRevocations(restrict(w.statements, narrower), vc)
            for (t in devicesIn(w, narrower).sorted()) {
                if (t == k || t in removedHere) continue
                dev("revoke", listOf(t, emptyList<Int>())) { RuleStatement.Revoke(it, causal, k, emptySet(), t, emptySet()) }
            }
        }
        return out
    }

    /** An honest signer signs only what counts in the context it signs from (the reference's honesty). */
    private fun countsWhereSigned(w: World, cl: Set<Int>, s: St): Boolean =
        s.hash in rules.valid(restrict(w.statements, cl) + s).counted

    private fun recoveryMoves(w: World, roomForKey: Boolean): List<Move> {
        val moves = mutableListOf<Move>()
        val committed = committedIn(w, usable(w).map { it.hash }.toSet())
        for (r in w.keysOf(KeyRole.Recovery).filter { it in committed }) {
            val ctx = rules.authorityContext(w.statements, r)
            val cl = closureOf(ctx)
            val causal = RuleCausal.Recovery<Int, Int>(ctx, six?.passkeys?.get(r))
            fun rec(kind: String, payload: Any?, newKey: KeyRole? = null, feature: Feature? = null, make: (Int) -> St) {
                val s = build(kind, r, causal, payload, make)
                if (countsWhereSigned(w, cl, s)) moves += Move(s, newKey, features = featuresOf(s) + setOfNotNull(feature))
            }
            val removedHere = removedByCountedRevocations(restrict(w.statements, cl), validIn(w, cl))
            for (t in devicesIn(w, cl).sorted()) {
                if (t in removedHere) continue
                rec("revoke", listOf(t, emptyList<Int>())) { RuleStatement.Revoke(it, causal, r, emptySet(), t, emptySet()) }
            }
            if (roomForKey) {
                val n = w.nextKey
                rec("endorse", listOf(n, Rank.Trusted), KeyRole.Owner) { RuleStatement.Endorse(it, causal, r, emptySet(), n, Rank.Trusted) }
                if (Feature.StolenRecoveryEndorsed in bound.shapes && w.keysOf(KeyRole.Stolen).isEmpty()) {
                    rec("endorse", listOf(n, Rank.Trusted), KeyRole.Stolen, Feature.StolenRecoveryEndorsed) {
                        RuleStatement.Endorse(it, causal, r, emptySet(), n, Rank.Trusted)
                    }
                }
            }
            if (Feature.RecoveryReEndorse in bound.shapes) {
                val already = w.statements.filterIsInstance<RuleStatement.Endorse<Int, Int>>().filter { it.proposer == r }.map { it.key }.toSet()
                // Owner keys only: an honest recovery method re-endorsing the stolen key is the owner
                // trusting the thief again, which no property protects against. A passkey may
                // re-endorse the key behind it: the endorsement reveals that key and so kills itself,
                // a harmless shape that Acts reports as `revealed by its passkey`, the cause it names.
                for (t in devicesIn(w, cl).filter { w.cast[it] == KeyRole.Owner && it !in already }.sorted()) {
                    rec("endorse", listOf(t, Rank.Trusted), feature = Feature.RecoveryReEndorse) { RuleStatement.Endorse(it, causal, r, emptySet(), t, Rank.Trusted) }
                }
            }
            rec("retire", null) { RuleStatement.Retire(it, causal, r, emptySet()) }
        }
        return moves
    }

    private fun receipts(w: World, x: Int): List<Move> {
        val grace = w.inception.graceWindowMillis
        val (seq, time) = w.clocks[x] ?: (0L to 0L)
        val revoked = w.statements.filterIsInstance<RuleStatement.Revoke<Int, Int>>().map { it.key }.toSet()
        val done = w.statements.filterIsInstance<RuleStatement.Receipt<Int, Int>>().filter { it.witness == x }.map { it.of }.toSet()
        val out = mutableListOf<Move>()
        for (s in usable(w)) {
            if (s is RuleStatement.Inception || s.hash in done) continue
            if (s !is RuleStatement.Revoke && s.proposer !in revoked) continue
            // With no grace window a receipt's time is never read, so one timing is enough.
            for (t in if (grace == null) listOf(time + 1) else listOf(time + 1, time + grace + 1)) {
                val hash = layouts.getOrPut(listOf("receipt", x, s.hash, seq + 1, t)) { nextHash++ }
                val r = RuleStatement.Receipt<Int, Int>(hash, x, s.hash, seq + 1, t)
                if (hash !in byHash) byHash[hash] = r
                out += Move(r, clock = (seq + 1) to t, features = featuresOf(r))
            }
        }
        return out
    }

    private fun adversaryDevice(w: World, a: Int, roomForKey: Boolean): List<Move> {
        val out = mutableListOf<Move>()
        val adversaryDevices = (w.keysOf(KeyRole.Stolen) + w.keysOf(KeyRole.Minted)).toSet()
        // Cut 8: a fork is the same key signing again at its last dot, either from the context its
        // twin had (two tabs, a restore) or from everything (a later forgery).
        val head = w.heads[a]?.let { byHash[it] }
        val forkContexts = listOfNotNull(head?.let { closureOf(it.causal.context) }, usable(w).map { it.hash }.toSet())
            .map { closureOf(entriesCovering(w.statements, it)) }
        // A thief signing with the inception key ([Feature.InceptionStolen]).
        val asInception = setOfNotNull(Feature.InceptionStolen.takeIf { a == w.inception.first })
        for ((cl, entries) in adversaryContexts(w, a)) {
            val forkHere = cl in forkContexts
            fun dev(kind: String, payload: Any?, newKey: KeyRole? = null, forkable: Boolean = false, make: (Int, RuleCausal<Int, Int>) -> St) {
                for (fork in if (forkable && forkHere) listOf(false, true) else listOf(false)) {
                    val causal = deviceCausal(w, a, entries, fork) ?: continue
                    val s = build(kind, a, causal, payload) { make(it, causal) }
                    out += Move(s, newKey, advances = !fork, features = featuresOf(s, fork) + asInception)
                }
            }
            if (Feature.ThiefEndorsesOwner in bound.shapes) {
                for (t in devicesIn(w, cl).filter { it != a && w.cast[it] == KeyRole.Owner }.sorted()) {
                    val causal = deviceCausal(w, a, entries, fork = false) ?: continue
                    val s = build("endorse", a, causal, listOf(t, Rank.Trusted)) { RuleStatement.Endorse(it, causal, a, emptySet(), t, Rank.Trusted) }
                    out += Move(s, advances = true, features = featuresOf(s) + asInception + Feature.ThiefEndorsesOwner)
                }
            }
            if (roomForKey) {
                val n = w.nextKey
                dev("endorse", listOf(n, Rank.Trusted), KeyRole.Minted) { h, c -> RuleStatement.Endorse(h, c, a, emptySet(), n, Rank.Trusted) }
            }
            if (Feature.PasskeyKeyEndorsedByThief in bound.shapes) {
                // A thief endorses the key behind the owner's passkey, before or after its reveal (#4066).
                for (behind in passkeyKeys) {
                    val causal = deviceCausal(w, a, entries, fork = false) ?: continue
                    val s = build("endorse", a, causal, listOf(behind, Rank.Trusted)) { RuleStatement.Endorse(it, causal, a, emptySet(), behind, Rank.Trusted) }
                    if (w.statements.none { it.hash == s.hash }) out += Move(s, advances = true, features = featuresOf(s) + asInception + Feature.PasskeyKeyEndorsedByThief)
                }
            }
            val devices = devicesIn(w, cl)
            val targets = devices.filter { w.cast[it] == KeyRole.Owner } + committedIn(w, cl).filter { w.cast[it] == KeyRole.Recovery }
            val keeps = listOf(emptySet(), setOf(a), adversaryDevices.filter { it in devices }.toSet()).distinct()
            for (t in targets.sorted()) for (keep in keeps) {
                dev("revoke", listOf(t, keep.sorted()), forkable = true) { h, c -> RuleStatement.Revoke(h, c, a, emptySet(), t, keep) }
            }
            if (Feature.RevokesUnseen in bound.shapes) {
                // A key the thief learned of elsewhere (a room, a pairing it watched): named, never seen in its context.
                for (t in w.keysOf(KeyRole.Owner).filter { it != a && it !in devices }) {
                    val causal = deviceCausal(w, a, entries, fork = false) ?: continue
                    val s = build("revoke", a, causal, listOf(t, emptyList<Int>())) { RuleStatement.Revoke(it, causal, a, emptySet(), t, emptySet()) }
                    out += Move(s, advances = true, features = featuresOf(s) + asInception + Feature.RevokesUnseen)
                }
            }
            if (Feature.AdversaryRevokesAdversary in bound.shapes) {
                for (t in devices.filter { it != a && it in adversaryDevices }.sorted()) {
                    val causal = deviceCausal(w, a, entries, fork = false) ?: continue
                    val s = build("revoke", a, causal, listOf(t, emptyList<Int>())) { RuleStatement.Revoke(it, causal, a, emptySet(), t, emptySet()) }
                    out += Move(s, advances = true, features = featuresOf(s) + Feature.AdversaryRevokesAdversary)
                }
            }
            val signerSets = listOf(emptySet(), adversaryDevices.filter { it != a && it in devices }.toSet()).distinct()
            val amendments = mutableListOf<Pair<Set<Committed<Int>>, Set<Committed<Int>>>>()
            if (roomForKey) {
                amendments += setOf(Committed(w.nextKey, Committed.Role.Recovery)) to emptySet()
                if (w.inception.graceWindowMillis != null) amendments += setOf(Committed(w.nextKey, Committed.Role.Witness)) to emptySet()
            }
            for (r in committedIn(w, cl).sorted()) {
                val role = w.cast[r]
                if (role == KeyRole.Recovery || role == KeyRole.RecoveryX) amendments += emptySet<Committed<Int>>() to setOf(Committed(r, Committed.Role.Recovery))
            }
            if (bound.v1Only) amendments.clear()
            for ((added, removed) in amendments) for (co in signerSets) {
                val newKey = added.firstOrNull()?.let { if (it.role == Committed.Role.Recovery) KeyRole.RecoveryX else KeyRole.WitnessX }
                dev("amend", listOf(added.toList(), removed.toList()), newKey) { h, c -> RuleStatement.Amend(h, c, a, co, added, removed) }
            }
            dev("retire", null, forkable = true) { h, c -> RuleStatement.Retire(h, c, a, emptySet()) }
            for (am in w.statements.filterIsInstance<RuleStatement.Amend<Int, Int>>().filter { it.proposer == a && it.hash in cl && !bound.v1Only }) {
                dev("abandon", am.hash) { h, c -> RuleStatement.Abandon(h, c, a, emptySet(), am.hash) }
            }
        }
        if (w.cast[a] == KeyRole.Stolen) out += heldMoves(w, a, roomForKey)
        if (Feature.TwinFork in bound.shapes) out += twinForks(w, a)
        if (Feature.BrokenChain in bound.shapes) out += brokenChains(w, a)
        // A device key co-signing a copy of an owner recovery statement (the wire admits it), and
        // with ThiefCoSignsAmendment a copy of an owner device's amendment. StrangerCoSigns, which
        // lets any key co-sign any statement, replaces it.
        if (Feature.StrangerCoSigns !in bound.shapes) for (s in usable(w)) {
            val ownerRecovery = s.causal is RuleCausal.Recovery && w.cast[s.proposer] == KeyRole.Recovery
            val ownerAmendment = Feature.ThiefCoSignsAmendment in bound.shapes && s is RuleStatement.Amend && w.cast[s.proposer] == KeyRole.Owner
            if (!ownerRecovery && !ownerAmendment || a in s.coSigners) continue
            if (w.statements.any { it.hash == s.hash && a in it.coSigners }) continue
            val copy = withSigners(s, s.proposer, s.coSigners + a)
            out += Move(copy, features = featuresOf(copy) + setOfNotNull(Feature.ThiefCoSignsAmendment.takeIf { ownerAmendment }))
        }
        return out
    }

    /**
     * [Feature.TwinFork]: [a] signs again at its last dot, with exactly the entries its twin named:
     * a revocation of each owner key the twin's context names, and a retirement.
     */
    private fun twinForks(w: World, a: Int): List<Move> {
        val twin = w.heads[a]?.let { byHash[it] } ?: return emptyList()
        val c = twin.causal as? RuleCausal.Device ?: return emptyList()
        val causal = RuleCausal.Device(c.seq, c.prev, c.context)
        val cl = closureOf(c.context)
        val out = mutableListOf<Move>()
        for (t in devicesIn(w, cl).filter { w.cast[it] == KeyRole.Owner }.sorted()) {
            val s = build("revoke", a, causal, listOf(t, emptyList<Int>())) { RuleStatement.Revoke(it, causal, a, emptySet(), t, emptySet()) }
            out += Move(s, features = featuresOf(s, fork = true) + Feature.TwinFork)
        }
        val retire = build("retire", a, causal, null) { RuleStatement.Retire(it, causal, a, emptySet()) }
        out += Move(retire, features = featuresOf(retire, fork = true) + Feature.TwinFork)
        return out.filter { m -> w.statements.none { it.hash == m.statement.hash } }
    }

    /**
     * [Feature.BrokenChain]: [a] revokes each owner key over the full context with its `seq`
     * skipped by one, and again with the next `seq` but a `prev` naming the inception rather than
     * its own last statement.
     */
    private fun brokenChains(w: World, a: Int): List<Move> {
        val head = w.heads[a]?.let { byHash[it] }
        val seq = (head?.causal as? RuleCausal.Device)?.seq ?: 0L
        val full = usable(w).map { it.hash }.toSet()
        val entries = entriesCovering(w.statements, full)
        val chains = listOf(RuleCausal.Device(seq + 2, head?.hash, entries), RuleCausal.Device(seq + 1, w.inception.hash, entries))
        val out = mutableListOf<Move>()
        for (causal in chains) for (t in devicesIn(w, full).filter { w.cast[it] == KeyRole.Owner }.sorted()) {
            val s = build("revoke", a, causal, listOf(t, emptyList<Int>())) { RuleStatement.Revoke(it, causal, a, emptySet(), t, emptySet()) }
            out += Move(s, features = featuresOf(s) + Feature.BrokenChain)
        }
        return out
    }

    /** Cut 8: one held revocation and one held amendment, over the full context, per kind of bad entry. */
    private fun heldMoves(w: World, a: Int, roomForKey: Boolean): List<Move> {
        val out = mutableListOf<Move>()
        val full = entriesCovering(w.statements, usable(w).map { it.hash }.toSet())
        val o = w.inception.first
        val oHead = w.heads[o]?.let { byHash[it] } ?: return out
        val forward = Entry(o, (oHead.causal as RuleCausal.Device).seq + 3, oHead.hash)
        val unheld = Entry(o, 1L, Int.MAX_VALUE - 7)
        for ((bad, feature) in listOf(forward to Feature.ForwardContext, unheld to Feature.UnheldContext)) {
            val entries = (full.filter { it.replica != o } + bad).sortedBy { it.replica }
            val causal = deviceCausal(w, a, entries, fork = false) ?: continue
            val rev = build("revoke", a, causal, listOf(o, listOf(a))) { RuleStatement.Revoke(it, causal, a, emptySet(), o, setOf(a)) }
            out += Move(rev, poisoned = true, features = featuresOf(rev) + feature)
            if (roomForKey && !bound.v1Only) {
                val added = setOf(Committed(w.nextKey, Committed.Role.Recovery))
                val am = build("amend", a, causal, listOf(added.toList(), emptyList<Committed<Int>>())) { RuleStatement.Amend(it, causal, a, emptySet(), added, emptySet()) }
                out += Move(am, KeyRole.RecoveryX, poisoned = true, features = featuresOf(am) + feature)
            }
        }
        return out
    }

    private fun adversaryRecovery(w: World, x: Int, roomForKey: Boolean): List<Move> {
        val out = mutableListOf<Move>()
        val adversaryDevices = w.keysOf(KeyRole.Stolen) + w.keysOf(KeyRole.Minted)
        for ((cl, entries) in adversaryContexts(w, x)) {
            // The thief's own recovery method is a P-256 key: it has no device key behind it.
            val causal = RuleCausal.Recovery<Int, Int>(entries, reveals = null)
            fun rec(kind: String, payload: Any?, newKey: KeyRole? = null, make: (Int) -> St) {
                val s = build(kind, x, causal, payload, make)
                out += Move(s, newKey, features = featuresOf(s))
            }
            val devices = devicesIn(w, cl)
            val keeps = listOf(emptySet(), adversaryDevices.filter { it in devices }.toSet()).distinct()
            for (t in devices.filter { w.cast[it] == KeyRole.Owner }.sorted()) for (keep in keeps) {
                rec("revoke", listOf(t, keep.sorted())) { RuleStatement.Revoke(it, causal, x, emptySet(), t, keep) }
            }
            if (roomForKey) {
                val n = w.nextKey
                rec("endorse", listOf(n, Rank.Trusted), KeyRole.Minted) { RuleStatement.Endorse(it, causal, x, emptySet(), n, Rank.Trusted) }
            }
            for (t in adversaryDevices.filter { it in devices }) {
                rec("endorse", listOf(t, Rank.Trusted)) { RuleStatement.Endorse(it, causal, x, emptySet(), t, Rank.Trusted) }
            }
            rec("retire", null) { RuleStatement.Retire(it, causal, x, emptySet()) }
            val ownerRms = committedIn(w, cl).filter { w.cast[it] == KeyRole.Recovery }.sorted()
            for (r in ownerRms) {
                val removed = setOf(Committed(r, Committed.Role.Recovery))
                rec("amend", listOf(emptyList<Committed<Int>>(), removed.toList())) { RuleStatement.Amend(it, causal, x, emptySet(), emptySet(), removed) }
                if (Feature.RecoveryXAdds in bound.shapes) {
                    // N4a: RMx adds itself while removing RM, so a cascade keyed on "some signer committed" keeps it.
                    val added = setOf(Committed(x, Committed.Role.Recovery))
                    val s = build("amend", x, causal, listOf(added.toList(), removed.toList())) { RuleStatement.Amend(it, causal, x, emptySet(), added, removed) }
                    out += Move(s, features = featuresOf(s) + Feature.RecoveryXAdds)
                }
            }
            if (Feature.RecoveryXAdds in bound.shapes && roomForKey) {
                val added = setOf(Committed(w.nextKey, Committed.Role.Recovery))
                val s = build("amend", x, causal, listOf(added.toList(), emptyList<Committed<Int>>())) { RuleStatement.Amend(it, causal, x, emptySet(), added, emptySet()) }
                out += Move(s, KeyRole.RecoveryX, features = featuresOf(s) + Feature.RecoveryXAdds)
            }
            val everyRm = committedIn(w, cl).filter { w.cast[it] == KeyRole.Recovery || w.cast[it] == KeyRole.RecoveryX }.sorted()
            if (Feature.RecoveryXMultiRemove in bound.shapes && everyRm.size >= 2 && ownerRms.isNotEmpty()) {
                // N4b: RMx removes every recovery method at once, itself included.
                val removed = everyRm.map { Committed(it, Committed.Role.Recovery) }.toSet()
                val s = build("amend", x, causal, listOf(emptyList<Committed<Int>>(), removed.sortedBy { it.key })) { RuleStatement.Amend(it, causal, x, emptySet(), emptySet(), removed) }
                out += Move(s, features = featuresOf(s) + Feature.RecoveryXMultiRemove)
            }
        }
        // RMx re-signing an owner recovery statement's content, in that statement's own context. Under
        // the 1.1 layout this is RMx's own statement with a new hash, not a copy that merges into
        // the owner's (which closed #3970's reading 11); it stays generated so the checker shows it.
        for (s in usable(w)) {
            if (s.causal !is RuleCausal.Recovery || w.cast[s.proposer] != KeyRole.Recovery) continue
            val mine = build("resign", x, s.causal, null) { h -> withCausal(withSigners(s, x, emptySet()), h, s.causal) }
            if (w.statements.any { it.hash == mine.hash }) continue
            out += Move(mine, features = featuresOf(mine))
        }
        return out
    }
}

/**
 * A visited state, kept as two independent 64-bit mixes of its sorted codes rather than the list,
 * so millions of states fit in a test heap. A collision would skip one state; at 128 bits over a
 * few million states its chance is far below 2^-80.
 */
private data class Fingerprint(val a: Long, val b: Long) {
    companion object {
        fun of(codes: List<Long>): Fingerprint {
            var a = 0x6A09E667F3BCC909L
            var b = -0x4498517A7B3558C5L
            for (c in codes) {
                a = mix(a xor c)
                b = mix(b + c * -0x61C8864680B583EBL)
            }
            return Fingerprint(a, mix(b xor codes.size.toLong()))
        }

        private fun mix(x: Long): Long {
            var z = x + -0x61C8864680B583EBL
            z = (z xor (z ushr 30)) * -0x40A7B892E31B1A47L
            z = (z xor (z ushr 27)) * -0x6B2FB644ECCEEE15L
            return z xor (z ushr 31)
        }
    }
}

private fun codeOf(s: St): Long =
    (s.hash.toLong() shl 24) or (s.proposer.toLong() shl 16) or s.coSigners.fold(0L) { m, k -> m or (1L shl k) }

/** Memoises a rule set's verdicts by the exact list it was given, so a repeated sub-graph costs one run. */
private class MemoRules(private val inner: RuleSet) : RuleSet {
    // Keyed by the statements themselves: the properties build graphs outside the enumerator's
    // content-addressed hashes (a relabelling, an unforked copy, an answer), so a hash alone is no key.
    private val valids = HashMap<List<St>, Validity<Int, Int>>()
    private val removeds = HashMap<List<St>, Set<Int>>()

    override fun valid(statements: List<St>): Validity<Int, Int> {
        if (valids.size > 150_000) valids.clear()
        val k = statements.toList()
        return valids[k] ?: inner.valid(statements).also { valids[k] = it }
    }

    override fun authorityContext(statements: List<St>, key: Int): List<Entry<Int, Int>> = inner.authorityContext(statements, key)

    override fun removed(statements: List<St>): Set<Int> {
        if (removeds.size > 150_000) removeds.clear()
        val k = statements.toList()
        return removeds[k] ?: inner.removed(statements).also { removeds[k] = it }
    }

    override fun fixedPoints(statements: List<St>): List<Validity<Int, Int>>? = inner.fixedPoints(statements)
}
