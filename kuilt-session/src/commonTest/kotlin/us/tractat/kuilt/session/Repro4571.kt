@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.test.FaultySeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.Swatch
import kotlin.time.Instant


class LinkSeam(val f: FaultySeam, val me: PeerId, scope: kotlinx.coroutines.CoroutineScope, val now: () -> String) : Seam by f {
    val up = MutableStateFlow(true)
    override val peers: StateFlow<Set<PeerId>> = combine(f.peers, up) { p, u -> if (u) p else setOf(me) }.stateIn(scope, SharingStarted.Eagerly, f.peers.value)
    override val state: StateFlow<SeamState> = combine(f.state, up) { s, u -> if (u) s else SeamState.Weaving }.stateIn(scope, SharingStarted.Eagerly, f.state.value)
    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (payload.size > 60) println("T+${now()} joiner sendTo $peer ${payload.size} bytes")
        f.sendTo(peer, payload)
    }
}

class Repro4571 {
    private val fastConfig = HeartbeatConfig()
    private val nameOf: (Rendezvous) -> String = { rv -> when (rv) { is Rendezvous.New -> rv.pattern.sessionName; is Rendezvous.Existing -> rv.tag.sessionName } }
    private class TimeoutHarness(val joinerRoom: SeamRoom, val seam: LinkSeam, val faulty: FaultySeam, val reweaveCount: () -> Int)
    private suspend fun TestScope.timeoutHarness(
        clock: () -> Instant,
    ): TimeoutHarness {
        val dispatcher = coroutineContext[ContinuationInterceptor]!!
        val source = InMemoryConnectionSource()
        val serverLoom = MuxServerLoom(
            source = source,
            scope = backgroundScope,
            selfId = PeerId("server"),
            authorizer = RoomAuthorizer.AllowAll,
            dispatcher = dispatcher,
            random = Random(13L),
        )
        val hostSeam = serverLoom.host(Pattern("table-7"))
        SeamRoom(
            seam = hostSeam,
            role = SessionRole.Host,
            memberName = "table-7",
            scope = backgroundScope,
            clock = clock,
            device = RoomDevice.of(fakeKeyStore(0), actAs = ActAs.Device),
            heartbeatConfig = fastConfig,
            roomId = RoomId("room-1"),
            admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
        ).also { it.start() }

        val clientId = PeerId("client")
        var seed = 1
        val base = object : Loom {
            override suspend fun weave(rendezvous: Rendezvous): Seam {
                val (serverConn, clientConn) = connectionPair()
                source.offer(serverConn)
                return hubMesh(clientId, listOf(clientConn), dispatcher, Random((seed++).toLong()))
            }
        }
        val muxClient = MuxClientLoom(base, Rendezvous.New(Pattern("base")), backgroundScope, nameOf)
        val tag = InMemoryTag("table-7")
        // Wrap the joiner's live seam so heartbeats can be dropped WITHOUT tearing it: state stays
        // Woven and peers intact, so the detector fires Timeout (silence), not TransportClosed.
        val faulty = FaultySeam(muxClient.join(tag), backgroundScope)
        val joinerSeam = LinkSeam(faulty, faulty.selfId, backgroundScope) { "%.2f".let { _ -> (testScheduler.currentTime / 1000.0).toString() } }
        var reweaveCount = 0
        val joinerRoom = SeamRoom(
            seam = joinerSeam,
            role = SessionRole.Joiner,
            memberName = "client",
            scope = backgroundScope,
            clock = clock,
            device = RoomDevice.of(fakeKeyStore(1), actAs = ActAs.Device),
            heartbeatConfig = fastConfig,
            roomId = null,
            reweave = { reweaveCount++; joinerSeam },
        ).also { it.start() }

        return TimeoutHarness(joinerRoom, joinerSeam, faulty, reweaveCount = { reweaveCount })
    }


    /** Offsets from the window opening at 2:58:59.12, off the phone's log. Frames cross only from +48.6 s. */
    @Test
    fun replay() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val base = testScheduler
        val clock: () -> Instant = { Instant.fromEpochMilliseconds(base.currentTime) }
        val h = timeoutHarness(clock)
        h.joinerRoom.roster.first { it.isNotEmpty() }
        advanceTimeBy(1000); testScheduler.runCurrent()
        val t0 = testScheduler.currentTime
        println("OPEN at $t0")
        backgroundScope.launch { h.joinerRoom.events.collect { println("T+${(testScheduler.currentTime - t0) / 1000.0} EVENT $it") } }
        testScheduler.runCurrent()
        h.faulty.partition()
        h.seam.up.value = false
        suspend fun at(ms: Long, f: suspend () -> Unit) { advanceTimeBy(t0 + ms - testScheduler.currentTime); testScheduler.runCurrent(); f(); testScheduler.runCurrent() }
        for ((ms, up) in listOf(26249L to true, 31206L to false, 31658L to true, 36305L to false, 36467L to true, 41386L to false, 41535L to true, 46461L to false, 46536L to true)) at(ms) { h.seam.up.value = up }
        at(48600) { h.faulty.heal(); println("HEALED") }
        at(59500) {}
        at(75000) {}
        println("reweaves=${h.reweaveCount()} flights=${h.joinerRoom.resumeFlightsStarted()} reconnecting=${h.joinerRoom.hasReconnectInFlight()} t0=$t0")
    }
}
