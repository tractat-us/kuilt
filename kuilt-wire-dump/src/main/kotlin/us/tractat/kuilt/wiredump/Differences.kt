package us.tractat.kuilt.wiredump

/** What is another way in [new] than in [old], one line for each, for somebody who has to find it. */
internal fun changes(old: Shape?, new: Shape?): List<String> {
    val before = old?.lines().orEmpty()
    val after = new?.lines().orEmpty()
    val gone = before - after.toSet()
    val added = after - before.toSet()
    return when {
        before == after -> emptyList()
        gone.isEmpty() && added.isEmpty() -> {
            val start = before.zip(after).indexOfFirst { (was, now) -> was != now }.coerceAtLeast(0)
            listOf("- in the order ${before.drop(start).joinToString()}", "+ in the order ${after.drop(start).joinToString()}")
        }
        else -> gone.map { "- $it" } + added.map { "+ $it" }
    }
}

/** A field of a kind has the kind in front, so that a line says where it is. */
private fun Shape.lines(): List<String> = when (this) {
    is Shape.Plain -> listOf(text)
    is Shape.Fields -> noteLine(notes) + fields.map { "$it" }
    is Shape.Enumerated -> noteLine(notes) + values
    is Shape.OneOf -> noteLine(notes) + kinds.flatMap { (name, kind) -> listOf("the kind $name") + kind.lines().map { "$name: $it" } }
}

private fun noteLine(notes: String): List<String> = listOfNotNull("the whole type with $notes".takeIf { notes.isNotEmpty() })
