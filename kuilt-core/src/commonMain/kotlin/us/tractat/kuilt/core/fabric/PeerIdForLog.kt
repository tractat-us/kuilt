package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId

/**
 * This id as a log line or an exception's message may hold it.
 *
 * A far end picks its own id, and it may be up to 65535 bytes of anything. So a character that could end the line, turn
 * its reading direction or command a terminal is escaped (`\u000a`), and an id over 64 characters is cut and says how
 * long it was. An ordinary id comes out as it is.
 */
@CoreInternalApi
public fun PeerId.forLog(): String {
    if (value.length <= LOGGED_ID) return value.escaped()
    // Not between the two halves of one character.
    val cut = if (value[LOGGED_ID - 1].isHighSurrogate()) LOGGED_ID - 1 else LOGGED_ID
    return "${value.take(cut).escaped()}… (${value.length} characters)"
}

private const val LOGGED_ID = 64

private val UNSAFE = setOf(CharCategory.CONTROL, CharCategory.FORMAT, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR)

private fun String.escaped(): String = buildString {
    for (char in this@escaped) {
        when {
            // So that an id that spells out an escape does not read as one.
            char == '\\' -> append("\\\\")
            char.category in UNSAFE -> append("\\u").append(char.code.toString(HEX).padStart(HEX_DIGITS, '0'))
            else -> append(char)
        }
    }
}

private const val HEX = 16
private const val HEX_DIGITS = 4
