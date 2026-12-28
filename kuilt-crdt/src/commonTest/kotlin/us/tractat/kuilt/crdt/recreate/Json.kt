package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.JsonValue

/** What a caller writes, and what a reader gets. No dots, so nobody can write under a stale name. */
internal sealed interface Json {
    data class Value(val candidates: Set<JsonValue>) : Json {
        constructor(value: JsonValue) : this(setOf(value))
    }

    data class Object(val fields: Map<String, Json> = emptyMap()) : Json
    data class List(val elements: kotlin.collections.List<Json> = emptyList()) : Json
}

/** How a list element is written in a path that says only that it is one. */
internal const val ELEMENT: String = "#"

/** The value that the action with this [stamp] writes. */
internal fun stamped(stamp: Int): Json.Value = Json.Value(JsonValue.Num(stamp.toDouble()))

internal fun stampOf(value: JsonValue): Int = (value as JsonValue.Num).value.toInt()
