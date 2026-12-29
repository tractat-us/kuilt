package us.tractat.kuilt.crdt

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Two states of one [Quilted] type, each with something the other lacks, and where the type has a tie, a tie.
 *
 * [read] is what an app sees of the merged state, for a list or a tree whose order is not in its bytes. [cleanUp] is
 * the type's own way to drop what nobody needs any more.
 *
 * These states only make a new vector. The tests read the bytes of [MERGE_VECTOR_BYTES], since an operation may one day
 * write something else, and an older member still sends what it writes now.
 */
internal class MergeCase<S : Quilted<S>>(
    val name: String,
    val serializer: KSerializer<S>,
    val one: S,
    val other: S,
    val read: (S) -> String,
    val cleanUp: ((S) -> S)? = null,
)

private val alpha = ReplicaId("alpha")
private val zulu = ReplicaId("zulu")
private val strings = String.serializer()

private fun <T : Comparable<T>> Iterable<T>.inOrder(): String = sorted().toString()

private fun <S : Quilted<S>> S.with(vararg changes: (S) -> Patch<S>): S = changes.fold(this) { state, change -> state.piece(change) }

/** One case for each [Quilted] type of this module, and more where a type has more than one tie. */
internal fun mergeCases(): List<MergeCase<*>> = counters() + sketches() + sets() + registers() + maps() + lists() + documents()

/** The tie is one replica's slot on both sides. The higher count wins. */
private fun counters(): List<MergeCase<*>> {
    val budget = BoundedCounter.init(mapOf(alpha to 10L, zulu to 10L))
    val used = ResettableCounter.ZERO.with({ it.increment(alpha, 5L) }, { it.increment(zulu, 7L) })
    return listOf(
        MergeCase("GCounter", GCounter.serializer(), GCounter.of(alpha to 3L, zulu to 9L), GCounter.of(alpha to 5L), { "${it.value}" }),
        MergeCase(
            "GCounterDouble", GCounterDouble.serializer(),
            GCounterDouble.ZERO.with({ it.inc(alpha, 1.5) }, { it.inc(zulu, 2.25) }),
            GCounterDouble.ZERO.with({ it.inc(alpha, 3.5) }),
            { "${it.value}" },
        ),
        MergeCase(
            "PNCounter", PNCounter.serializer(),
            PNCounter.ZERO.with({ it.increment(alpha, 3L) }, { it.decrement(zulu, 4L) }),
            PNCounter.ZERO.with({ it.increment(alpha, 5L) }, { it.decrement(zulu, 1L) }),
            { "${it.value}" },
        ),
        MergeCase(
            "BoundedCounter", BoundedCounter.serializer(),
            budget.piece(checkNotNull(budget.transfer(alpha, zulu, 4L))).piece(checkNotNull(budget.trySpend(zulu, 2L))),
            budget.piece(checkNotNull(budget.transfer(alpha, zulu, 1L))).piece(checkNotNull(budget.trySpend(zulu, 6L))),
            { "alpha=${it.quota(alpha)} zulu=${it.quota(zulu)}" },
        ),
        // One side resets while the other counts on. What the reset had not seen stays.
        MergeCase(
            "ResettableCounter", ResettableCounter.serializer(),
            used.piece(used.reset()), used.with({ it.increment(zulu, 9L) }),
            { "${it.value}" },
        ),
    )
}

/** Two peers that count or sample the same item differently often. */
private fun sketches(): List<MergeCase<*>> {
    fun <S : Quilted<S>> S.many(items: List<String>, add: S.(String) -> Patch<S>): S = items.fold(this) { it, item -> it.piece(it.add(item)) }
    val histogram = Histogram.empty(listOf(1.0, 2.0))
    val sketch = DDSketch.empty(relativeAccuracy = 0.5, minIndexedValue = 0.25, maxIndexedValue = 8192.0)
    return listOf(
        MergeCase(
            "BloomFilter", BloomFilter.serializer(),
            BloomFilter.create(expectedElements = 200).many(listOf("ada", "bob")) { add(it) },
            BloomFilter.create(expectedElements = 200).many(listOf("bob", "eve")) { add(it) },
            { filter -> listOf("ada", "bob", "eve", "mal").map(filter::mightContain).toString() },
        ),
        MergeCase(
            "CountMinSketch", CountMinSketch.serializer(),
            CountMinSketch.empty(width = 8, depth = 3).many(listOf("ada", "ada", "bob")) { add(it) },
            CountMinSketch.empty(width = 8, depth = 3).many(listOf("ada", "eve")) { add(it) },
            { counts -> listOf("ada", "bob", "eve").map(counts::estimate).toString() },
        ),
        MergeCase(
            "HyperLogLog", HyperLogLog.serializer(),
            HyperLogLog.empty(precision = 4).many(listOf("ada", "bob", "eve")) { add(it) },
            HyperLogLog.empty(precision = 4).many(listOf("eve", "mal", "tom")) { add(it) },
            { "registers=${it.m}" },
        ),
        MergeCase(
            "Histogram", Histogram.serializer(),
            histogram.with({ it.record(alpha, 0.5) }, { it.record(zulu, 9.0) }),
            histogram.with({ it.record(alpha, 0.5) }, { it.record(alpha, 1.5) }),
            { "sum=${it.sum}" },
        ),
        MergeCase(
            "DDSketch", DDSketch.serializer(),
            sketch.with({ it.add(alpha, 4000.0) }, { it.add(zulu, -0.5) }),
            sketch.with({ it.add(alpha, 4000.0) }, { it.add(alpha, 4000.0) }, { it.add(alpha, 0.0) }),
            { "count=${it.countOrNull()}" },
        ),
    )
}

