package us.tractat.kuilt.core.fabric

import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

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
    override val settings: Settings<LinkWindow> get() = WindowSettings

    override fun over(link: Connection, mine: ByteArray, theirs: ByteArray, run: LinkRun): Connection = PacedConnection(
        delegate = link,
        farWindow = settings.read(theirs),
        ownWindow = settings.read(mine),
        dispatcher = run.dispatcher,
        stallBound = run.stallBound,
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
internal class LinkRun(val dispatcher: CoroutineContext, val stallBound: Duration, val onLost: (LinkLoss) -> Unit)

/** What one end can say about itself on one link, for [Settings] to pick from. */
internal class OwnEnd(val window: LinkWindow, val replaceable: ReplaceableSettings)

/** A feature's fixed number of [bytes] in `Open`. */
internal abstract class Settings<T : Any>(val bytes: Int) {
    protected abstract fun of(end: OwnEnd): T
    protected abstract fun put(value: T, into: ByteArray)

    /** Read [section], which is [bytes] long. Throws [IllegalArgumentException] with what is wrong with it. */
    abstract fun read(section: ByteArray): T

    fun write(end: OwnEnd): ByteArray = ByteArray(bytes).also { put(of(end), into = it) }
}

private object WindowSettings : Settings<LinkWindow>(Int.SIZE_BYTES) {
    override fun of(end: OwnEnd): LinkWindow = end.window
    override fun put(value: LinkWindow, into: ByteArray) = into.writeInt(value.bytes, offset = 0)

    override fun read(section: ByteArray): LinkWindow {
        val window = section.readInt(offset = 0)
        // Four unsigned bytes on the wire. One of 2 GiB or more is more than this end will ever fill.
        return LinkWindow(if (window < 0) Int.MAX_VALUE else window)
    }
}

/**
 * What one end says on a link that another may replace.
 *
 * @property nonce drawn for this link alone. It settles two links dialled at the same moment.
 * @property drops how many times this end's seam had dropped a peer, whoever it was, when this link opened.
 * @property heard the highest [drops] this end has heard from the peer at the far end. It tells a seam that started
 *   again how high its own count once was.
 */
internal class ReplaceableSettings(val nonce: ByteArray, val drops: Long, val heard: Long) {
    init {
        require(nonce.size == NONCE_BYTES) { "a link's nonce is $NONCE_BYTES bytes, not ${nonce.size}" }
        require(drops >= 0) { "a drop count is never negative, was $drops" }
        require(heard >= 0) { "a count that was heard is never negative, was $heard" }
    }

    object Bytes : Settings<ReplaceableSettings>(NONCE_BYTES + 2 * Long.SIZE_BYTES) {
        override fun of(end: OwnEnd): ReplaceableSettings = end.replaceable

        override fun put(value: ReplaceableSettings, into: ByteArray) {
            value.nonce.copyInto(into)
            into.writeLong(value.drops, offset = NONCE_BYTES)
            into.writeLong(value.heard, offset = NONCE_BYTES + Long.SIZE_BYTES)
        }

        override fun read(section: ByteArray) = ReplaceableSettings(
            nonce = section.copyOf(NONCE_BYTES),
            drops = section.readLong(offset = NONCE_BYTES),
            heard = section.readLong(offset = NONCE_BYTES + Long.SIZE_BYTES),
        )
    }

    companion object {
        const val NONCE_BYTES: Int = 16
    }
}
