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

/** The cases of the types marked `outside` in `api/wire/kuilt-crdt.wire`. Their vectors may change in any release. There are none now. */
internal val OUTSIDE_THE_FLOOR = emptySet<String>()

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

/** Two items that share a register of a `HyperLogLog` of precision 4. [HIGH] sets it higher than [LOW]. */
private const val LOW = "ada"
private const val HIGH = "tom"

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
        // What one `add` sends: the cells it raised, and not the matrix.
        MergeCase(
            "CountMinSketch with a delta", CountMinSketch.serializer(),
            CountMinSketch.empty(width = 8, depth = 3).many(listOf("ada", "ada", "bob")) { add(it) },
            CountMinSketch.empty(width = 8, depth = 3).add("eve").delta,
            { counts -> listOf("ada", "bob", "eve").map(counts::estimate).toString() },
        ),
        // "ada" and "leo" share the cell of two rows, so the merge takes the larger of two counts there.
        MergeCase(
            "CountMinSketch, two deltas", CountMinSketch.serializer(),
            CountMinSketch.empty(width = 8, depth = 3).many(listOf("ada")) { add(it) }.add("ada").delta,
            CountMinSketch.empty(width = 8, depth = 3).add("leo").delta,
            { counts -> listOf("ada", "bob", "leo").map(counts::estimate).toString() },
        ),
        MergeCase(
            "HyperLogLog", HyperLogLog.serializer(),
            HyperLogLog.empty(precision = 4).many(listOf("ada", "bob", "eve")) { add(it) },
            HyperLogLog.empty(precision = 4).many(listOf("eve", "mal", "tom")) { add(it) },
            { "registers=${it.m}" },
        ),
        // A peer that reconnects sends an `add` again whose register has gone higher since. It must not go back down.
        MergeCase(
            "HyperLogLog with a delta it holds", HyperLogLog.serializer(),
            HyperLogLog.empty(precision = 4).many(listOf(LOW, HIGH)) { add(it) }, HyperLogLog.empty(precision = 4).add(LOW).delta,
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
    // Zulu has seen a "w" before "y", which alpha has not. So their elements after "x" have different right origins.
    val y = Fugue.empty<String>().insertAt(alpha, 0, "y").first
    val xy = y.insertAt(alpha, 0, "x").first
    val xwy = xy.piece(y.insertAt(zulu, 0, "w").first)
    return listOf(
        MergeCase(
            "Rga", Rga.wireSerializer(strings),
            checkNotNull(rga.insertAt(alpha, 1, "a").first.removeAt(2)).first, rga.insertAt(zulu, 1, "z").first,
            { it.toList().toString() },
            { checkNotNull(it.compact(everything)).first },
        ),
        // One side has dropped its oldest two and keeps a floor in their place.
        MergeCase("Rga with a window", Rga.wireSerializer(strings), windowed, rga.insertAt(zulu, 1, "z").first, { it.toList().toString() }),
        MergeCase(
            "Fugue", Fugue.wireSerializer(strings),
            checkNotNull(fugue.insertAt(alpha, 1, "a").first.insertAt(alpha, 3, "gone").first.removeAt(3)).first, fugue.insertAt(zulu, 1, "z").first,
            { it.toList().toString() },
            { checkNotNull(it.compact(everything)).first },
        ),
        // Both append, so both elements hang on the right of the last one. The later id comes first.
        MergeCase(
            "Fugue, two at the end", Fugue.wireSerializer(strings),
            fugue.insertAt(alpha, 2, "a").first, fugue.insertAt(zulu, 2, "z").first,
            { it.toList().toString() },
        ),
        // Here the one whose right origin is further right comes first, whatever its id.
        MergeCase(
            "Fugue, two right origins", Fugue.wireSerializer(strings),
            xy.insertAt(alpha, 1, "a").first, xwy.insertAt(zulu, 1, "z").first,
            { it.toList().toString() },
        ),
        // No honest replica writes these two. Each reader still has to settle them alike.
        MergeCase(
            "Rga, one id at two places", Rga.wireSerializer(strings),
            rgaOf(rgaInsert(1, "a"), rgaInsert(2, "b", after = 1), rgaInsert(3, "c"), rgaInsert(4, "d", after = 3), rgaInsert(5, "one", after = 4)),
            rgaOf(rgaInsert(1, "a"), rgaInsert(2, "b", after = 1), rgaInsert(3, "c", after = 2), rgaInsert(5, "other", after = 4)),
            { it.toList().toString() },
        ),
        MergeCase(
            "Fugue, one id at two places", Fugue.wireSerializer(strings),
            fugueOf(fugueInsert(1, "a"), fugueInsert(2, "b", under = 1), fugueInsert(3, "c"), fugueInsert(4, "d", under = 3), fugueInsert(5, "one", under = 4)),
            fugueOf(fugueInsert(1, "a"), fugueInsert(2, "b", under = 1), fugueInsert(3, "c", under = 2), fugueInsert(5, "other", under = 4)),
            { it.toList().toString() },
        ),
    )
}

private fun rgaId(n: Int) = if (n == 0) RgaId.HEAD else RgaId(n.toLong(), alpha, n.toLong())
private fun rgaInsert(n: Int, value: String, after: Int = 0) = RgaOp.Insert(rgaId(n), value, rgaId(after))
private fun rgaOf(vararg ops: RgaOp<String>) = ops.fold(Rga.empty<String>()) { list, op -> list.apply(op) }

