@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlinx.serialization.ExperimentalSerializationApi::class,
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuiltMessage
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals


/**
 * Integration: a [GCounter] [Quilter] over [Room.channel] converges across
 * **three** members (1 host + 2 joiners), in two shapes:
 *
 * 1. **Simultaneous join**: All three replicators are registered before any deltas
 *    are applied. On admit, [Quilter] fires [QuiltMessage.FullState] to each
 *    new peer; subsequent deltas reach every peer directly.
 *
 * 2. **Late joiner**: Phase 1 converges two peers, and joiner2 arrives only after that.
 *    All three peers then converge to the accumulated total.
 *
 * Both assert **convergence only**, not which message healed the late joiner. In particular
 * the second does not reach the [QuiltMessage.Resend] → [QuiltMessage.FullState] fallback a
 * sender takes when the requested deltas are gone: with that fallback disabled in [Quilter]
 * both tests stay green (measured on JVM). Read from the code rather than measured, the likely
 * reason is that each existing replica ships joiner2 a whole state the moment it first appears
 * among its peers, before any gap can open. The fallback is pinned at unit level, by
 * `QuilterVectorDigestTest.aResendForAGcdRangeShipsOneWholeStateAndArmsNoRetry` and
 * `QuilterCustomReplicaIdTest.resendFallbackReachesRequesterWhenReplicaIdDiffersFromPeerId`.
 *
 * Both run the end-to-end [Room.channel] + [Quilter] stack over [InMemoryLoom] with
 * virtual-time scheduling via [UnconfinedTestDispatcher].
 */
class ThreePeerLateJoinerConvergenceTest {

    private val replicatorConfig = QuilterConfig(expectVirtualTime = true)
    private val messageSer = QuiltMessage.serializer(GCounter.serializer())

    private fun gcounterReplicator(room: Room, scope: CoroutineScope, clock: MonotonicMillis, random: Random): Quilter<GCounter> =
        Quilter(
            replica = ReplicaId(room.selfId.value),
            seam = room.channel("crdt-test"),
            initial = GCounter.ZERO,
            messageSerializer = messageSer,
            scope = scope,
            config = replicatorConfig,
            clock = clock,
            random = random,
        )

    /**
     * Three simultaneous peers converge GCounter to sum of all increments.
     *
     * All three rooms and replicators are set up before any deltas are applied.
     * Exercises the 3-peer delta propagation path end-to-end over `Room.channel`:
     * each admit fires [QuiltMessage.FullState] to the new peer; subsequent deltas
     * propagate to all three.
     */
    @Test
    fun `three simultaneous peers converge GCounter to sum of all increments`() =
        runTest(UnconfinedTestDispatcher()) {
            val loom = InMemoryLoom()
            val testClock: () -> kotlin.time.Instant = { kotlin.time.Instant.fromEpochMilliseconds(0L) }

            val hostRoom = SeamRoomFactory(loom, backgroundScope, testClock, fakeKeyStore(0), actAs = { ActAs.Device }, deviceId = { "device-0" }).host(Pattern("Host"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))
            val joiner1Room = SeamRoomFactory(loom, backgroundScope, testClock, fakeKeyStore(1), actAs = { ActAs.Device }, deviceId = { "device-1" }).join(InMemoryTag("Joiner1"))
            val joiner2Room = SeamRoomFactory(loom, backgroundScope, testClock, fakeKeyStore(2), actAs = { ActAs.Device }, deviceId = { "device-2" }).join(InMemoryTag("Joiner2"))

            hostRoom.roster.first { it.size == 2 }
            joiner1Room.roster.first { it.isNotEmpty() }
            joiner2Room.roster.first { it.isNotEmpty() }

            val virtualTime = MonotonicMillis { testScheduler.currentTime }
            val repHost = gcounterReplicator(hostRoom, backgroundScope, virtualTime, Random(1))
            val repJoiner1 = gcounterReplicator(joiner1Room, backgroundScope, virtualTime, Random(2))
            val repJoiner2 = gcounterReplicator(joiner2Room, backgroundScope, virtualTime, Random(3))

            repHost.apply(repHost.state.value.inc(repHost.replica, 2L))
            repJoiner1.apply(repJoiner1.state.value.inc(repJoiner1.replica, 3L))
            repJoiner2.apply(repJoiner2.state.value.inc(repJoiner2.replica, 7L))

            testScheduler.advanceUntilIdle()

            val expected = 12L
            assertAll(
                { assertEquals(expected, repHost.state.value.value, "host must converge to $expected") },
                { assertEquals(expected, repJoiner1.state.value.value, "joiner1 must converge to $expected") },
                { assertEquals(expected, repJoiner2.state.value.value, "joiner2 must converge to $expected") },
            )

            joiner2Room.leave()
            joiner1Room.leave()
            hostRoom.leave()
        }

