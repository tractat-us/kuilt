package us.tractat.kuilt.gossip

import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * How a [GossipSeam] tells a new broadcast from a repeat, and so what it relays and delivers.
 *
 * Every seam of one overlay uses the same policy. The frame layout is the same under both, so nothing
 * detects a mismatch.
 */
public sealed interface RelayPolicy {
    /**
     * A frame is new when its header's origin and number are new, and each origin's frames are
     * delivered in the order it sent them. The default, and what `Quilter` needs.
     *
     * The header is not authenticated. A device in the overlay can send a frame that names another
     * origin, and one with a very high number silences that origin.
     */
    public data object InOrder : RelayPolicy

    /**
     * A frame is new when its **payload** passes the app's own check with a higher counter than any
     * seen from its author. The newest entry wins, and none is held back or resent. For state that
     * each device restates, such as "I am here", where an old entry is worth nothing.
     *
     * The app supplies the check in two halves, so that repeats are dropped before the costly one:
     *
     * - [read] names the payload's author and counter, or returns `null` to refuse it. It runs on
     *   every copy that arrives, before the frame is queued, so it must be quick. It can run on
     *   several threads at once, because [GossipSeam.broadcast] calls it too. **It must refuse a
     *   payload longer than any the app sends**: a queue counts frames, not bytes, so its places
     *   could otherwise be filled with frames as large as the fabric carries.
     * - [verify] says whether the payload is really that author's, by a signature for example. It
     *   runs once for each new entry and may suspend. **It must finish**: the seam checks one frame
     *   at a time, so a check that never returns stops the relay, though not the heartbeats.
     *
     * Neither may change the array it is given. One that throws refuses the frame.
     *
     * What a [GossipSeam] does with an arriving frame:
     *
     * 1. Reads it, and drops it if that fails or its counter is not above the author's highest.
     * 2. Queues it under the link it came from: 64 places each, oldest dropped.
     * 3. In a separate worker, takes one frame from each link in turn, compares the counter again,
     *    and verifies it. A frame that fails changes nothing and goes no further.
     * 4. Raises the author's counter, passes the payload to every active neighbour but the one it
     *    came from, and delivers it.
     *
     * So the header is ignored, its hop limit included, and each hop writes its own. The counter
     * alone ends the flood, because a device passes each one on only once.
     *
     * **What changes for the app:**
     *
     * - [GossipSeam.sendTo] throws, and a frame with no gossip header is dropped. Either would get
     *   round the check.
     * - A delivered frame's `sender` is the neighbour it arrived from, not its author. Take the
     *   author from the payload, which is the part that was checked.
     * - [GossipSeam.broadcast] throws [IllegalArgumentException] for a payload [read] refuses. It
     *   does not call [verify]. A counter not above the author's highest is not sent.
     * - Delivery never waits for a slow collector. When the buffer is full its oldest frame is
     *   dropped, whatever overflow the seam's `DeliveryPolicy` names.
     * - Closing the seam drops the frames still queued for a check.
     *
     * **A neighbour that stops reading can stop this device's relay**, on a fabric whose `sendTo`
     * waits for it. The worker sends to one neighbour at a time, so every later entry waits, and
     * the one being sent is delivered to this device's own app only after that send returns. That
     * neighbour is then not noticed as silent either, and once 256 more frames have arrived no
     * heartbeat is answered, so the other neighbours give this device up (#4477). kuilt sets no time
     * limit on a `sendTo` over TCP, WebSocket or its own TLS sockets, or in memory.
     *
     * **Memory.** One counter is kept for each author, for at least [forgetAfter] after it last
     * rose. At [maxAuthors] a new author is refused, so a stranger's invented keys can keep
     * newcomers out but can't push out an author already known. An author this device broadcasts for
     * is always admitted. **A forgotten author's old entries are new again**, so [forgetAfter] must
     * outlast whatever the app builds on an entry. It is measured in time the device was awake,
     * which can only make it longer.
     *
     * **What it does not limit** is an author with a valid key: each higher counter it signs is
     * verified, relayed and delivered by every device.
     *
     * @sample us.tractat.kuilt.gossip.relayNewestPerAuthorSample
     * @property maxAuthors how many authors' counters are kept.
     * @property forgetAfter how long a counter is kept after it last rose.
     */
    public class NewestPerAuthor(
        internal val read: (ByteArray) -> RelayEntry?,
        internal val verify: suspend (ByteArray) -> Boolean,
        public val maxAuthors: Int = DEFAULT_MAX_AUTHORS,
        public val forgetAfter: Duration = DEFAULT_FORGET_AFTER,
    ) : RelayPolicy {
        init {
            require(maxAuthors > 0) { "maxAuthors must be positive (was $maxAuthors)" }
            require(forgetAfter > Duration.ZERO) { "forgetAfter must be positive (was $forgetAfter)" }
        }

        public companion object {
            /** Default for [maxAuthors]. */
            public const val DEFAULT_MAX_AUTHORS: Int = 1024

            /** Default for [forgetAfter]. */
            public val DEFAULT_FORGET_AFTER: Duration = 1.hours

            /** Frames that wait for a check on each link. [NewestPerAuthor]'s KDoc says the number. */
            internal const val LINK_QUEUE_CAPACITY: Int = 64
        }
    }
}

/** Whose entry a payload is and which one, as [RelayPolicy.NewestPerAuthor]'s `read` finds them. */
public class RelayEntry(
    public val author: RelayAuthor,
    public val counter: Long,
)

/**
 * An author, as bytes that only the app understands: a public key, for example. Two are equal when
 * their bytes are.
 *
 * At most [MAX_BYTES], because a [GossipSeam] keeps one for each author it has heard.
 *
 * @throws IllegalArgumentException if [bytes] is empty or longer than [MAX_BYTES].
 */
public class RelayAuthor(bytes: ByteArray) {
    init {
        require(bytes.size in 1..MAX_BYTES) { "an author is 1 to $MAX_BYTES bytes, was ${bytes.size}" }
    }

    private val bytes = bytes.copyOf()

    override fun equals(other: Any?): Boolean = other is RelayAuthor && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = "RelayAuthor(${bytes.toHexString()})"

    public companion object {
        /** The longest author accepted. */
        public const val MAX_BYTES: Int = 128
    }
}
