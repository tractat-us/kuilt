package us.tractat.kuilt.nw

import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.LoomRoomHost
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomHost
import us.tractat.kuilt.session.admit.HostAdmission

/**
 * Network.framework room host — the lobby surface for the peer-to-peer fabric.
 *
 * Wraps a [Loom] (typically an [NwLoom]) and a [Pattern], opens a host session,
 * and exposes it as a single [Room]. It replaced the Multipeer room host, which
 * went with `:kuilt-multipeer` (#4187): an app moving off Multipeer swaps its types
 * for the `Nw` ones mechanically — `NwLoom` for the peer-link factory (its
 * [NwLoom.visiblePeers] stands in for the Multipeer factory's discovery roster) and
 * this class for the room host — with no change to the room-driving code.
 *
 * Single-room lifecycle: one [NwRoomHost] hosts one session. The session
 * lifecycle (host once → [start]'s `onRoom` → suspend → leave on cancel) is the
 * transport-agnostic [LoomRoomHost] behaviour, which this delegates to; a second
 * [start] on the same host throws.
 *
 * Frame routing, per-peer addressing, and membership tracking are owned by
 * [Room] — this class adds no transport-specific demux. It is pure-commonMain
 * Kotlin over [Loom]/[Room] with no native-code path; the Network.framework
 * binding lives entirely behind [NwLoom]'s [NwApi].
 *
 * [deviceKeyStore] holds this device's key, [actAs] says who the room speaks as, and [admission] decides
 * who the room lets in; see [LoomRoomHost].
 *
 * **[sessionConfig] must carry the session's code in [Pattern.roomKey]**, the same code the loom was
 * built with (`appleNwLoom(serviceType, roomKey)`). A joiner's [NwTag] names that code as the room it
 * wants, and a host that declares no room cannot vouch for it: it signs no target into its challenge,
 * so the joiner refuses it and times out (#4086). The constructor refuses a `null` room key rather
 * than let every such join fail 30 seconds later.
 *
 * @throws IllegalArgumentException when [sessionConfig] has no [Pattern.roomKey].
 */
public class NwRoomHost(
    loom: Loom,
    sessionConfig: Pattern,
    deviceKeyStore: DeviceKeyStore,
    actAs: suspend () -> ActAs,
    admission: HostAdmission,
) : RoomHost by LoomRoomHost(loom, sessionConfig.withRoomKeyRequired(), deviceKeyStore, actAs, admission)

/** [this], once it is known to carry a room key; see [NwRoomHost]. */
private fun Pattern.withRoomKeyRequired(): Pattern = apply {
    requireNotNull(roomKey) {
        "NwRoomHost requires a non-null Pattern.roomKey: set it to the code the loom was built with. A joiner's " +
            "NwTag names that code as its room, and a host that declares none signs no target, so the joiner refuses it."
    }
}