    /**
     * A peer that joins after the first deltas were exchanged still converges to the total.
     *
     * Phase 1: host (+3) and joiner1 (+5) converge to 8 (2-peer), asserted before joiner2 exists.
     *
     * Phase 2: joiner2 joins; then host, joiner1 and joiner2 each apply one more delta, and all
     * three must converge to 18. Joiner2 never received the phase-1 deltas themselves. The test
     * asserts the totals only, not which message carried them: see the class KDoc for why this is
     * not a test of the Resend → FullState fallback.
     */
    @Test
    fun `late joiner converges when it missed the initial deltas`() =
        runTest(UnconfinedTestDispatcher()) {
            val loom = InMemoryLoom()
            val testClock: () -> kotlin.time.Instant = { kotlin.time.Instant.fromEpochMilliseconds(0L) }

            // ── Phase 1: two-peer convergence ─────────────────────────────────
            val hostRoom = SeamRoomFactory(loom, backgroundScope, testClock, fakeKeyStore(3), actAs = { ActAs.Device }, deviceId = { "device-3" }).host(Pattern("Host"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64)))
            val joiner1Room = SeamRoomFactory(loom, backgroundScope, testClock, fakeKeyStore(4), actAs = { ActAs.Device }, deviceId = { "device-4" }).join(InMemoryTag("Joiner1"))

            hostRoom.roster.first { it.size == 1 }
            joiner1Room.roster.first { it.isNotEmpty() }

            val virtualTime = MonotonicMillis { testScheduler.currentTime }
            val repHost = gcounterReplicator(hostRoom, backgroundScope, virtualTime, Random(1))
            val repJoiner1 = gcounterReplicator(joiner1Room, backgroundScope, virtualTime, Random(2))

            repHost.apply(repHost.state.value.inc(repHost.replica, 3L))
            repJoiner1.apply(repJoiner1.state.value.inc(repJoiner1.replica, 5L))

            testScheduler.advanceUntilIdle()

            assertEquals(8L, repHost.state.value.value, "host must converge to 8 before late join")
            assertEquals(8L, repJoiner1.state.value.value, "joiner1 must converge to 8 before late join")

            // ── Phase 2: late joiner + new deltas ──────────────────────────────
            val joiner2Room = SeamRoomFactory(loom, backgroundScope, testClock, fakeKeyStore(5), actAs = { ActAs.Device }, deviceId = { "device-5" }).join(InMemoryTag("Joiner2"))
            val repJoiner2 = gcounterReplicator(joiner2Room, backgroundScope, virtualTime, Random(3))

            hostRoom.roster.first { it.size == 2 }
            joiner2Room.roster.first { it.isNotEmpty() }
            testScheduler.advanceUntilIdle()

            // New deltas from all three peers. Joiner2 never saw host's or joiner1's seq=1.
            repHost.apply(repHost.state.value.inc(repHost.replica, 1L))   // host seq=2
            repJoiner1.apply(repJoiner1.state.value.inc(repJoiner1.replica, 2L)) // joiner1 seq=2
            repJoiner2.apply(repJoiner2.state.value.inc(repJoiner2.replica, 7L)) // joiner2 seq=1

            testScheduler.advanceUntilIdle()

            // Total: host(3+1) + joiner1(5+2) + joiner2(7) = 18
            val expected = 18L
            assertAll(
                { assertEquals(expected, repHost.state.value.value, "host must converge to $expected") },
                { assertEquals(expected, repJoiner1.state.value.value, "joiner1 must converge to $expected") },
                {
                    assertEquals(
                        expected,
                        repJoiner2.state.value.value,
                        "late joiner must converge to $expected",
                    )
                },
            )

            joiner2Room.leave()
            joiner1Room.leave()
            hostRoom.leave()
        }
}
