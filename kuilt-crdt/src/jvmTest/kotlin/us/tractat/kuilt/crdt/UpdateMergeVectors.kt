package us.tractat.kuilt.crdt

import java.io.File

// not wire vectors: it writes them

/** Writes `MergeVectorBytes.kt`, whose path is the argument. Run by `./gradlew :kuilt-crdt:updateMergeVectors`. */
internal fun main(arguments: Array<String>) {
    fun linesOf(cases: List<MergeCase<*>>) = cases.flatMap { linesOf(it).entries }.joinToString("") { (name, value) ->
        "    \"$name\" to\n        \"$value\",\n"
    }
    fun exempt(cases: List<MergeCase<*>>) = if (cases.isEmpty()) "" else "    // not wire vectors: types outside the floor\n" + linesOf(cases)
    val (outside, inside) = mergeCases().partition { it.name in OUTSIDE_THE_FLOOR }
    File(arguments.single()).writeText(
        """
        |package us.tractat.kuilt.crdt
        |
        |// wire vectors: two states and what they merge to
        |
        |/**
        | * Two states of each [Quilted] type, what they merge to, what is left after a clean-up, and what an app reads.
        | *
        | * Written by `./gradlew :kuilt-crdt:updateMergeVectors`. See [MergeVectorTest] before you run it.
        | */
        |internal val MERGE_VECTOR_BYTES: Map<String, String> = mapOf(
        |
        """.trimMargin() + linesOf(inside) + exempt(outside) + ")\n",
    )
}
