@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.test.testCapabilityFlow
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.ProtocolVersion
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.runConcurrencyStress
import us.tractat.kuilt.session.partition.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Exercises the real Proof/Goodbye handlers on two threads, without production hooks or sleeps.
 * Each round awaits the departure, after which no admission can land, before comparing levels; a disagreement is persistent, not a
 * read across an unfinished transition. This JVM stress probe samples interleavings rather than
 * forcing one, and does not establish a failure rate on Native or Wasm.
 *
 * A `*ConcurrencyTest`, so it is excluded from the normal `jvmTest` and runs only under
 * `-Pconcurrency.stress.tests=true` in the non-blocking `concurrency-probes` CI job (see
 * `kuilt-session/build.gradle.kts`). [runConcurrencyStress] caps it and names the stalled stage.
 */
class AdmissionRosterConcurrencyTest {
    @Test
    fun readmissionRacingGoodbyeKeepsAdmissionAndRosterTogether() =
        // The harness cap is a wedge backstop, not the assertion that detects roster divergence.
        runConcurrencyStress { stage ->
            Executors.newFixedThreadPool(2).asCoroutineDispatcher().use { dispatcher ->
                val scope = RealThreadTestScope(dispatcher)
                val host = PeerId("host")
                val peer = PeerId("peer")
                // At most one Proof/Goodbye pair is queued before awaiting the departure.
                val inbound = Channel<Swatch>(capacity = 2)
                val challenges = Channel<AdmitMessage.Challenge>(capacity = 1)
                val departures = Channel<Unit>(capacity = 1)
                val seam = object : Seam {
                    override val capability: StateFlow<TransportCapability> = testCapabilityFlow()
                    override val selfId = host
                    // No heartbeat edge: the test drives admission, not transport liveness.
                    override val peers = MutableStateFlow(Roster(host))
                    override val state = MutableStateFlow<SeamState>(SeamState.Woven)
                    override val incoming = inbound.receiveAsFlow()
                    override suspend fun broadcast(payload: ByteArray) = Unit
                    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                        // Since v4 a Hello is answered with a challenge, and only a proof admits (#3211).
                        val message = AdmitMessage.decode(payload)
                        if (message is AdmitMessage.Challenge) challenges.send(message)
                    }
                    override suspend fun close(reason: CloseReason) = Unit

                    override fun arrivedFrom(peer: PeerId): Long? = null
                    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
                }
                val room = SeamRoom(
                    seam = seam,
                    role = SessionRole.Host,
                    roomId = RoomId("test-room"),
                    memberName = "host",
                    scope = scope,
                    clock = { Instant.fromEpochMilliseconds(0) },
                    device = RoomDevice.of(fakeKeyStore(0), actAs = ActAs.Device),
                    heartbeatConfig = HeartbeatConfig(),
                    admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
                )
                val events = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    room.events.collect { if (it is MembershipEvent.Left) departures.send(Unit) }
                }
                val hello = Swatch(
                    AdmitMessage.encode(currentHello(displayName = "peer", sessionId = "peer")), sender = peer,
                )
                // Every round's Hello has the same nonce, so one Goodbye answers to all of them.
                var goodbye: Swatch? = null
                suspend fun proof(): Swatch {
                    val challenge = challenges.receive()
                    if (goodbye == null) goodbye = Swatch(AdmitMessage.encode(handGoodbye(challenge)), sender = peer)
                    return Swatch(AdmitMessage.encode(handProof(challenge, host)), sender = peer)
                }
                var rosterDisagreements = 0
                var channelDisagreements = 0
                var completed = 0
                try {
                    room.start()
                    repeat(20_000) { round ->
                        val snapshot = {
                            "admitted=${room.isAdmitted(peer)} roster=${room.roster.value.map { it.id }} " +
                                "rosterPeers=${room.rosterPeers.value}"
                        }
                        // Establish the departure's precondition, even when the preceding round removed it.
                        inbound.send(hello)
                        inbound.send(proof())
                        stage.at("round $round: precondition admission", snapshot)
                        room.roster.first { roster -> roster.any { it.id == peer } }
                        assertTrue(room.isAdmitted(peer), "precondition: Goodbye has an admitted peer")
                        // The proof launches an admission child; Goodbye runs on the inbound collector.
                        // The Goodbye always removes the member the precondition admitted, so exactly
                        // one Left follows. After it nothing can change: a re-admission that had not
                        // retired its challenge by then finds it dropped, and one that had was removed
                        // by this Goodbye. So the departure receipt precedes inspection, and reads
                        // cannot straddle an unfinished mutation.
                        inbound.send(hello)
                        inbound.send(proof())
                        inbound.send(checkNotNull(goodbye) { "signed with the first proof" })
                        stage.at("round $round: racing departure", snapshot)
                        departures.receive()
                        val admitted = room.isAdmitted(peer)
                        if (admitted != room.roster.value.any { it.id == peer }) rosterDisagreements++
                        if (admitted != (peer in room.rosterPeers.value)) channelDisagreements++
                        completed++
                    }
                    println("admission-roster: completed=$completed roster=$rosterDisagreements channels=$channelDisagreements")
                    assertAll(
                        { assertEquals(20_000, completed, "every race round ran") },
                        { assertEquals(0, rosterDisagreements, "admission and roster disagree after both handlers completed") },
                        { assertEquals(0, channelDisagreements, "admission and channel peers disagree after both handlers completed") },
                        { scope.assertNoneEscaped() },
                    )
                } finally {
                    events.cancel()
                    room.leave()
                    scope.cancel()
                }
            }
        }
}
