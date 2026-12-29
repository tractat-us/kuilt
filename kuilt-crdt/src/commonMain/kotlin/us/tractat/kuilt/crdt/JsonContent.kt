package us.tractat.kuilt.crdt

/**
 * What a caller writes into a [Document], and what a reader gets out of it: plain content, with no
 * dots. So nobody can write under a name that was used before (#3126).
 */
internal sealed interface JsonContent {
    /** Plain values. A caller writes one. A reader gets more than one after concurrent writes, and can write them elsewhere as they are. */
    data class Value(val candidates: Set<JsonValue>) : JsonContent {
        constructor(value: JsonValue) : this(setOf(value))

        init {
            require(candidates.isNotEmpty()) { "a value needs at least one candidate" }
        }
    }

    data class Object(val fields: Map<String, JsonContent> = emptyMap()) : JsonContent

    data class List(val elements: kotlin.collections.List<JsonContent> = emptyList()) : JsonContent
}
