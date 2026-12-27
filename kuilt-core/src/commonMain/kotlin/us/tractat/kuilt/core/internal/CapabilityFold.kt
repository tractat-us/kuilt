package us.tractat.kuilt.core.internal

import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.fabric.Claim

/**
 * What a seam or loom over several others can say: usable if any is, unknown if any is unknown, and unavailable,
 * for the reason [none], only when every one is.
 */
internal fun Collection<FabricAvailability>.best(unknown: String, none: String): FabricAvailability = when {
    any { it is FabricAvailability.Available } -> FabricAvailability.Available
    any { it is FabricAvailability.Unknown } -> FabricAvailability.Unknown(unknown)
    else -> FabricAvailability.Unavailable(none)
}

/** The least that several links or seams claim: the first no there is. With none to ask it is a no, for the reason [none]. */
internal fun Collection<Claim>.least(none: String): Claim =
    if (isEmpty()) Claim.No(none) else firstOrNull { it is Claim.No } ?: Claim.Yes

/** Why a composite with no ply to ask claims nothing. */
internal const val NO_PLY: String = "no ply is up"
