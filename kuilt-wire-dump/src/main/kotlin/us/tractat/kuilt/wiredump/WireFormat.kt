package us.tractat.kuilt.wiredump

/** What may become of a type from the floor release on (`docs/architecture/session.md`, #4572). */
internal enum class Mark(val word: String, val means: String) {
    Fixed("fixed", "may not change"),
    Growing("growing", "may gain optional fields: an older reader skips them, or never gets to read them"),
    Open("open", "may also gain kinds: an older reader drops those"),
    Outside("outside", "is not covered by the floor"),
    Unmarked("unmarked", "is new, and somebody has to choose one of the other marks"),
    ;

    companion object {
        fun of(word: String): Mark? = entries.firstOrNull { it.word == word }
    }
}

/** One field: its [name], the text of its [type], and whether a writer may leave it out. */
internal data class Field(val name: String, val type: String, val optional: Boolean) {
    override fun toString(): String = "$name: $type" + if (optional) OPTIONAL else ""

    companion object {
        private const val OPTIONAL = " (optional)"

        fun parse(line: String): Field {
            val body = line.removeSuffix(OPTIONAL)
            require(": " in body) { "not a field: $line" }
            return Field(body.substringBefore(": "), body.substringAfter(": "), optional = body != line)
        }
    }
}

/** What a type is written as. The `notes` are the annotations of the whole type that change its bytes, or nothing. */
internal sealed interface Shape {
    /** A type with nothing inside that can be named: a value class, a list, a primitive. */
    data class Plain(val text: String) : Shape

    data class Fields(val fields: List<Field>, val notes: String = "") : Shape

    data class Enumerated(val values: List<String>, val notes: String = "") : Shape

    /** A sealed type: what each kind is, under the name that is on the wire. */
    data class OneOf(val kinds: Map<String, Shape>, val notes: String = "") : Shape
}

/** The [notes] are the comment lines in front of it. Like the [mark], they are written by hand and kept. */
internal data class WireType(val name: String, val mark: Mark, val shape: Shape, val notes: List<String> = emptyList())

/** The text of a committed dump, and back. */
internal object WireText {
    private const val INDENT = "  "
    private const val FIELDS = "fields"
    private const val ENUM = "enum"
    private const val ONE_OF = "one of"

    fun write(module: String, types: Collection<WireType>): String = buildString {
        appendLine("// The wire and stored formats of :$module, read from its serializers. The build checks this file.")
        appendLine("// After a change that is meant: ./gradlew :$module:updateWireFormats")
        appendLine("// By hand are only the comments in front of a type, and its first word:")
        Mark.entries.forEach { appendLine("//   ${it.word}: ${it.means}") }
        types.sortedBy { it.name }.forEach { type ->
            appendLine()
            type.notes.forEach(::appendLine)
            appendShape("${type.mark.word} ${type.name}", type.shape, "")
        }
    }

    private fun StringBuilder.appendShape(head: String, shape: Shape, indent: String) {
        when (shape) {
            is Shape.Plain -> appendLine("$indent$head = ${shape.text}")
            is Shape.Fields -> {
                appendLine("$indent$head = ${withNotes(FIELDS, shape.notes)}")
                shape.fields.forEach { appendLine("$indent$INDENT$it") }
            }
            is Shape.Enumerated -> {
                appendLine("$indent$head = ${withNotes(ENUM, shape.notes)}")
                shape.values.forEach { appendLine("$indent$INDENT$it") }
            }
            is Shape.OneOf -> {
                appendLine("$indent$head = ${withNotes(ONE_OF, shape.notes)}")
                shape.kinds.forEach { (name, kind) -> appendShape(name, kind, indent + INDENT) }
            }
        }
    }

    private fun withNotes(word: String, notes: String): String = if (notes.isEmpty()) word else "$word $notes"

    /** Blank lines part the types. The first part is the head of the file. */
    fun read(text: String): List<WireType> = text.trim().split("\n\n").drop(1).map { part ->
        val (notes, rest) = part.lines().partition { it.startsWith("//") }
        val lines = ArrayDeque(rest)
        val (head, shape) = readShape(lines, depth = 0)
        require(lines.isEmpty()) { "not a part of $head: ${lines.first()}" }
        val mark = requireNotNull(Mark.of(head.substringBefore(' '))) {
            "a type starts with one of ${Mark.entries.map { it.word }}: $head"
        }
        WireType(head.substringAfter(' '), mark, shape, notes)
    }

    private fun readShape(lines: ArrayDeque<String>, depth: Int): Pair<String, Shape> {
        val line = lines.removeFirst().drop(depth * INDENT.length)
        require(" = " in line && !line.startsWith(" ")) { "not a type: $line" }
        val name = line.substringBefore(" = ")
        val inner = INDENT.repeat(depth + 1)
        fun members(): List<String> = buildList {
            while (lines.firstOrNull()?.startsWith(inner) == true) add(lines.removeFirst().drop(inner.length))
        }
        val text = line.substringAfter(" = ")
        val notes = text.substringAfter(" @", "").let { if (it.isEmpty()) "" else "@$it" }
        val shape = when (text.substringBefore(" @")) {
            FIELDS -> Shape.Fields(members().map(Field::parse), notes)
            ENUM -> Shape.Enumerated(members(), notes)
            ONE_OF -> Shape.OneOf(
                buildMap {
                    while (lines.firstOrNull()?.startsWith(inner) == true) {
                        val (kind, kindShape) = readShape(lines, depth + 1)
                        put(kind, kindShape)
                    }
                },
                notes,
            )
            else -> Shape.Plain(text)
        }
        return name to shape
    }
}
