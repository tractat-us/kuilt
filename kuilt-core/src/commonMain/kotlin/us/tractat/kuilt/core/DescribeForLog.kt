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
    return "$type: ${text.describeForLog()}"
}

/** A peer's own text as one log line can hold it: its start, with control characters escaped, and its length if it was cut. */
@CoreInternalApi
public fun String.describeForLog(): String =
    start().escaped() + if (length > MOST_CHARS) "… ($length characters)" else ""

/**
 * This throwable's stack trace, with every message in it as [describeForLog] writes it. Use this where the
 * trace is worth keeping and a peer's text may be in a message, such as when the application's own code throws
 * on a peer's arguments. Attaching the throwable to the line prints those messages whole (#4651).
 */
@CoreInternalApi
public fun Throwable.describeTraceForLog(): String =
    messages()
        .filter { it.describeForLog() != it }
        .sortedByDescending { it.length } // a message often quotes its cause's, which must not be cut out of it first
        .fold(stackTraceToString()) { trace, message -> trace.replace(message, message.describeForLog()) }

/** The messages of this throwable, its causes and everything suppressed, however they are linked. */
private fun Throwable.messages(): Set<String> {
    val seen = mutableSetOf<Throwable>()
    val waiting = ArrayDeque(listOf(this))
    while (waiting.isNotEmpty()) {
        val next = waiting.removeFirst()
        if (seen.add(next)) waiting += listOfNotNull(next.cause) + next.suppressedExceptions
    }
    return seen.mapNotNullTo(mutableSetOf()) { it.message }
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