private fun sets(): List<MergeCase<*>> {
    val shared = ORSet.empty<String>().with({ it.add(alpha, "ada") }, { it.add(alpha, "bob") })
    return listOf(
        MergeCase("GSet", GSet.serializer(strings), GSet.of("zoe", "ada"), GSet.of("bob"), { it.elements.inOrder() }),
        // Removed on one side and added on the other: the removal wins.
        MergeCase(
            "TwoPhaseSet", TwoPhaseSet.serializer(strings),
            TwoPhaseSet.empty<String>().let { it.piece(it.add("ada")) }.let { it.piece(it.add("bob")) },
            TwoPhaseSet.empty<String>().let { it.piece(it.add("ada")) }.let { it.piece(it.remove("ada")) },
            { it.elements.inOrder() },
        ),
        // The same, but here the add wins.
        MergeCase(
            "ORSet", ORSet.serializer(strings),
            shared.with({ it.remove("ada") }, { it.remove("bob") }), shared.with({ it.add(zulu, "ada") }),
            { it.elements.inOrder() },
        ),
        MergeCase(
            "DotContext", DotContext.serializer(),
            DotContext.of(Dot(alpha, 1L), Dot(alpha, 3L)), DotContext.of(Dot(alpha, 2L), Dot(zulu, 4L)),
            { "$it" },
        ),
    )
}

/** The tie is one timestamp under two replicas. The later replica id wins. */
private fun registers(): List<MergeCase<*>> {
    val empty = LWWRegister.empty<String>()
    val seen = MVRegister.empty<String>().set(alpha, "first")
    return listOf(
        MergeCase("LWWRegister", LWWRegister.serializer(strings), empty.set(zulu, 7L, "z"), empty.set(alpha, 7L, "a"), { "${it.value}" }),
        MergeCase("Gauge", Gauge.serializer(), Gauge.empty().observe(zulu, 7L, 1.5), Gauge.empty().observe(alpha, 7L, 2.5), { "${it.value}" }),
        // Two that nobody overwrote are both kept.
        MergeCase("MVRegister", MVRegister.serializer(strings), seen.set(alpha, "a"), seen.set(zulu, "z"), { it.values.inOrder() }),
        MergeCase(
            "LatticeProduct", LatticeProduct.serializer(GCounter.serializer(), Gauge.serializer()),
            LatticeProduct(GCounter.of(alpha to 3L), Gauge.empty().observe(zulu, 7L, 1.5)),
            LatticeProduct(GCounter.of(alpha to 5L), Gauge.empty().observe(alpha, 7L, 2.5)),
            { "${it.first.value} ${it.second.value}" },
        ),
    )
}

private fun maps(): List<MergeCase<*>> {
    val cells = LWWMap.empty<String, String>()
    val dot = Dot(alpha, 1L)
    val shared = ORMap.empty<String, GSet<String>>()
        .with({ it.put(alpha, "gone", GSet.of("ada")) }, { it.put(alpha, "back", GSet.of("ada")) })
    val fields = CausalMap.empty<String, DotMap<String, DotSet>>()
    fun CausalMap<String, DotMap<String, DotSet>>.add(replica: ReplicaId, field: String) = apply(replica, "k", DotMap()) { slot ->
        CausalMap.Change(DotMap(slot.store.entries + (field to DotSet(setOf(slot.mint())))))
    }
    return listOf(
        // At one timestamp: two values under "tie", and a value against a removal under "gone".
        MergeCase(
            "LWWMap", LWWMap.serializer(strings, strings),
            cells.with({ it.set(zulu, 7L, "tie", "z") }, { it.remove(zulu, 7L, "gone") }),
            cells.with({ it.set(alpha, 7L, "tie", "a") }, { it.set(alpha, 7L, "gone", "a") }, { it.set(alpha, 1L, "own", "a") }),
            { map -> listOf("gone", "own", "tie").map { map[it] }.toString() },
        ),
        // At one clock a value wins over the departure of the same replica.
        MergeCase(
            "EphemeralMap", EphemeralMap.serializer(strings),
            EphemeralMap.empty<String>().put(alpha, "here", 7L).put(zulu, "old", 1L),
            EphemeralMap.empty<String>().leave(alpha, 7L).put(zulu, "new", 2L),
            { map -> listOf(alpha, zulu).map { map.entries[it]?.value }.toString() },
        ),
        MergeCase(
            "ORMap", ORMap.serializer(strings, GSet.serializer(strings)),
            shared.with({ it.remove("gone") }, { it.remove("back") }), shared.with({ it.put(zulu, "back", GSet.of("zoe")) }),
            { map -> map.keys.sorted().map { "$it=${map[it]?.elements?.inOrder()}" }.toString() },
        ),
        MergeCase(
            "CausalMap", CausalMap.serializer(strings, DotMap.serializer(strings, DotSet.serializer())),
            fields.piece(fields.add(alpha, "ada")).let { it.piece(it.remove("k")) },
            fields.piece(fields.add(alpha, "ada")).let { it.piece(it.add(zulu, "zoe")) },
            { map -> map["k"]?.entries?.keys.orEmpty().inOrder() },
        ),
        // Both sides hold one dot, and each has more in it.
        MergeCase(
            "Causal", Causal.serializer(LatticeDotFun.serializer(GCounter.serializer())),
            Causal(LatticeDotFun(mapOf(dot to GCounter.of(alpha to 3L, zulu to 1L))), DotContext.of(dot)),
            Causal(LatticeDotFun(mapOf(dot to GCounter.of(alpha to 5L))), DotContext.of(dot, Dot(zulu, 1L))),
            { "${it.store.values[dot]?.value}" },
        ),
    )
}

