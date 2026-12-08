@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: #4252 probe measures the start()/awaitRoom() subscription race under the consumer's real multi-threaded dispatch, which a test dispatcher serialises away
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.platform
import java.nio.file.Files
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * #4252 measurement, not a gate: the consumer's call shape (each side waits for two peers, the host
 * calls start() inline, the member calls awaitRoom() inside a dispatched async) under real threads.
 * Counts trials whose round 1 commits within 2 s; a dropped round-1 Freeze waits out the 10 s
 * freezeTimeout instead.
 */
class FirstFreezeRaceProbeTest {
    @Test
    fun `consumer call shape under real dispatch, fake key store`() =
        measure("fake") { trial, side -> fakeKeyStore(2 * trial + side) }

    /** The consumer's store: the platform file store, one directory per device, reused across attempts. */
    @Test
    fun `consumer call shape under real dispatch, platform file key store`() {
        val root = Files.createTempDirectory("w4252-keys")
        val stores = listOf(DeviceKeyStore.platform("host", root), DeviceKeyStore.platform("member", root))
        measure("platform") { _, side -> stores[side] }
    }

    private fun measure(arm: String, store: (trial: Int, side: Int) -> DeviceKeyStore) = runBlocking {
        val trials = 20
        var committed = 0
        repeat(trials) { trial ->
            val loom = InMemoryLoom()
            val hostScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val memberScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val hostFactory = SeamRoomFactory(
                loom, hostScope, clock = { Instant.fromEpochMilliseconds(0L) },
                deviceKeyStore = store(trial, 0), actAs = { ActAs.Device }, deviceId = { "host-device" },
            )
            val memberFactory = SeamRoomFactory(
                loom, memberScope, clock = { Instant.fromEpochMilliseconds(0L) },
                deviceKeyStore = store(trial, 1), actAs = { ActAs.Device }, deviceId = { "member-device" },
            )
            val hostLobby = hostFactory.electLobby(Pattern("g$trial"), priority = 0)
            val memberLobby = memberFactory.joinLobbyForProbe(loom, InMemoryTag("g$trial"), memberScope)
            check(hostLobby.host.first { hostLobby.peers.value.size == 2 } == hostLobby.selfId) { "rig: host lobby is elected" }
            val hostSide = hostScope.async {
                hostLobby.peers.first { it.size >= 2 }
                withTimeoutOrNull(2.seconds) {
                    hostLobby.start("Host", HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
                }
            }
            val memberSide = memberScope.async {
                memberLobby.peers.first { it.size >= 2 }
                val join = async { memberLobby.awaitRoom("Member") }
                withTimeoutOrNull(2.seconds) { join.await() }.also { join.cancel() }
            }
            val hostRoom = hostSide.await()
            val memberOutcome = memberSide.await()
            if (hostRoom != null && memberOutcome != null) committed++
            println("w4252 arm=$arm trial=$trial round1Committed=${hostRoom != null && memberOutcome != null}")
            hostScope.cancel(); memberScope.cancel()
        }
        println("w4252 RESULT arm=$arm committed=$committed/$trials")
    }

    private suspend fun SeamRoomFactory.joinLobbyForProbe(loom: InMemoryLoom, tag: InMemoryTag, scope: CoroutineScope): ElectionLobby {
        val seam = loom.weave(Rendezvous.Existing(tag))
        return SeamElectionLobby(
            seam = seam, factory = this, scope = scope, clock = { Instant.fromEpochMilliseconds(0L) },
            roomKey = null, actAs = ActAs.Device, priority = 0,
        )
    }
}
