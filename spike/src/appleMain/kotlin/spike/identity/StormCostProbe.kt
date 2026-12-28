@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlin.experimental.ExperimentalNativeApi::class,
    IdentityInternalApi::class,
)

package spike.identity

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.Foundation.NSProcessInfo
import platform.Foundation.isLowPowerModeEnabled
import platform.Foundation.thermalState
import platform.posix.CLOCK_UPTIME_RAW
import platform.posix.clock_gettime_nsec_np
import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.HostMemberNotice
import us.tractat.kuilt.identity.HostRosterEntryV2
import us.tractat.kuilt.identity.HostRun
import us.tractat.kuilt.identity.HostWelcomeV3
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.LiveAdmission
import us.tractat.kuilt.identity.VersionRange
import us.tractat.kuilt.identity.platform
import kotlin.time.Duration.Companion.milliseconds

/**
 * How long a phone takes to sign a pause storm (#4530): what a host may sign when its own link drops and
 * comes back with N members in the room.
 *
 * That is N pauses while the link is out, then N unpauses and the three signatures of each restored seat
 * (challenge, roster entry, welcome). The two halves are timed apart as well as together, because the
 * outage falls between them and only the second is waited for by the people coming back.
 *
 * It signs with the key an app would use, `DeviceKeyStore.platform(appId)`, one signature after another.
 * That is the slowest a host can go: its lanes may also sign side by side. Each storm starts after a
 * second of idling, so the core is not already at full speed. It erases the key it made before it ends.
 */
public class StormCostProbe {
    public fun start(onLine: (String) -> Unit) {
        CoroutineScope(Dispatchers.Default).launch {
            try {
                run(onLine)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                onLine("FAILED ${e::class.simpleName}: ${e.message}")
            }
            onLine("===PROBE-END===")
        }
    }

    private suspend fun run(onLine: (String) -> Unit) {
        val info = NSProcessInfo.processInfo
        onLine("os=${info.operatingSystemVersionString} debugBinary=${Platform.isDebugBinary}")
        onLine("thermal=${info.thermalState()} lowPower=${info.isLowPowerModeEnabled()} (before)")
        val store = DeviceKeyStore.platform("storm-cost-probe")
        try {
            val room = Room(store.deviceKey(), List(LARGE) { DeviceKey.generate() })
            onLine("key=${room.host::class.simpleName}")
            measure(room, onLine)
        } finally {
            store.forget()
            onLine("key erased")
        }
        onLine("thermal=${info.thermalState()} (after)")
    }

    private suspend fun measure(room: Room, onLine: (String) -> Unit) {
        val made = room.pause(0)
        check(made.isSignedByHost(KeyScheme.P256)) { "a good notice did not verify" }
        onLine(timed("first pause, cold ", 1, idleMs = 0) { room.pause(0) })
        onLine(timed("one pause         ", SINGLES, idleMs = 50) { room.pause(it % LARGE) })
        onLine(timed("one challenge     ", SINGLES, idleMs = 50) { room.challenge(it % LARGE) })
        onLine(timed("one roster entry  ", SINGLES, idleMs = 50) { room.entry(it % LARGE) })
        onLine(timed("one welcome, of 32", SINGLES, idleMs = 50) { room.welcome(it % LARGE, LARGE) })
        for (size in listOf(SMALL, LARGE)) {
            onLine(timed("room of $size: pauses  (${size})", STORMS, idleMs = 1_000) { room.pauses(size) })
            onLine(timed("room of $size: returns (${4 * size})", STORMS, idleMs = 1_000) { room.returns(size) })
            onLine(
                timed("room of $size: storm   (${5 * size})", STORMS, idleMs = 1_000) {
                    room.pauses(size)
                    room.returns(size)
                },
            )
        }
    }

    /** A host's room, and everything it signs in a storm. */
    private class Room(val host: DeviceKey, private val members: List<DeviceKey>) {
        private val run = HostRun(ByteArray(16) { it.toByte() })
        private val nonce = ByteArray(Challenge.NONCE_SIZE) { it.toByte() }

        private fun admission(member: Int) = AdmissionId(run, member + 1L)
        private fun peer(member: Int) = "5f0c1c1e-4a55-4a0e-9a53-0000000000${10 + member}"

        suspend fun pauses(size: Int) = repeat(size) { pause(it) }

        suspend fun returns(size: Int) = repeat(size) {
            challenge(it)
            entry(it)
            welcome(it, size)
            notice(it, 2, HostMemberNotice.News.Unpaused)
        }

        suspend fun pause(member: Int) = notice(member, 1, HostMemberNotice.News.Paused(1_798_000_000_000))

        private suspend fun notice(member: Int, number: Int, news: HostMemberNotice.News) =
            HostMemberNotice.sign(host, ROOM, admission(member), peer(member), number, news)

        suspend fun challenge(member: Int) =
            Challenge.signV3(host, null, ROOM, null, VersionRange(1, 1), VersionRange(1, 1), "host-peer", peer(member), nonce, nonce)

        suspend fun entry(member: Int) = HostRosterEntryV2.sign(
            host = host, roomId = ROOM, peerId = peer(member), memberKey = members[member].id, memberPersona = null,
            displayName = "Player $member", sessionId = "session-$member", deviceId = null, returning = true,
            previousPeerId = peer(member), admission = admission(member), actingFor = null,
        )

        suspend fun welcome(member: Int, size: Int) = HostWelcomeV3.sign(
            host = host, roomId = ROOM, joinerKey = members[member].id, hostPersona = null, joinerPersona = null,
            joinerNonce = nonce, hostNonce = nonce, admission = admission(member), returnKind = 1,
            previousPeerId = peer(member), grant = null, admitted = size.toLong(),
            live = List(size) { LiveAdmission(it + 1L, 1) }.filter { it.number != member + 1L },
            hostDisplayName = "Host", hostSessionId = "host-session",
        )
    }

    private suspend fun timed(name: String, count: Int, idleMs: Int, operation: suspend (Int) -> Unit): String {
        val micros = LongArray(count) {
            delay(idleMs.milliseconds)
            val from = clock_gettime_nsec_np(CLOCK_UPTIME_RAW.toUInt())
            operation(it)
            ((clock_gettime_nsec_np(CLOCK_UPTIME_RAW.toUInt()) - from) / 1000u).toLong()
        }
        val sorted = micros.sorted()
        fun at(percent: Int) = sorted[(sorted.size * percent + 99) / 100 - 1]
        return "$name n=$count wallUs[p50=${at(50)} p95=${at(95)} max=${sorted.last()} mean=${micros.average().toLong()}]"
    }

    private companion object {
        const val ROOM = "storm-cost-room"
        const val SMALL = 8
        const val LARGE = 32
        const val SINGLES = 100
        const val STORMS = 10
    }
}
