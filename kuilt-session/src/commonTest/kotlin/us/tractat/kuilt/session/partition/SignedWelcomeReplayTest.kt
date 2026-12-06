@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session.partition

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.HostWelcome
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.AdoptRole
import us.tractat.kuilt.session.EventLog
import us.tractat.kuilt.session.MembershipEvent
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.SeamRoom
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.describe
import us.tractat.kuilt.session.virtualClock
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.FlakyLifecycleSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A host's signed `Welcome` admits the one Hello it answers (personas Task 5.3).
 *
 * The `Welcome`'s `answers` travels unsigned beside the signed one. So a signed `Welcome` recorded
 * from one exchange, replayed after the link drops with `answers` set to the reconnect's new Hello,
 * must admit nothing: the host never readmitted this joiner. The joiner refuses it twice over. The
 * signed nonce must be the one the `Welcome` answers, and the challenge it is checked against must
 * have answered the latest Hello.
 *
 * The host is scripted by hand over a [FakeSeam] behind a [FlakyLifecycleSeam], so the test chooses
 * every frame the joiner hears.
 */
class SignedWelcomeReplayTest {
    private val hostId = PeerId("host")
    private val bob = PeerId("bob")
    private val roomId = RoomId("room-1")
    private val hostDevice = fakeDeviceKey(0)
    private val joinerStore = fakeKeyStore(1)

    private val joinerConfig = HeartbeatConfig(interval = TICK, timeout = 1.seconds, reconnectWindow = 4.seconds)

    private inner class Scripted(private val test: TestScope, val fake: FakeSeam, val link: FlakyLifecycleSeam, val room: Room) {
        val log = EventLog(room, test.backgroundScope)

        fun hellos(): List<AdmitMessage.Hello> =
            (fake.broadcasts + fake.directed.filter { it.first == hostId }.map { it.second })
                .mapNotNull { AdmitMessage.decode(it) }
                .filterIsInstance<AdmitMessage.Hello>()

        private fun proofs(): Int =
            fake.directed.filter { it.first == hostId }.mapNotNull { AdmitMessage.decode(it.second) }.count { it is AdmitMessage.Proof }

        suspend fun fromHost(message: AdmitMessage) {
            fake.deliver(hostId, AdmitMessage.encode(message))
            test.testScheduler.runCurrent()
        }

        /** Challenge [hello] with version 2 under [hostNonce], as the host would; the joiner answers it. */
        suspend fun challenge(hello: AdmitMessage.Hello, hostNonce: Byte): Challenge {
            val before = proofs()
            val signed = Challenge.signV2(
                hostDevice, null, roomId.value, null, hostId.value, bob.value,
                assertNotNull(hello.joinerNonce), ByteArray(Challenge.NONCE_SIZE) { hostNonce },
            )
            fromHost(AdmitMessage.Challenge(signed.wire))
            assertEquals(before + 1, proofs(), "rig: the joiner answered the challenge")
            return signed
        }

        /** The host's signed word that it admitted this joiner in [challenge]'s exchange. */
        suspend fun signed(challenge: Challenge): ByteArray =
            HostWelcome.signV2(
                hostDevice, challenge.roomId, joinerStore.deviceKey().id, null, null, challenge.joinerNonce, challenge.hostNonce,
                membership = MEMBERSHIP, returnKind = null, previousPeerId = null, grant = null,
            ).wire

        /** The direct Welcome answering [answers], carrying [hostWelcome], then the host's intro. */
        suspend fun welcome(answers: ByteArray, hostWelcome: ByteArray) {
            fromHost(
                AdmitMessage.Welcome(
                    assignedPeerId = bob.value,
                    displayName = "Bob",
                    sessionId = "session-bob",
                    key = joinerStore.deviceKey().id,
                    roomId = roomId.value,
                    answers = answers,
                    membership = MEMBERSHIP,
                    hostWelcome = hostWelcome,
                ),
            )
            fromHost(AdmitMessage.Welcome(hostId.value, "Host", hostId.value, hostDevice.id, answers = answers))
        }

        suspend fun advance(duration: Duration) {
            var left = duration
            while (left > Duration.ZERO) {
                if (fake.state.value !is SeamState.Torn) fake.deliver(hostId, HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray())
                test.testScheduler.advanceTimeBy(TICK)
                test.testScheduler.runCurrent()
                left -= TICK
            }
        }

        /** Let the attempt go unanswered until the reconnect says Hello again after [hello], and return that Hello. */
        suspend fun awaitNextHello(hello: AdmitMessage.Hello): AdmitMessage.Hello {
            val before = hellos().size
            var left = joinerConfig.reconnectWindow
            while (hellos().size == before && left > Duration.ZERO) {
                advance(TICK)
                left -= TICK
            }
            val next = assertNotNull(hellos().drop(before).firstOrNull(), "rig: the unanswered attempt said Hello again")
            assertTrue(!next.joinerNonce.contentEquals(hello.joinerNonce), "rig: the new Hello has a nonce of its own")
            return next
        }

        /** The link drops and re-forms; returns the Hello the reconnect sent. */
        suspend fun dropAndHeal(): AdmitMessage.Hello {
            val before = hellos().size
            link.enterWeaving()
            advance(TICK * 3)
            link.recover()
            test.testScheduler.runCurrent()
            return assertNotNull(hellos().drop(before).lastOrNull(), "rig: the reconnect said Hello again")
        }
    }

