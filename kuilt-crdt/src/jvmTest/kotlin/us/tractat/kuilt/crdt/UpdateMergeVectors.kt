package us.tractat.kuilt.crdt

import java.io.File

/** Writes `MergeVectorBytes.kt`, whose path is the argument. Run by `./gradlew :kuilt-crdt:updateMergeVectors`. */
internal fun main(arguments: Array<String>) {
    val lines = mergeCases().flatMap { linesOf(it).entries }.joinToString("") { (name, value) ->
        "    \"$name\" to\n        \"$value\",\n"
    }
    File(arguments.single()).writeText(
        """
        |package us.tractat.kuilt.crdt
        |
        |/**
        | * Two states of each [Quilted] type, what they merge to, what is left after a clean-up, and what an app reads.
        | *
        | * Written by `./gradlew :kuilt-crdt:updateMergeVectors`. See [MergeVectorTest] before you run it.
        | */
        |internal val MERGE_VECTOR_BYTES: Map<String, String> = mapOf(
        |
        """.trimMargin() + lines + ")\n",
    )
}
