package us.tractat.kuilt.crdt

/**
 * One place in a [Document]: everything written there and not yet taken away.
 *
 * It holds no history of its own. Every dot in it comes from the one [DotContext] of the
 * [CausalMap] around it, which is never reset. So a place that is removed and written again
 * never uses a dot twice.
 *
 * Two people can write a value and an object to one place at once. Both stay in the state, and
 * [read] shows the object.
 */
internal class DocumentNode(
    /** Plain values: more than one after concurrent writes. */
    val values: DotFun<JsonValue> = DotFun(),
    /** A dot for each last write of an object here, or of anything in it. It tells an empty object from none. */
    val objects: DotSet = DotSet(),
    val fields: DotMap<String, DocumentNode> = DotMap(),
) : DotStore<DocumentNode> {

    /** The stores in this one. No dot stands in two of them, and [CausalMap.apply] checks that. */
    val parts: List<DotStore<*>> get() = listOf(values, objects, fields)

    override val dots: Set<Dot> get() = values.dots + objectDots

    /** The dots of the object here, and of all that is in it. */
    val objectDots: Set<Dot> get() = objects.dots + fields.dots

    override val isBottom: Boolean
        get() = values.values.isEmpty() && objects.dots.isEmpty() && fields.entries.values.all { it.isBottom }

    override val empty: DocumentNode get() = DocumentNode()

    override fun join(other: DocumentNode, context: DotContext, otherContext: DotContext): DocumentNode = DocumentNode(
        values.join(other.values, context, otherContext),
        objects.join(other.objects, context, otherContext),
        fields.join(other.fields, context, otherContext),
    )

    /** What a reader sees: an object before a value, and `null` when nothing is here. */
    fun read(): JsonContent? = when {
        objects.dots.isNotEmpty() || fields.entries.isNotEmpty() ->
            JsonContent.Object(fields.entries.mapValues { (key, node) -> checkNotNull(node.read()) { "an empty place at $key" } })
        values.values.isNotEmpty() -> JsonContent.Value(values.values.values.toSet())
        else -> null
    }

    override fun equals(other: Any?): Boolean =
        other is DocumentNode && values == other.values && objects == other.objects && fields == other.fields

    override fun hashCode(): Int = 31 * (31 * values.hashCode() + objects.hashCode()) + fields.hashCode()
    override fun toString(): String = "DocumentNode($values, $objects, $fields)"
}
