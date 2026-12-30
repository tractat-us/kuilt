package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.keepingTime
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * Something that both ends of a link have to do for it to work, and that kuilt's shared link layer supplies.
 *
 * It is on for a link only when both ends offered it in their [Hello]. A fact about one end alone, such as whether a
 * socket is encrypted, is a [Claim] in [LinkTraits] and not a feature.
 *
 * One object holds everything about a feature: its flag, its bytes and what it does. `docs/architecture/link-layer.md`
 * has the design.
 */
public sealed class LinkFeature {
    /** Its flag in [Hello]. */
    internal abstract val bit: Int

    /** What each end says about it in `Open`. */
    internal abstract val settings: Settings<*>
}

/** A feature that works on one link, by wrapping it. */
public sealed class OnOneLink : LinkFeature() {
    /** [link] with this feature on. [mine] and [theirs] are the settings that the two `Open`s carried. */
    internal abstract fun over(link: Connection, mine: ByteArray, theirs: ByteArray, run: LinkRun): Connection
}

/** A feature that is a rule between several links to one peer. The mesh applies it. */
public sealed class AcrossLinks : LinkFeature()

/** A slow reader is kept, and one that has stopped is let go. `docs/architecture/link-stall.md` has the rule. */
public object Paced : OnOneLink() {
    override val bit: Int get() = 0x0001
    override val settings: Settings<PacedSettings> get() = PacedSettings.Bytes

    // A report that is late costs this end the link, so the link's own work keeps time (#4978). No app code runs there.
    @OptIn(CoreInternalApi::class)
    override fun over(link: Connection, mine: ByteArray, theirs: ByteArray, run: LinkRun): Connection = PacedConnection(
        delegate = link,
        far = settings.read(theirs),
        own = settings.read(mine),
        dispatcher = run.dispatcher.keepingTime(),
        stallBound = run.stallBound,
        pathBound = run.pathBound,
        source = run.time,
        onLost = run.onLost,
    )

    override fun toString(): String = "PACED"
}

/**
 * Two links may join the same two peers, and both ends keep the same one. `docs/architecture/nw-rejoin.md` has the
 * rule.
 */
public object Replaceable : AcrossLinks() {
    override val bit: Int get() = 0x0002
    override val settings: Settings<ReplaceableSettings> get() = ReplaceableSettings.Bytes

    override fun toString(): String = "REPLACEABLE"
}

/**
 * Every feature, lowest bit first: the order of their settings in `Open`, and of their wrappers from the wire up.
 *
 * Outside the class, since an object cannot be listed while its own superclass is being set up.
 */
internal val linkFeatures: List<LinkFeature> = listOf<LinkFeature>(Paced, Replaceable).sortedBy { it.bit }

/** What a feature on one link runs with. [onLost] is called once if the feature finds that the link is lost. */
internal class LinkRun(
    val dispatcher: CoroutineContext,
    val stallBound: Duration,
    val pathBound: Duration,
    val time: TimeSource,
    val onLost: (LinkLoss) -> Unit,
)

/** What one end can say about itself on one link, for [Settings] to pick from. */
internal class OwnEnd(val window: LinkWindow, val largestFrame: Int, val replaceable: ReplaceableSettings)

/** A feature's fixed number of [bytes] in `Open`. */
internal abstract class Settings<T : Any>(val bytes: Int) {
    protected abstract fun of(end: OwnEnd): T
    protected abstract fun put(value: T, into: ByteArray)

    /** Read [section], which is [bytes] long. Throws [IllegalArgumentException] with what is wrong with it. */
    abstract fun read(section: ByteArray): T

    fun write(end: OwnEnd): ByteArray = ByteArray(bytes).also { put(of(end), into = it) }
}

/**
 * What one end says on a paced link.
 *
 * @property window how much it has room for before the far end has to wait.
 * @property largestFrame the largest frame it takes in. No piece on the wire is larger either, its tag included. So one
 *   number covers a host that joins no larger frame and a transport that reads no larger message.
 */
internal data class PacedSettings(val window: LinkWindow, val largestFrame: Int) {
    init {
        require(largestFrame >= PacedFrame.REPORT_BYTES) {
            "an end that takes in $largestFrame bytes at most cannot be paced: a report takes ${PacedFrame.REPORT_BYTES}"
        }
    }

    object Bytes : Settings<PacedSettings>(2 * Int.SIZE_BYTES) {
        override fun of(end: OwnEnd): PacedSettings = PacedSettings(end.window, end.largestFrame)

        override fun put(value: PacedSettings, into: ByteArray) {
            into.writeInt(value.window.bytes, offset = 0)
            into.writeInt(value.largestFrame, offset = Int.SIZE_BYTES)
        }

        override fun read(section: ByteArray) =
            PacedSettings(LinkWindow(section.readSize(offset = 0)), section.readSize(offset = Int.SIZE_BYTES))

        /** Four unsigned bytes on the wire. 2 GiB or more is more than this end will ever send. */
        private fun ByteArray.readSize(offset: Int): Int = readInt(offset).let { if (it < 0) Int.MAX_VALUE else it }
    }
}

/**
 * What one end says on a link that another may replace. [LinkRank] is made of what both say.
 *
 * @property nonce drawn for this link alone. It settles two links dialled at the same moment.
 * @property standing how this end stands with the peer at the far end as it says this.
 */
internal class ReplaceableSettings(val nonce: ByteArray, val standing: LinkStanding) {
    init {
        require(nonce.size == NONCE_BYTES) { "a link's nonce is $NONCE_BYTES bytes, not ${nonce.size}" }
    }

    object Bytes : Settings<ReplaceableSettings>(NONCE_BYTES + Long.SIZE_BYTES + 1) {
        private const val STANDING_AT = NONCE_BYTES + Long.SIZE_BYTES

        override fun of(end: OwnEnd): ReplaceableSettings = end.replaceable

        override fun put(value: ReplaceableSettings, into: ByteArray) {
            value.nonce.copyInto(into)
            into.writeLong(value.standing.number, offset = NONCE_BYTES)
            into[STANDING_AT] = if (value.standing.trustsNoLink) 1 else 0
        }

        override fun read(section: ByteArray) = ReplaceableSettings(
            nonce = section.copyOf(NONCE_BYTES),
            LinkStanding(section.readLong(offset = NONCE_BYTES), trustsNoLink = readFlag(section[STANDING_AT])),
        )

        private fun readFlag(byte: Byte): Boolean = when (byte) {
            0.toByte() -> false
            1.toByte() -> true
            else -> throw IllegalArgumentException("whether an end has a link that it trusts is 0 or 1, was $byte")
        }
    }

    companion object {
        const val NONCE_BYTES: Int = 16
    }
}
