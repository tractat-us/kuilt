package us.tractat.spike.nearby

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam

/** When the last bytes of [peer] came, or `null` if none have. `src/old` has the answer of a kuilt that does not say. */
internal fun Seam.lastArrival(peer: PeerId): Long? = arrivedFrom(peer)
