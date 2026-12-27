package us.tractat.kuilt.conformance.lattice

import kotlin.random.Random

/**
 * Where a binding declares its [LatticeLawHarness]'s alphabet: the ops, and the critical shapes
 * when it names them rather than deriving them.
 *
 * ```kotlin
 * LatticeLawHarness(
 *     initial = ORSet.empty(),
 *     alphabet = {
 *         op("add", OpKind.ASSERT) { state, replicaIndex, _ -> … }
 *         op("remove", OpKind.RETIRE) { state, _, _ -> … }
 *         criticalShapes(listOf(listOf("add", "remove", "add")))
 *     },
 *     serializer = ORSet.serializer(String.serializer()),
 * )
 * ```
 *
 * **Why a builder and not a `List` (#4152).** The harness's type parameter has a self-referencing
 * bound, `S : Quilted<S>`. While the harness took `alphabet: List<LatticeOp<S>>`, a binding wrote
 * `listOf(LatticeOp(…) { … }, …)`, and the compiler had to infer `S`, the list's element type and
 * every op's type argument together, through that bound. That inference grows exponentially with
 * the number of untyped ops. Measured on Kotlin 2.3 and 2.4: 5 ops compiled in about 2 s, 6 in
 * about 58 s per target, and 7 ran past 10 minutes. Here the alphabet is a lambda whose receiver
 * mentions `S`, so the compiler fixes `S` from the other arguments before it reads the lambda,
 * and each [op] is an ordinary call against a known type. A binding has no spelling that reaches
 * the slow shape.
 */
public class LatticeAlphabet<S> internal constructor() {
    private val declaredOps = mutableListOf<LatticeOp<S>>()
    private var declaredShapes: List<List<String>>? = null
    private var declaredTripleBudget: Int? = null
    private var declaredShortBoundReason: String? = null

    /** Declare one op. Op names must be unique across the alphabet; the harness checks. */
    public fun op(name: String, kind: OpKind, apply: (state: S, replicaIndex: Int, random: Random) -> S) {
        declaredOps += LatticeOp(name, kind, apply)
    }

    /**
     * Declare ops built elsewhere: another harness's [LatticeLawHarness.alphabet], or a variant of
     * it that a self-test derives. The list's element type is already fixed here, so this does not
     * reopen the inference [LatticeAlphabet] exists to close.
     */
    public fun ops(ops: List<LatticeOp<S>>) {
        declaredOps += ops
    }

    /**
     * Name the critical shapes rather than take [defaultCriticalShapes]' derivation. Each shape is a
     * word over the op names, run on replica 0 ahead of the random exploration; an empty list says
     * the binding has none. Declare them at most once.
     */
    public fun criticalShapes(shapes: List<List<String>>) {
        check(declaredShapes == null) { "critical shapes are declared once; got a second list $shapes" }
        declaredShapes = shapes
    }

    /**
     * Let [LatticeLawHarness.runExhaustiveSmall] check up to [triples] ordered triples for this
     * binding, in place of the shared budget of 15,000.
     *
     * Raise it when a critical shape is longer than the words the shared budget reaches. The search
     * covers whole word lengths only, and a word of `n` ops costs `(n + 1)³` triples, so an alphabet
     * of `A` ops searched to length `L` needs `Σ Aⁿ(n + 1)³` for `n` in `1..L`. The failure that
     * sends you here prints that number. Time it on Kotlin/Native, the slowest target. Declare it at
     * most once.
     */
    public fun exhaustiveTripleBudget(triples: Int) {
        require(triples > 0) { "the exhaustive triple budget must be positive, got $triples" }
        check(declaredTripleBudget == null) { "the exhaustive triple budget is declared once; got a second, $triples" }
        declaredTripleBudget = triples
    }

    /**
     * Accept that [LatticeLawHarness.runExhaustiveSmall] stops short of this binding's longest
     * critical shape, and say why in [reason].
     *
     * Prefer [exhaustiveTripleBudget]. Use this when a search that long costs too much: the shape
     * still runs on every seed of the random pass, but a failure there is not the shortest one. The
     * reason prints on every run of the suite. Once the search does reach the shape, the harness
     * fails until this call is deleted. Declare it at most once.
     */
    public fun exhaustiveSearchStopsShort(reason: String) {
        require(reason.isNotBlank()) { "say why the exhaustive search may stop short of a critical shape" }
        check(declaredShortBoundReason == null) { "exhaustiveSearchStopsShort is declared once; got a second, '$reason'" }
        declaredShortBoundReason = reason
    }

    internal fun builtOps(): List<LatticeOp<S>> = declaredOps.toList()

    internal fun builtTripleBudget(): Int? = declaredTripleBudget

    internal fun builtShortBoundReason(): String? = declaredShortBoundReason

    internal fun builtShapes(): List<List<String>> = declaredShapes ?: defaultCriticalShapes(builtOps())
}