private fun fugueId(n: Int) = if (n == 0) FugueId.HEAD else FugueId(n.toLong(), alpha, n.toLong())
private fun fugueInsert(n: Int, value: String, under: Int = 0) =
    FugueOp.Insert(fugueId(n), value, fugueId(under), FugueSide.Right, rightOrigin = null)
private fun fugueOf(vararg ops: FugueOp<String>) = ops.fold(Fugue.empty<String>()) { list, op -> list.apply(op) }

private fun documents(): List<MergeCase<*>> {
    // As it is read, and nothing sorted here: which element, candidate or field comes first is a rule of the document, and in no byte.
    fun show(content: JsonContent?): String = when (content) {
        null -> "-"
        is JsonContent.Value -> content.candidates.joinToString("|") { (it as JsonValue.Str).value }
        is JsonContent.List -> content.elements.map(::show).toString()
        is JsonContent.Object -> content.fields.map { (key, field) -> "$key=${show(field)}" }.toString()
    }
    fun text(value: String) = JsonContent.Value(value)
    val list = JsonPath("list")
    val common = JsonCrdt.empty().with({ it.set(alpha, list, JsonContent.List(text("1"), text("2"), text("3"))) })
    val (first, second, third) = common.elements(list)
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
        // Both type two elements behind the first one and one before it. One removes the second, and the other the third, in which
        // the first of them writes. Each makes another kind of thing at `kind`: an object is seen before a list.
        MergeCase(
            "JsonCrdt", JsonCrdt.serializer(),
            common.with(
                { it.insert(alpha, list, first, text("a1")) }, { it.insert(alpha, list, it.elements(list)[1], text("a2")) }, { it.insert(alpha, list, null, text("a0")) },
                { it.remove(alpha, list / second) }, { it.set(alpha, list / third, text("a3")) },
                { it.set(alpha, JsonPath("name"), text("a")) }, { it.set(alpha, JsonPath("kind"), JsonContent.List(text("a"))) },
            ),
            common.with(
                { it.insert(zulu, list, first, text("z1")) }, { it.insert(zulu, list, it.elements(list)[1], text("z2")) }, { it.insert(zulu, list, null, text("z0")) },
                { it.remove(zulu, list / third) },
                { it.set(zulu, JsonPath("name"), text("z")) }, { it.set(zulu, JsonPath("kind") / "z", text("z")) }, { it.set(zulu, JsonPath("kind") / "b", text("b")) },
            ),
            { show(it.content) },
        ),
        // Every tie in the order of a list, and the kinds that the case above leaves out. It is written by hand: few edits lead to these
        // ties, and no device makes the two elements that differ in their age alone. Keys go by their UTF-16, in which the emoji comes
        // before the wide `A`. By code points it would come after.
        MergeCase(
            "JsonCrdt, every tie", JsonCrdt.serializer(),
            handWritten(
                alpha,
                mapOf("0" to at(), "-1" to at(outwards[0].copy(left = true)), "-3" to at(outwards[2].copy(left = true)), "2" to at(outwards[1]), "4" to at(outwards[3]), "4 newer" to at(outwards[3], age = 4)),
                mapOf("a list and a value" to { valueNode(it, "hidden") }, "an object and a value" to { valueNode(it, "hidden") }, "\uFF21" to { valueNode(it, "after") }),
            ),
            handWritten(
                zulu,
                mapOf("-2" to at(outwards[1].copy(left = true)), "-4" to at(outwards[3].copy(left = true)), "1" to at(outwards[0]), "3" to at(outwards[2])),
                mapOf("a list and a value" to { DocumentNode(lists = DotSet(setOf(it))) }, "an object and a value" to { DocumentNode(objects = DotSet(setOf(it))) }, "\uD83D\uDE00" to { valueNode(it, "before") }),
            ),
            { show(it.content) },
        ),
    )
}

/** Four turns at one spot, the nearest to it first. The run decides, then its author, then the number. */
private val outwards = listOf(
    Hop(left = false, zulu, run = 1, seq = 7), Hop(left = false, alpha, run = 2, seq = 9), Hop(left = false, zulu, run = 2, seq = 5), Hop(left = false, zulu, run = 2, seq = 6),
)

/** The element at the start of the list, or one beside it. */
private fun at(vararg turn: Hop, age: Long = 3) = Position(listOf(Hop(left = false, alpha, run = 1, seq = 1)) + turn, age)

private fun valueNode(dot: Dot, text: String) = DocumentNode(values = DotFun(mapOf(dot to JsonValue.Str(text))))

/** A document with a list whose elements stand just where [elements] says, each with its name as its value, and with [fields] beside the list. */
private fun handWritten(author: ReplicaId, elements: Map<String, Position>, fields: Map<String, (Dot) -> DocumentNode>): JsonCrdt {
    var seq = 0L
    val list = DocumentNode(elements = DotMap(elements.entries.associate { (name, position) -> position to valueNode(Dot(author, ++seq), name) }))
    val all = fields.mapValues { (_, node) -> node(Dot(author, ++seq)) } + ("list" to list)
    return JsonCrdt(CausalMap.decoded(Causal(DotMap(all), DotContext.fromParts(mapOf(author to seq), emptySet()))))
}
