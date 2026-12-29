package us.tractat.kuilt.crdt

/**
 * What is written into a [JsonCrdt], and what is read out of it: plain values, objects and lists.
 *
 * It holds nothing of who wrote it or when. So what was read at one place can be written at another as it is.
 *
 * A later version may add another kind, so give a `when` over this an `else` if it has to go on compiling.
 */
public sealed interface JsonContent {
    /**
     * A plain value. When it is read it can have more than one of [candidates], after people wrote at the same time.
     * One more write settles it.
     *
     * All devices read the candidates in the same order, so an app that has room for one can show the first.
     *
     * **Written with several candidates, it stays open between them.** So a copy of a conflict is a conflict.
     *
     * @throws IllegalArgumentException if [candidates] is empty.
     */
    public data class Value(public val candidates: Set<JsonValue>) : JsonContent {
        public constructor(value: JsonValue) : this(setOf(value))
        public constructor(value: String) : this(JsonValue.Str(value))
        public constructor(value: Boolean) : this(JsonValue.Bool(value))
        public constructor(value: Double) : this(JsonValue.Num(value))
        public constructor(value: Int) : this(JsonValue.Num(value.toDouble()))

        init {
            require(candidates.isNotEmpty()) { "a value needs at least one candidate" }
        }
    }

    public data class Object(public val fields: Map<String, JsonContent>) : JsonContent {
        public constructor(vararg fields: Pair<String, JsonContent>) : this(mapOf(*fields))
    }

    public data class List(public val elements: kotlin.collections.List<JsonContent>) : JsonContent {
        public constructor(vararg elements: JsonContent) : this(elements.asList())
    }
}
