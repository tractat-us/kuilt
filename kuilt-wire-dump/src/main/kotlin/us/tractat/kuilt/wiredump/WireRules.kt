package us.tractat.kuilt.wiredump

/** What the marks allow. Each function answers with one line for each thing that is wrong. */
internal object WireRules {

    /** Marks that cannot be true, in [types] of the whole repository. */
    fun wrongMarks(types: Collection<WireType>): List<String> {
        val marks = types.associate { it.name to it.mark }
        return types.flatMap { type ->
            val held = namesIn(type.shape).mapNotNull { name -> marks[name]?.let { name to it } }
            listOfNotNull(
                "${type.name} has no mark. Put ${Mark.entries.filterNot { it == Mark.Unmarked }.joinToString(" or ") { it.word }} in front of it."
                    .takeIf { type.mark == Mark.Unmarked },
                "${type.name} is an enum, and a reader fails on a value that it does not know. So it is fixed."
                    .takeIf { type.shape is Shape.Enumerated && type.mark in setOf(Mark.Growing, Mark.Open) },
                "${type.name} has no kinds, so it cannot be open.".takeIf { type.shape !is Shape.OneOf && type.mark == Mark.Open },
            ) + held.mapNotNull { (name, mark) -> wrongInside(type, name, mark) }
        }
    }

    private fun wrongInside(holder: WireType, name: String, mark: Mark): String? = when {
        holder.mark == Mark.Outside || holder.mark == Mark.Unmarked || name == holder.name -> null
        mark == Mark.Outside -> "${holder.name} is ${holder.mark.word} and holds $name, which is outside the floor."
        mark == Mark.Open -> "${holder.name} holds $name, which is open. A reader that does not know a kind of it loses the whole ${holder.name}."
        mark == Mark.Growing && holder.mark == Mark.Fixed -> "${holder.name} is fixed and holds $name, which is growing."
        else -> null
    }

    /** A name in the text of a type. One with a `{` after it is written out there, and is not a reference. */
    private val name = Regex("""[\w.$]+(?![\w.$]|\{)""")

    private fun namesIn(shape: Shape): Set<String> = when (shape) {
        is Shape.Plain -> name.findAll(shape.text).map { it.value }.toSet()
        is Shape.Fields -> shape.fields.flatMap { field -> name.findAll(field.type).map { it.value } }.toSet()
        is Shape.Enumerated -> emptySet()
        is Shape.OneOf -> shape.kinds.values.flatMap(::namesIn).toSet()
    }

    /**
     * What a member on a release would not survive, from [floor] to [now]. The marks of that release decide, so nobody
     * gets a change through by writing another mark.
     */
    fun breaks(floor: Collection<WireType>, now: Collection<WireType>): List<String> {
        val current = now.associateBy { it.name }
        return floor.filterNot { it.mark == Mark.Outside }.flatMap { old ->
            val new = current[old.name]
            when {
                new == null -> listOf("${old.name} is gone. A class that only has a new name keeps the old one with @SerialName.")
                old.mark == Mark.Fixed || old.mark == Mark.Unmarked ->
                    listOfNotNull((listOf("${old.name} is fixed and has changed:") + changes(old.shape, new.shape)).joinToString("\n    ").takeIf { old.shape != new.shape })
                else -> brokenGrowth(old.name, old.shape, new.shape, mayGainKinds = old.mark == Mark.Open)
            }
        }
    }

    private fun brokenGrowth(name: String, old: Shape, new: Shape, mayGainKinds: Boolean): List<String> = when {
        old is Shape.Fields && new is Shape.Fields -> brokenNotes(name, old.notes, new.notes) + brokenFields(name, old, new)
        old is Shape.OneOf && new is Shape.OneOf -> {
            val gained = if (mayGainKinds) emptySet() else new.kinds.keys - old.kinds.keys
            brokenNotes(name, old.notes, new.notes) + gained.map { "$name has a new kind, $it, and it may only gain optional fields." } +
                old.kinds.flatMap { (kind, shape) ->
                    new.kinds[kind]?.let { brokenGrowth("$name \"$kind\"", shape, it, mayGainKinds = false) }
                        ?: listOf("$name has lost its kind $kind.")
                }
        }
        else -> listOfNotNull("$name is written as something else.".takeIf { old != new })
    }

    private fun brokenNotes(name: String, was: String, now: String): List<String> =
        listOfNotNull("$name is written another way: it was ${was.ifEmpty { "plain" }} and is ${now.ifEmpty { "plain" }}.".takeIf { was != now })

    private fun brokenFields(name: String, old: Shape.Fields, new: Shape.Fields): List<String> {
        val before = old.fields.associateBy { it.name }
        val after = new.fields.associateBy { it.name }
        return before.mapNotNull { (field, was) ->
            when (val now = after[field]) {
                null -> "$name has lost its field $field."
                was -> null
                else -> "$name writes its field $field another way: it was \"$was\" and is \"$now\"."
            }
        } + (after - before.keys).values.filterNot { it.optional }.map {
            "$name has a new field, ${it.name}, that is not optional. An older member never sends it."
        }
    }
}
