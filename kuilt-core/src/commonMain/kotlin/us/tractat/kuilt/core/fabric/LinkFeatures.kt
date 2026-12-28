package us.tractat.kuilt.core.fabric

/** Whether a fabric has a [LinkFeature], and by what means. It is what this end offers, and not what a far end took. */
public sealed interface FeatureSupport {
    /** Its transport has it, whatever program is at the far end. */
    public data object Native : FeatureSupport

    /** kuilt's shared link layer supplies it on every link whose far end offers it too. */
    public data object Shared : FeatureSupport

    /** It does not, because of [why]. */
    public data class None(public val why: String) : FeatureSupport {
        init {
            requireReason(why)
        }
    }
}

/**
 * What a fabric says about every [LinkFeature]: [us.tractat.kuilt.core.TransportCapability.features].
 *
 * It always has an answer for each. A fabric that writes [none] once goes on being right when kuilt gains a feature.
 *
 * @property support the answer for each feature there is.
 */
public class LinkFeatures private constructor(public val support: Map<LinkFeature, FeatureSupport>) {
    public operator fun get(feature: LinkFeature): FeatureSupport = support.getValue(feature)

    override fun equals(other: Any?): Boolean = other is LinkFeatures && support == other.support
    override fun hashCode(): Int = support.hashCode()
    override fun toString(): String = support.toString()

    public companion object {
        /** [support] is asked about each feature there is. */
        public fun of(support: (LinkFeature) -> FeatureSupport): LinkFeatures = LinkFeatures(linkFeatures.associateWith(support))

        /** No feature, because of [why]. For a fabric that opens its links without kuilt's shared layer. */
        public fun none(why: String): LinkFeatures = of { FeatureSupport.None(why) }
    }
}
