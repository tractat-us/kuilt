@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.election

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: #4252 probe measures the start()/awaitRoom() subscription race under the consumer's real multi-threaded dispatch, which a test dispatcher serialises away
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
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
 * Counts trials in which the member acks the round-1 Freeze (read off a tap on its seam); a dropped round-1 Freeze waits out the 10 s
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
            val log = java.util.Collections.synchronizedList(mutableListOf<Seen>())
            val t0 = System.nanoTime()
            val memberLobby = memberFactory.joinLobbyForProbe(loom, InMemoryTag("g$trial"), memberScope) { seam ->
                TappedSeam(seam, { (System.nanoTime() - t0) / 1_000_000 }, log)
            }
            check(hostLobby.host.first { hostLobby.peers.value.size == 2 } == hostLobby.selfId) { "rig: host lobby is elected" }
            val hostSide = hostScope.async {
                hostLobby.peers.first { it.size >= 2 }
                try {
                    withTimeoutOrNull(2.seconds) {
                        hostLobby.start("Host", HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
                    }
                } catch (e: IllegalArgumentException) {
                    currentCoroutineContext().ensureActive()
                    null // adoption refuses the fake persona cache over a P-256 device; the round already resolved
                }
            }
            val memberSide = memberScope.async {
                memberLobby.peers.first { it.size >= 2 }
                val join = async { memberLobby.awaitRoom("Member") }
                withTimeoutOrNull(2.seconds) { join.await() }.also { join.cancel() }
            }
            hostSide.await()
            memberSide.await()
            val frames = synchronized(log) { log.toList() }
            val ackedRoundOne = frames.any { it.direction == "out" && (it.message as? LobbyMessage.FreezeAck)?.epoch == 1L }
            if (ackedRoundOne) committed++
            println("w4252 arm=$arm trial=$trial ackedRoundOne=$ackedRoundOne frames=${frames.joinToString { "${it.atMs}ms ${it.direction} ${it.message::class.simpleName}#${(it.message as? LobbyMessage.Freeze)?.epoch ?: (it.message as? LobbyMessage.FreezeAck)?.epoch ?: ""}" }}")
            hostScope.cancel(); memberScope.cancel()
        }
        println("w4252 RESULT arm=$arm committed=$committed/$trials")
    }

    private suspend fun SeamRoomFactory.joinLobbyForProbe(
        loom: InMemoryLoom,
        tag: InMemoryTag,
        scope: CoroutineScope,
        wrap: (Seam) -> Seam,
    ): ElectionLobby {
        val seam = wrap(loom.weave(Rendezvous.Existing(tag)))
        return SeamElectionLobby(
            seam = seam, factory = this, scope = scope, clock = { Instant.fromEpochMilliseconds(0L) },
            roomKey = null, actAs = ActAs.Device, priority = 0,
        )
    }
}
