package us.tractat.kuilt.core

/**
 * This throwable as a log line can hold it when a peer's bytes caused it: its class, a colon, and the start of
 * its message with control characters escaped.
 *
 * A decoder's message may quote the frame it refused, which makes it the peer's own text, as long as the peer
 * likes. Put into a log line as it is, it fills the log, and a line break in it starts a line of the peer's
 * choosing (#4628). Use this wherever a failure to decode a peer's frame is logged.
 */
@CoreInternalApi
public fun Throwable.describeForLog(): String {
    val type = this::class.simpleName ?: "an unnamed exception"
    val text = message ?: return type
    return "$type: ${text.start().escaped()}${if (text.length > MOST_CHARS) "… (${text.length} characters)" else ""}"
}

/** Never ends between the two halves of a surrogate pair. */
private fun String.start(): String = when {
    length <= MOST_CHARS -> this
    this[MOST_CHARS - 1].isHighSurrogate() -> take(MOST_CHARS - 1)
    else -> take(MOST_CHARS)
}

private fun String.escaped(): String = buildString {
    for (char in this@escaped) {
        when {
            char == '\n' -> append("\\n")
            char == '\r' -> append("\\r")
            char == '\t' -> append("\\t")
            char.isISOControl() || char.category in REARRANGES_A_LINE ->
                append("\\u").append(char.code.toString(radix = 16).padStart(4, '0'))
            else -> append(char)
        }
    }
}

private const val MOST_CHARS = 200

/** Besides the control characters: Unicode's own line breaks, and marks such as the one that turns text around. */
private val REARRANGES_A_LINE = setOf(CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR, CharCategory.FORMAT)
