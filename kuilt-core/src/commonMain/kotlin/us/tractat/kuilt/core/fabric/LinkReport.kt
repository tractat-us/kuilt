package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId

/**
 * How one link of a [Mesh] is doing, as [Mesh.links] found it.
 *
 * @property peer who is at the far end.
 * @property isLive whether this is the link that frames for [peer] go on. If not, another has replaced it, and it is read until the far end is
 *   through with it.
 * @property framesOut how many of the app's frames this link was given to send. The last one may still be under way.
 * @property framesIn how many of the app's frames have come on it, whole. The app may still have to read some of them.
 * @property path whether the network path under it is there. [FabricAvailability.Unknown] says why, where the transport does not watch it.
 */
public class LinkReport internal constructor(
    public val peer: PeerId,
    public val isLive: Boolean,
    public val framesOut: Long,
    public val framesIn: Long,
    public val path: FabricAvailability,
) {
    @OptIn(CoreInternalApi::class) // The far end chose its id, so a log line takes no more than [forLog] of it.
    override fun toString(): String =
        "LinkReport(${peer.forLog()}, ${if (isLive) "live" else "replaced"}, framesOut=$framesOut, framesIn=$framesIn, path=$path)"
}
