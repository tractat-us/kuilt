package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * A [SeamRoom] on a seam nothing has read yet, for a test that builds its room directly: it makes the
 * room's [SeamReader], as [SeamRoomFactory] does.
 */
internal fun SeamRoom(
    seam: Seam,
    role: SessionRole,
    admission: HostAdmission? = null,
    memberName: String? = null,
    deviceId: String? = null,
    scope: CoroutineScope,
    clock: () -> Instant,
    device: RoomDevice,
    heartbeatConfig: HeartbeatConfig,
    admitTimeout: Duration = SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT,
    roomId: RoomId? = null,
    roomKey: String? = null,
    memberInboxCapacity: Int = SeamRoomFactory.DEFAULT_MEMBER_INBOX_CAPACITY,
    reweave: (suspend () -> Seam)? = null,
    reconnectControllerFactory: JoinerReconnectControllerFactory? = null,
    entropy: RoomEntropy = RoomEntropy.Secure,
): SeamRoom {
    val reader = SeamReader(seam, scope)
    return SeamRoom(
        reader = reader,
        role = role,
        admission = admission,
        memberName = memberName,
        deviceId = deviceId,
        scope = scope,
        clock = clock,
        device = device,
        heartbeatConfig = heartbeatConfig,
        admitTimeout = admitTimeout,
        roomId = roomId,
        roomKey = roomKey,
        memberInboxCapacity = memberInboxCapacity,
        reweave = reweave?.let { weave -> suspend { reader.seam.viewOf(weave()) } },
        reconnectControllerFactory = reconnectControllerFactory,
        entropy = entropy,
    )
}
