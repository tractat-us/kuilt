package us.tractat.spike.nearby

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam

/** kuilt 0.7 has no `arrivedFrom`. The checks that use this run on the new build only. */
@Suppress("UnusedReceiverParameter", "UNUSED_PARAMETER")
internal fun Seam.lastArrival(peer: PeerId): Long? = null
