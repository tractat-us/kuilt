package us.tractat.kuilt.gossip

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.core.Seam
import kotlin.random.Random
import kotlin.time.Instant

/**
 * Relay signed "I am here" entries across a lobby. [parse] finds the author's key and the counter in
 * an entry's bytes, and [signatureHolds] checks its signature.
 */
public fun relayNewestPerAuthorSample(
    lobby: Seam,
    scope: CoroutineScope,
    random: Random,
    clock: () -> Instant,
    parse: (ByteArray) -> Pair<ByteArray, Long>?,
    signatureHolds: suspend (ByteArray) -> Boolean,
): GossipSeam {
    val gossip = GossipSeam(
        base = lobby,
        random = random,
        clock = clock,
        relay = RelayPolicy.NewestPerAuthor(
            // Every copy comes through here: parse, and check nothing costly.
            read = { entry -> parse(entry)?.let { (key, counter) -> RelayEntry(RelayAuthor(key), counter) } },
            // Once for each new entry.
            verify = { entry -> signatureHolds(entry) },
        ),
    )
    gossip.start(scope)
    return gossip
}
