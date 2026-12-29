package us.tractat.kuilt.crdt

/**
 * One place in a [Document]: everything written there and not yet taken away.
 *
 * It holds no history of its own. Every dot in it comes from the one [DotContext] of the
 * [CausalMap] around it, which is never reset. So a place that is removed and written again
 * never uses a dot twice.
 *
 * People can write a value, a list and an object to one place at once. All stay in the state, and
 * [read] shows the object, or else the list.
 */
internal class DocumentNode(
    /** Plain values: more than one after concurrent writes. */
    val values: DotFun<JsonValue> = DotFun(),
    /** A dot for each last write of an object here, or of anything in it. It tells an empty object from none. */
    val objects: DotSet = DotSet(),
    val fields: DotMap<String, DocumentNode> = DotMap(),
    /** The same for a list as [objects] for an object. */
    val lists: DotSet = DotSet(),
    val elements: DotMap<Position, DocumentNode> = DotMap(),
) : DotStore<DocumentNode> {

    /** The stores in this one. No dot stands in two of them, and [CausalMap.changeTo] checks that. */
    val parts: List<DotStore<*>> get() = listOf(values, objects, fields, lists, elements)

    override val dots: Set<Dot> get() = values.dots + objectDots + listDots

    /** The dots of the object here, and of all that is in it. */
    val objectDots: Set<Dot> get() = objects.dots + fields.dots

    /** The dots of the list here, and of all that is in it. */
    val listDots: Set<Dot> get() = lists.dots + elements.dots

    override val isBottom: Boolean
        get() = values.values.isEmpty() && objects.dots.isEmpty() && fields.entries.values.all { it.isBottom } &&
            lists.dots.isEmpty() && elements.entries.values.all { it.isBottom }

    override val empty: DocumentNode get() = DocumentNode()

    override fun join(other: DocumentNode, context: DotContext, otherContext: DotContext): DocumentNode = DocumentNode(
        values.join(other.values, context, otherContext),
        objects.join(other.objects, context, otherContext),
        fields.join(other.fields, context, otherContext),
        lists.join(other.lists, context, otherContext),
        elements.join(other.elements, context, otherContext),
    )

    fun at(step: PathStep): DocumentNode? = when (step) {
        is PathStep.Key -> fields.entries[step.name]
        is PathStep.Element -> elements.entries[step.position]
    }

    /** This place with [node] at [step], or with nothing there if [node] is bottom. All else stays as it is. */
    fun with(step: PathStep, node: DocumentNode): DocumentNode = when (step) {
        is PathStep.Key -> DocumentNode(values, objects, fields.with(step.name, node), lists, elements)
        is PathStep.Element -> DocumentNode(values, objects, fields, lists, elements.with(step.position, node))
    }

    /** What stands here under one of [some]. */
    fun of(some: Set<Dot>): DocumentNode = DocumentNode(
        DotFun(values.values.filterKeys { it in some }),
        DotSet(objects.dots.intersect(some)),
        fields.of(some),
        DotSet(lists.dots.intersect(some)),
        elements.of(some),
    )

    /** The elements of the list here, first to last. */
    fun order(): List<Position> = elements.entries.keys.sorted()

    /** The kind that a reader sees: an object before a list before a value, and `null` when nothing is here. */
    val shows: Kind?
        get() = when {
            objects.dots.isNotEmpty() || fields.entries.isNotEmpty() -> Kind.OBJECT
            lists.dots.isNotEmpty() || elements.entries.isNotEmpty() -> Kind.LIST
            values.values.isNotEmpty() -> Kind.VALUE
            else -> null
        }

    /** What a reader sees here. Fields and candidates are in one order on every device, so that `first()` is the same for all. */
    fun read(): JsonContent? = when (shows) {
        Kind.OBJECT ->
            JsonContent.Object(fields.entries.keys.sorted().associateWith { checkNotNull(fields.entries[it]?.read()) { "an empty place at $it" } })
        Kind.LIST ->
            JsonContent.List(order().map { checkNotNull(elements.entries[it]?.read()) { "an empty place at $it" } })
        Kind.VALUE -> JsonContent.Value(values.values.entries.sortedBy { it.key }.mapTo(LinkedHashSet()) { it.value })
        null -> null
    }

    override fun equals(other: Any?): Boolean =
        other is DocumentNode && parts == other.parts

    override fun hashCode(): Int = parts.hashCode()
    override fun toString(): String = "DocumentNode($values, $objects, $fields, $lists, $elements)"
}

private fun <K> DotMap<K, DocumentNode>.with(key: K, node: DocumentNode): DotMap<K, DocumentNode> {
    val changed = LinkedHashMap(entries)
    if (node.isBottom) changed.remove(key) else changed[key] = node
    return DotMap(changed)
}

private fun <K> DotMap<K, DocumentNode>.of(some: Set<Dot>): DotMap<K, DocumentNode> =
    if (entries.isEmpty()) this else DotMap(entries.mapValues { it.value.of(some) }.filterValues { !it.isBottom })

/** What can stand at a place. */
internal enum class Kind { VALUE, OBJECT, LIST }
