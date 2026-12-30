@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.AnsweredHello
import us.tractat.kuilt.session.admit.HostStatementJudge
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * A joiner holds what its host says before the `Welcome`, up to a limit, and past it says `Hello` again. Who
 * can make it do that, and how often: a stranger can't, and nobody can for ever (#4425).
 *
 * The host is scripted over a [FakeSeam]: it challenges the joiner, talks, and only then welcomes it.
 */
class HeldBeforeWelcomeTest {
    private val hostId = PeerId("host")
    private val bob = PeerId("bob")
    private val hostKey = fakeDeviceKey(HOST_DEVICE)
    private val room = KEY_SEAT_ROOM.value

    private inner class Joining(private val test: TestScope, val seam: FakeSeam, val joiner: Room) {
        fun hellos(): List<AdmitMessage.Hello> =
            (seam.broadcasts + seam.directed.map { it.second }).mapNotNull { AdmitMessage.decode(it) as? AdmitMessage.Hello }

        suspend fun hears(message: AdmitMessage, from: PeerId = hostId) {
            seam.deliver(from, AdmitMessage.encode(message))
            test.testScheduler.runCurrent()
        }

        suspend fun challenged(signer: DeviceKey = hostKey, from: PeerId = hostId) = hears(handChallenge(hellos().last(), bob, from, signer, room), from)

        /** One more than a joiner holds, each about somebody else and signed by [signer]. */
        suspend fun flooded(signer: DeviceKey) {
            for (n in 1..HostStatementJudge.MAX_HELD + 1) hears(handNotice(signer, room, PeerId("peer-$n"), News.Left, admission = n + 1L))
        }

        suspend fun welcomed() = hears(
            AdmitMessage.Welcome(
                assignedPeerId = bob.value, displayName = "Bob", sessionId = "session-bob", key = fakeKeyStore(2).deviceKey().id,
                roomId = room, answers = hellos().last().joinerNonce,
            ).signedBy(hostKey, room, ByteArray(Challenge.NONCE_SIZE) { 7 }),
        )
    }

    private suspend fun TestScope.joining(): Joining {
        val seam = FakeSeam(selfId = bob, initialPeers = setOf(bob, hostId))
        val joiner = SeamRoomFactory(
            loom = InMemoryLoom(),
            scope = backgroundScope,
            clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            deviceKeyStore = fakeKeyStore(2),
            actAs = { ActAs.Device },
            deviceId = { "device-2" },
            heartbeatConfig = KEY_SEAT_HEARTBEAT,
            admitTimeout = KEY_SEAT_ADMIT_TIMEOUT,
        ).adopt(seam, AdoptRole.Joiner, memberName = "Bob")
        testScheduler.runCurrent()
        return Joining(this, seam, joiner)
    }

    /** They come under the host's own peer id, once its challenge is answered, and name the right room: only the key is wrong. */
    @Test
    fun aStrangersStatementsTakeNoPlaceFromTheHosts() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val joining = joining()
        joining.challenged()
        joining.flooded(signer = fakeDeviceKey(66))
        joining.welcomed()
        assertAll(
            { assertEquals(1, joining.hellos().size, "it says one Hello") },
            { assertEquals(listOf(hostId), joining.joiner.roster.value.map { it.id }, "and the host's Welcome admits it") },
        )
    }

    /**
     * Whoever can write the host's peer id can sign any number of challenges, each with a key of its own, and the joiner
     * answers them all. It listens only to the signers of those it keeps, so what one says after newer challenges pushed
     * it out is refused, as if the joiner had never answered it.
     */
    @Test
    fun aSignerWhoseChallengeWasPushedOutIsAStrangerAgain() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val joining = joining()
        val pushedOut = fakeDeviceKey(66)
        joining.challenged(pushedOut)
        for (n in 1 until AnsweredHello.MAX_CHALLENGES) joining.challenged(fakeDeviceKey(66 + n))
        joining.challenged()
        joining.flooded(pushedOut)
        assertEquals(1, joining.hellos().size, "its flood is refused, not held")
        joining.welcomed()
        assertEquals(listOf(hostId), joining.joiner.roster.value.map { it.id }, "and the host's Welcome admits the joiner")

        val kept = joining()
        kept.challenged(pushedOut)
        kept.flooded(pushedOut)
        assertEquals(2, kept.hellos().size, "control: while its challenge is kept, its flood is held, and runs over")
    }

    /** Each peer has its own share of the challenges kept. So the many that one signs cost the host nothing. */
    @Test
    fun theHostIsHeardHoweverManyChallengesAnotherPeerSigns() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val joining = joining()
        joining.challenged()
        for (n in 0..AnsweredHello.MAX_CHALLENGES) joining.challenged(fakeDeviceKey(66 + n), from = PeerId("mallory"))
        joining.flooded(hostKey)
        assertEquals(2, joining.hellos().size, "what the host says is held, and runs over")
    }

    /** The host and another peer challenge the first Hello, and only the host the second. */
    @Test
    fun whoChallengedAnEarlierHelloIsAStrangerUnderTheNext() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val joining = joining()
        val earlier = fakeDeviceKey(66)
        joining.challenged()
        joining.challenged(earlier, from = PeerId("mallory"))
        joining.flooded(earlier)
        assertEquals(2, joining.hellos().size, "rig: under the first Hello it was heard, and the joiner says a second")
        joining.challenged()
        joining.flooded(earlier)
        assertEquals(2, joining.hellos().size, "under the second its flood is refused, not held")
        joining.welcomed()
        assertEquals(listOf(hostId), joining.joiner.roster.value.map { it.id }, "and the host's Welcome admits the joiner")
    }

    /**
     * The host itself says too much, each time it is asked. The joiner asks again three times and no more, and
     * then its admit deadline ends the join. A `Welcome` that comes after any of those `Hello`s admits it.
     */
    @Test
    fun aHostThatNeverStopsTalkingIsAskedAgainOnlySoOften() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val joining = joining()
        val log = EventLog(joining.joiner, backgroundScope)
        val asked = (1..6).map {
            joining.challenged()
            joining.flooded(hostKey)
            joining.hellos().size
        }
        // The flood is bytes that arrive, so the time starts again at the first look after it.
        testScheduler.advanceTimeBy(KEY_SEAT_ADMIT_TIMEOUT * 2)
        testScheduler.runCurrent()

        val patient = joining()
        patient.challenged()
        patient.flooded(hostKey)
        patient.challenged()
        patient.welcomed()

        val nonces = joining.hellos().map { assertNotNull(it.joinerNonce).toHexString() }
        assertAll(
            { assertEquals(listOf(2, 3, 4, 4, 4, 4), asked, "three more Hellos, and then none") },
            { assertEquals(nonces.size, nonces.toSet().size, "each a new one: $nonces") },
            { assertTrue(log.since(0).any { (it as? MembershipEvent.AdmissionFailed)?.reason is AdmissionFailure.TimedOut }, "the deadline ends it: ${log.since(0)}") },
            { assertEquals(listOf(hostId), patient.joiner.roster.value.map { it.id }, "control: the answer to a second Hello admits") },
        )
    }
}