/** The tie is one place, at which both sides insert under the same Lamport time. */
private fun lists(): List<MergeCase<*>> {
    // The removed element is last, so nothing hangs on it, and a clean-up can drop it.
    val rga = listOf("m", "x").fold(Rga.empty<String>()) { list, value -> list.insertAt(alpha, list.toList().size, value).first }
    val fugue = listOf("m", "x").fold(Fugue.empty<String>()) { list, value -> list.insertAt(alpha, list.size, value).first }
    val everything = VersionVector.of(mapOf(alpha to 9L, zulu to 9L))
    val windowed = rga.insertAt(alpha, 2, "a").first.let { list ->
        checkNotNull(list.dropWindow(alpha, list.sequence.take(2).toSet())).first
    }
    return listOf(
        MergeCase(
            "Rga", Rga.wireSerializer(strings),
            checkNotNull(rga.insertAt(alpha, 1, "a").first.removeAt(2)).first, rga.insertAt(zulu, 1, "z").first,
            { it.toList().toString() },
            { checkNotNull(it.compact(everything, everything, everything)).first },
        ),
        // One side has dropped its oldest two and keeps a floor in their place.
        MergeCase("Rga with a window", Rga.wireSerializer(strings), windowed, rga.insertAt(zulu, 1, "z").first, { it.toList().toString() }),
        MergeCase(
            "Fugue", Fugue.wireSerializer(strings),
            checkNotNull(fugue.insertAt(alpha, 1, "a").first.insertAt(alpha, 3, "gone").first.removeAt(3)).first, fugue.insertAt(zulu, 1, "z").first,
            { it.toList().toString() },
            { checkNotNull(it.compact(everything, everything, everything)).first },
        ),
    )
}

private fun documents(): List<MergeCase<*>> {
    fun leaf(replica: ReplicaId, value: String) = JsonNode.Leaf(MVRegister.empty<JsonValue>().set(replica, JsonValue.Str(value)))
    fun array(replica: ReplicaId, value: String) =
        JsonNode.Array(Rga.empty<JsonNode>().insertAfter(replica, RgaId.HEAD, leaf(replica, value)).first)
    fun show(node: JsonNode?): String = when (node) {
        null -> "-"
        is JsonNode.Leaf -> node.register.values.map { "$it" }.inOrder()
        is JsonNode.Array -> node.rga.toList().map(::show).toString()
        is JsonNode.Object -> node.map.keys.sorted().map { "$it=${show(node.map[it])}" }.toString()
    }
    val (withA, a) = MovableTree.empty<String>().addNode(alpha, 1L, MovableTree.ROOT_ID, "a")
    val (tree, b) = withA.addNode(alpha, 2L, MovableTree.ROOT_ID, "b")
    val everything = VersionVector.of(mapOf(alpha to 9L, zulu to 9L))
    return listOf(
        // At one timestamp each side puts one node below the other. Only the first of the two moves counts.
        MergeCase(
            "MovableTree", MovableTree.serializer(strings),
            tree.move(alpha, 3L, a, b).first.move(alpha, 4L, a, MovableTree.ROOT_ID).first, tree.move(zulu, 3L, b, a).first,
            { merged -> listOf(a, b).map { "$it<${merged.parentOf(it)}" }.toString() },
            { checkNotNull(it.compact(everything, everything, everything)).first },
        ),
        // An array wins over a leaf, and an object over both.
        MergeCase("JsonNode", JsonNode.serializer(), leaf(zulu, "z"), array(alpha, "a"), ::show),
        MergeCase(
            "JsonCrdt", JsonCrdt.serializer(),
            JsonCrdt.empty(alpha).with({ it.set("list", array(alpha, "a")) }, { it.set("name", leaf(alpha, "a")) }),
            JsonCrdt.empty(zulu).with({ it.set("list", array(zulu, "z")) }, { it.set("name", leaf(zulu, "z")) }),
            { json -> listOf("list", "name").map { "$it=${show(json[it])}" }.toString() },
        ),
    )
}
