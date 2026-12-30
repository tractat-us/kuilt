@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * A second copy of a Hello reaches the host while its [AdmissionPolicy] decides on the proof the first copy
 * led to (#4917). The policy may have spent something on its answer, such as a one-use code or a person's
 * "yes", so the host must not throw that answer away and ask again.
 *
 * Only a copy is passed over, and only while the decision is out. A Hello whose challenge nobody has answered
 * is challenged again, and so is one that comes once the exchange is over, however it ended.
 */
class HelloRepeatedDuringDecisionTest {
    private val bob = PeerId("bob")
    private val bobKey: DeviceKey = fakeDeviceKey(1)
    private val admit: AdmissionDecision = AdmissionDecision.Admit(GrantTerms(1.hours))
    private val codeSpent = RejectCode.Unknown("code-spent", retryable = false)

    /** Counts what it is asked, and answers the n-th question, from 0, with [answer]. */
    private class Counted(private val answer: suspend (Int) -> AdmissionDecision) {
        var asked = 0
        val admission = HostAdmission(AdmissionPolicy { answer(asked++) }, RevocationList.inMemory(), fakePersonaCache())
    }

    /** A policy with one code: the first question spends it, and each answer waits for [think]. */
    private fun oneCode(think: CompletableDeferred<Unit>): Counted = Counted { n ->
        think.await()
        if (n == 0) admit else AdmissionDecision.Reject(codeSpent)
    }

    /** A real host and a real joiner, each on a seam of its own. The test carries every admit frame. */
    private inner class Carried(val test: TestScope, val hostSeam: FakeSeam, val joinerSeam: FakeSeam, val host: SeamRoom, val joiner: SeamRoom) {
        private val log = EventLog(joiner, test.backgroundScope)

        fun saidByJoiner(): List<ByteArray> = (joinerSeam.broadcasts + joinerSeam.directed.map { it.second }).filter(AdmitMessage::isAdmitFrame)

        fun saidByHost(): List<ByteArray> = hostSeam.directed.filter { it.first == bob }.map { it.second }.filter(AdmitMessage::isAdmitFrame)

        suspend fun toHost(frame: ByteArray): List<ByteArray> {
            val before = saidByHost().size
            hostSeam.deliver(bob, frame)
            test.runCurrent()
            return saidByHost().drop(before)
        }

        suspend fun toJoiner(frame: ByteArray): List<ByteArray> {
            val before = saidByJoiner().size
            joinerSeam.deliver(KEY_SEAT_HOST, frame)
            test.runCurrent()
            return saidByJoiner().drop(before)
        }

        /** Carries [frame] to the host, and everything that follows from it, until neither side has more to say. */
        suspend fun exchange(frame: ByteArray) {
            for (answer in toHost(frame)) for (next in toJoiner(answer)) exchange(next)
        }

        /** The joiner's seam loses the host and lists it again, so the joiner says its Hello to it once more. */
        fun joinerComesBack(): ByteArray {
            val before = saidByJoiner().size
            joinerSeam.removePeer(KEY_SEAT_HOST)
            test.runCurrent()
            joinerSeam.addPeer(KEY_SEAT_HOST)
            test.runCurrent()
            return saidByJoiner().drop(before).single()
        }

        fun assertIn() = assertAll(
            { assertEquals(listOf("Joined(host)"), log.since(0).map { it.describe() }, "the joiner's events") },
            { assertEquals(listOf(bob), host.roster.value.map { it.id }, "the host has it") },
        )
    }

    private suspend fun TestScope.carried(admission: HostAdmission): Carried {
        val hostSeam = FakeSeam(KEY_SEAT_HOST, initialPeers = setOf(KEY_SEAT_HOST, bob))
        val joinerSeam = FakeSeam(bob, initialPeers = setOf(KEY_SEAT_HOST, bob))
        val host = SeamRoom(
            seam = hostSeam, role = SessionRole.Host, roomId = KEY_SEAT_ROOM, memberName = "Host", scope = backgroundScope, clock = virtualClock(),
            device = RoomDevice.of(fakeKeyStore(HOST_DEVICE), actAs = ActAs.Device), heartbeatConfig = KEY_SEAT_HEARTBEAT, admission = admission,
        ).also { it.start() }
        val joiner = SeamRoom(
            seam = joinerSeam, role = SessionRole.Joiner, memberName = "Bob", scope = backgroundScope, clock = virtualClock(),
            device = RoomDevice.of(fakeKeyStore(1), actAs = ActAs.Device), heartbeatConfig = KEY_SEAT_HEARTBEAT,
        ).also { it.start() }
        runCurrent()
        return Carried(this, hostSeam, joinerSeam, host, joiner)
    }

    /** The answer to the first question lets the joiner in, though the copy came before it. */
    @Test
    fun aOneUseCodeIsSpentOnceThoughTheHelloComesTwice() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val think = CompletableDeferred<Unit>()
        val policy = oneCode(think)
        val c = carried(policy.admission)
        val hello = c.saidByJoiner().single()
        c.exchange(hello)
        assertEquals(1, policy.asked, "rig: the policy is deciding")

        c.exchange(hello)
        val before = c.saidByHost().size
        think.complete(Unit)
        runCurrent()
        c.saidByHost().drop(before).forEach { c.toJoiner(it) }

        assertEquals(1, policy.asked, "the policy is asked once")
        c.assertIn()
    }

    /**
     * The joiner loses the host while the policy decides, and comes back on a new link with the same Hello. The host's
     * seam lists it all the while. What the host has open is still the joiner's own exchange, so its Welcome counts.
     */
    @Test
    fun aJoinerThatCameBackUnnoticedIsAdmittedByTheFirstAnswer() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val think = CompletableDeferred<Unit>()
        val policy = oneCode(think)
        val c = carried(policy.admission)
        val hello = c.saidByJoiner().single()
        c.exchange(hello)
        val again = c.joinerComesBack()
        assertContentEquals(hello, again, "rig: it is the same Hello")

        c.exchange(again)
        val before = c.saidByHost().size
        think.complete(Unit)
        runCurrent()
        c.saidByHost().drop(before).forEach { c.toJoiner(it) }

        assertEquals(1, policy.asked, "the policy is asked once")
        c.assertIn()
    }

    /**
     * As above, but the host's seam does list the joiner as gone for a while. Its exchange went with its link (#3211), so
     * the host starts another for the same Hello, and the policy is asked about that one.
     */
    @Test
    fun aJoinerTheHostSawLeaveIsChallengedAgain() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val firstAnswer = CompletableDeferred<Unit>()
        val policy = Counted { n ->
            if (n == 0) firstAnswer.await()
            admit
        }
        val c = carried(policy.admission)
        c.exchange(c.saidByJoiner().single())
        assertEquals(1, policy.asked, "rig: the policy is deciding")
        c.hostSeam.removePeer(bob)
        runCurrent()
        c.hostSeam.addPeer(bob)
        runCurrent()

        c.exchange(c.joinerComesBack())
        firstAnswer.complete(Unit)
        runCurrent()

        assertEquals(2, policy.asked, "the policy is asked about the new exchange")
        c.assertIn()
    }

    /** The first challenge may have gone with its link, so while nobody has answered it, a copy draws another. */
    @Test
    fun aCopyIsChallengedWhileTheFirstChallengeIsUnanswered() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val policy = Counted { admit }
        val host = rawHost(joiners = setOf(bob), admission = policy.admission)
        val hello = host.hello("Bob", bobKey.id, nonce = 1)
        host.say(bob, hello)
        host.say(bob, hello)
        assertEquals(2, host.challengesTo(bob).size, "each copy draws a challenge")
        host.say(bob, host.proof(host.challengesTo(bob).last(), bobKey, bob))
        assertAll(
            { assertEquals(1, policy.asked) },
            { assertEquals(bob, host.member(bob)?.id, "the second challenge admits") },
        )
    }

    /**
     * A policy that never answers holds the exchange until its deadline, and copies do not move that. From then on the
     * same Hello starts another.
     */
    @Test
    fun aDecisionThatNeverComesEndsAtItsDeadlineWhateverIsRepeated() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val policy = Counted { n -> if (n == 0) awaitCancellation() else admit }
        val host = rawHost(joiners = setOf(bob), admission = policy.admission)
        val hello = host.hello("Bob", bobKey.id, nonce = 1)
        host.say(bob, hello)
        host.say(bob, host.proof(host.challengesTo(bob).single(), bobKey, bob))
        repeat(9) {
            advanceTimeBy(KEY_SEAT_ADMIT_TIMEOUT / 10)
            host.say(bob, hello)
        }
        assertEquals(1, host.challengesTo(bob).size, "no copy is challenged while the policy decides")

        advanceTimeBy(KEY_SEAT_ADMIT_TIMEOUT / 10 + 1.milliseconds)
        host.say(bob, hello)
        assertEquals(2, host.challengesTo(bob).size, "after the deadline, the next copy is")
        host.say(bob, host.proof(host.challengesTo(bob).last(), bobKey, bob))
        assertAll(
            { assertEquals(2, policy.asked) },
            { assertEquals(bob, host.member(bob)?.id, "and it admits") },
            { assertEquals(emptyList(), host.rejectsTo(bob), "nothing is refused") },
        )
    }

    /** A policy that fails refuses the Hello once, copy or no copy, and a Hello after that starts afresh. */
    @Test
    fun aDecisionThatFailsRefusesTheHelloOnce() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val think = CompletableDeferred<Unit>()
        val policy = Counted { n ->
            think.await()
            if (n == 0) error("the app's policy failed") else admit
        }
        val host = rawHost(joiners = setOf(bob), admission = policy.admission)
        val hello = host.hello("Bob", bobKey.id, nonce = 1)
        host.say(bob, hello)
        host.say(bob, host.proof(host.challengesTo(bob).single(), bobKey, bob))
        host.say(bob, hello)
        think.complete(Unit)
        runCurrent()
        val refusal = host.rejectsTo(bob).single()
        assertAll(
            { assertEquals<RejectCode>(RejectCode.AdmissionPolicyFailed, refusal.code) },
            { assertContentEquals(hello.joinerNonce, refusal.answers, "the joiner is told, so it does not wait") },
        )

        host.admit(bob, bobKey, nonce = 1)
        assertEquals(bob, host.member(bob)?.id, "the same Hello may start again")
    }

    /**
     * Somebody who writes Bob's peer id on a link nobody attests sends Bob's Hello again and again. It draws nothing,
     * costs Bob nothing, and seats nobody but the key that proved itself.
     */
    @Test
    fun aReplayedHelloGainsNothingWhereLinksAreNotAttested() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val think = CompletableDeferred<Unit>()
        val policy = oneCode(think)
        val host = rawHost(joiners = setOf(bob), admission = policy.admission)
        val hello = host.hello("Bob", bobKey.id, nonce = 1)
        host.say(bob, hello)
        val proof = host.proof(host.challengesTo(bob).single(), bobKey, bob)
        host.say(bob, proof)
        val before = host.sentTo(bob).size

        repeat(3) { host.say(bob, hello.copy(displayName = "Mallory")) }
        host.say(bob, proof)
        assertEquals(before, host.sentTo(bob).size, "the replays draw nothing")
        think.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(1, policy.asked) },
            { assertEquals(bobKey.id, host.member(bob)?.key) },
            { assertEquals("Bob", host.member(bob)?.identity?.displayName, "the name is that of the Hello that was proved") },
        )
    }

    /**
     * Mallory's link takes Bob's peer id over while the policy decides, and replays his Hello. It is attested as somebody
     * else, so it is no copy: it draws a challenge of its own, which she cannot answer, and Bob's answer is not sent to her.
     */
    @Test
    fun aReplayedHelloOnSomebodyElsesLinkIsAnotherExchange() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val think = CompletableDeferred<Unit>()
        val policy = oneCode(think)
        val links = MutableStateFlow(mapOf(bob to Principal("account-bob")))
        val host = rawHost(joiners = setOf(bob), admission = policy.admission, adopted = { RosteredSeam(it, links) })
        val hello = host.hello("Bob", bobKey.id, nonce = 1)
        host.say(bob, hello)
        host.say(bob, host.proof(host.challengesTo(bob).single(), bobKey, bob))

        links.value = mapOf(bob to Principal("account-mallory"))
        host.say(bob, hello)
        assertEquals(2, host.challengesTo(bob).size, "her link draws a challenge")
        val before = host.sentTo(bob).size
        think.complete(Unit)
        runCurrent()
        assertEquals(before, host.sentTo(bob).size, "Bob's answer is not sent to her link")
        host.say(bob, host.proof(host.challengesTo(bob).last(), fakeDeviceKey(3), bob))
        assertAll(
            { assertEquals(1, policy.asked, "nobody proved Bob's key on her link") },
            { assertTrue(host.room.roster.value.isEmpty(), "nobody is seated") },
        )
    }
}
