package us.tractat.kuilt.presence

import us.tractat.kuilt.gossip.RelayAuthor
import us.tractat.kuilt.gossip.RelayEntry
import us.tractat.kuilt.gossip.RelayPolicy
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.PresenceStatement

/** Bytes of a statement that are neither its board's name nor its value. */
private const val STATEMENT_OVERHEAD_BYTES = 136

/** What a statement for [board] adds to its value. */
internal fun statementOverhead(board: String): Int = STATEMENT_OVERHEAD_BYTES + board.encodeToByteArray().size

/**
 * The relay's check for one board: a payload is new when it is a statement for [board], no longer
 * than [config] allows, signed by its author, with a higher counter than any before it.
 *
 * The size comes first, before the payload is parsed or queued.
 */
internal fun presenceRelay(
    board: String,
    config: PresenceConfig,
    keyScheme: KeyScheme,
): RelayPolicy.NewestPerAuthor {
    val maxPayloadBytes = statementOverhead(board) + config.maxValueBytes
    return RelayPolicy.NewestPerAuthor(
        read = { payload ->
            payload.takeIf { it.size <= maxPayloadBytes }
                ?.let(PresenceStatement::decode)
                ?.takeIf { it.scope == board }
                ?.let { RelayEntry(RelayAuthor(it.author.compressedPoint()), it.counter) }
        },
        verify = { payload -> PresenceStatement.decode(payload)?.isSignedByAuthor(keyScheme) ?: false },
        maxAuthors = config.maxAuthors,
        forgetAfter = config.forgetAfter,
    )
}
