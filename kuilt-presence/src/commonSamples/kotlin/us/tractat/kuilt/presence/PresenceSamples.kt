package us.tractat.kuilt.presence

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.identity.DeviceKey
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.TimeSource

/**
 * List the people in a chess lobby, and be listed as [nickname]. In an app, pass `Clock.System` and
 * `TimeSource.Monotonic`. [show] gets the nicknames each time the list changes.
 */
public suspend fun sampleLeasedPresence(
    mux: NamedMux,
    key: DeviceKey,
    nickname: String,
    scope: CoroutineScope,
    random: Random,
    wallClock: Clock,
    timeSource: TimeSource,
    show: (List<String>) -> Unit,
) {
    val presence = LeasedPresence.open(
        channel = mux.channel("presence"),
        key = key,
        board = "chess/lobby",
        scope = scope,
        random = random,
        wallClock = wallClock,
        timeSource = timeSource,
    )
    presence.publish(nickname.encodeToByteArray())
    try {
        presence.live.collect { devices -> show(devices.values.map { it.value.decodeToString() }.sorted()) }
    } finally {
        presence.close()
    }
}

/** The player taps Leave: say goodbye, so the row goes at once, then stop. */
public suspend fun sampleLeavingPresence(presence: LeasedPresence) {
    try {
        presence.leave()
    } finally {
        // `leave` throws if the link is already gone. Close either way.
        presence.close()
    }
}
