package us.tractat.kuilt.core.internal

import us.tractat.kuilt.core.FabricAvailability

/**
 * What a seam or loom over several others can say: usable if any is, unknown if any is unknown, and unavailable,
 * for the reason [none], only when every one is.
 */
internal fun Collection<FabricAvailability>.best(unknown: String, none: String): FabricAvailability = when {
    any { it is FabricAvailability.Available } -> FabricAvailability.Available
    any { it is FabricAvailability.Unknown } -> FabricAvailability.Unknown(unknown)
    else -> FabricAvailability.Unavailable(none)
}