    private suspend fun TestScope.admitted(): Pair<Scripted, Challenge> {
        val fake = FakeSeam(selfId = bob, initialPeers = setOf(bob, hostId))
        val link = FlakyLifecycleSeam(fake, backgroundScope)
        val room = SeamRoomFactory(
            loom = InMemoryLoom(),
            scope = backgroundScope,
            clock = virtualClock(),
            deviceKeyStore = joinerStore,
            actAs = { ActAs.Device },
            deviceId = { "device-1" },
            heartbeatConfig = joinerConfig,
            admitTimeout = 1.seconds,
        ).adopt(link, AdoptRole.Joiner, memberName = "Bob", reweave = { link })
        val s = Scripted(this, fake, link, room)
        testScheduler.runCurrent()
        val first = s.hellos().single()
        val c1 = s.challenge(first, hostNonce = 3)
        s.welcome(c1.joinerNonce, s.signed(c1))
        assertTrue(room.roster.value.any { it.id == hostId }, "rig: the first exchange admitted the joiner")
        s.advance(TICK * 3)
        return s to c1
    }

    /**
     * The first exchange's signed `Welcome`, replayed under the reconnect's Hello before the host
     * challenges it, closes nothing: no `Resumed`, and the reconnect still waits. The control is the
     * host's own answer to that Hello, a challenge and a `Welcome` signed over it, which does.
     */
    @Test
    fun aSignedWelcomeReplayedUnderALaterHelloAdmitsNothing() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (s, c1) = admitted()
        val recorded = s.signed(c1)
        val reHello = s.dropAndHeal()
        val n2 = assertNotNull(reHello.joinerNonce)
        val mark = s.log.mark()
        s.welcome(answers = n2, hostWelcome = recorded)
        val afterReplay = s.log.since(mark)
        val pending = (s.room as SeamRoom).hasPendingResume()

        val c2 = s.challenge(reHello, hostNonce = 4)
        s.welcome(answers = n2, hostWelcome = s.signed(c2))
        val afterHonest = s.log.since(mark)
        assertAll(
            { assertTrue(!c1.joinerNonce.contentEquals(n2), "rig: the reconnect's Hello has a nonce of its own") },
            { assertEquals(0, afterReplay.count { it is MembershipEvent.Resumed || it is MembershipEvent.Readmitted }, "the replay closed nothing: ${afterReplay.joinToString { it.describe() }}") },
            { assertTrue(pending, "and the reconnect still waits") },
            { assertEquals(1, afterHonest.count { it is MembershipEvent.Resumed && it.peerId == bob }, "control: the host's own answer restores the seat: ${afterHonest.joinToString { it.describe() }}") },
        )
        s.room.leave()
    }

    /**
     * The same replay, of a signed `Welcome` the joiner never took: the host answered the reconnect's
     * Hello with a challenge and a signed `Welcome`, the `Welcome` was held back, and the attempt said
     * Hello again. That `Welcome`, replayed under the new Hello, closes nothing. The exchange it signs
     * admitted nobody, so only the Hello it names can refuse it. The control is the host's answer to
     * the new Hello.
     */
    @Test
    fun aSignedWelcomeTheJoinerNeverTookIsNotReplayedUnderALaterHello() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (s, _) = admitted()
        val reHello = s.dropAndHeal()
        val withheld = s.signed(s.challenge(reHello, hostNonce = 4))
        val next = s.awaitNextHello(reHello)
        val n3 = assertNotNull(next.joinerNonce)
        val mark = s.log.mark()
        s.welcome(answers = n3, hostWelcome = withheld)
        val afterReplay = s.log.since(mark)
        val pending = (s.room as SeamRoom).hasPendingResume()

        s.welcome(answers = n3, hostWelcome = s.signed(s.challenge(next, hostNonce = 5)))
        val afterHonest = s.log.since(mark)
        assertAll(
            { assertEquals(0, afterReplay.count { it is MembershipEvent.Resumed || it is MembershipEvent.Readmitted }, "the replay closed nothing: ${afterReplay.joinToString { it.describe() }}") },
            { assertTrue(pending, "and the reconnect still waits") },
            { assertEquals(1, afterHonest.count { it is MembershipEvent.Resumed && it.peerId == bob }, "control: the host's own answer restores the seat: ${afterHonest.joinToString { it.describe() }}") },
        )
        s.room.leave()
    }

    private companion object {
        val TICK = 100.milliseconds
        const val MEMBERSHIP = "membership-1"
    }
}
