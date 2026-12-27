package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.PeerId

/** What one [Hello] says: who sent it, and its 16 flags, those that this build does not know included. */
internal data class LinkHello(val peerId: PeerId, val flags: Int) {
    constructor(peerId: PeerId, offers: Set<LinkFeature>) :
        this(peerId, offers.fold(0) { flags, feature -> flags or feature.bit })

    fun offers(feature: LinkFeature): Boolean = flags and feature.bit != 0
}

/**
 * The features that are on for one link: those that both Hellos offered. It is made from the two and nothing else, so
 * both ends have the same. A flag that this build does not know is in neither.
 */
internal class AgreedFeatures(mine: LinkHello, theirs: LinkHello) {
    /** Lowest bit first. */
    val features: List<LinkFeature> = linkFeatures.filter { mine.offers(it) && theirs.offers(it) }

    /** This end's `Open`, or `null` with no feature on, when there is none. */
    fun open(end: OwnEnd): ByteArray? =
        if (features.isEmpty()) null else features.fold(byteArrayOf(OPEN)) { frame, feature -> frame + feature.settings.write(end) }

    /**
     * Read the far end's `Open`: each feature's own bytes.
     *
     * The agreed set gives the exact length, so nothing in the frame says how long it is.
     *
     * @throws LinkOpenFormatException for any other frame.
     */
    fun read(open: ByteArray): Map<LinkFeature, ByteArray> {
        if (open.firstOrNull() != OPEN) {
            throw LinkOpenFormatException("the first frame after the Hello starts with ${open.copyOf(minOf(open.size, 1)).toHexString()}, not Open's 11")
        }
        val length = TAG_BYTES + features.sumOf { it.settings.bytes }
        if (open.size != length) throw LinkOpenFormatException("an Open of ${open.size} bytes, where $features takes $length")
        var from = TAG_BYTES
        return features.associateWith { feature ->
            open.copyOfRange(from, from + feature.settings.bytes).also { section ->
                from += section.size
                check(feature, section)
            }
        }
    }

    private fun check(feature: LinkFeature, section: ByteArray) {
        try {
            feature.settings.read(section)
        } catch (wrong: IllegalArgumentException) {
            throw LinkOpenFormatException("bad settings for $feature: ${wrong.message}", wrong)
        }
    }

    companion object {
        /** The tag of `Open`: "I have let you in, and I read this link." */
        const val OPEN: Byte = 0x11
        private const val TAG_BYTES = 1
    }
}

/** The far end's `Open` is not one, or does not fit the features that are on. It costs the link. */
internal class LinkOpenFormatException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)
