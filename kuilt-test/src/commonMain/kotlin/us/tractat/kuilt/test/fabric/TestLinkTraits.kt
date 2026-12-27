package us.tractat.kuilt.test.fabric

import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.LinkFeature
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.Path

/**
 * What a hand-written test link says it can do: nothing, unless the test names it.
 *
 * For a fake that is about something else. A real transport writes its own [LinkTraits], where each "no" says why.
 */
public fun testLinkTraits(
    sends: FrameLimit = FrameLimit.Unknown(REASON),
    receives: FrameLimit = FrameLimit.Unknown(REASON),
    encrypted: Claim = Claim.No(REASON),
    flush: Flush = Flush.No(REASON),
    path: Path = Path.No(REASON),
    native: Set<LinkFeature> = emptySet(),
): LinkTraits = LinkTraits(sends, receives, encrypted, flush, path, native)

private const val REASON = "a test link, and the test does not say"

/** [bytes] as a limit, where `null` is a test link that names none. */
internal fun frameLimit(bytes: Int?): FrameLimit = bytes?.let { FrameLimit.AtMost(it) } ?: FrameLimit.Unknown(REASON)
