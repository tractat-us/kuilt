@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.ChosenHostId
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.AnsweredHello
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.ProtocolVersion
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One Hello reaches the host twice, and the host challenges each copy (#4917). Whatever order the frames
 * come in, the joiner gets in, once.
 *
 * Both rooms are real. Each is on a [FakeSeam] of its own, and the test carries every frame from one to the
 * other, so an order that two devices reach only by a race is a line here.
 */
class TwoCopiesOfOneHelloTest {
    private val hostId = PeerId("host")
    private val bob = PeerId("bob")

    private inner class Carried(private val test: TestScope, val hostSeam: FakeSeam, val joinerSeam: FakeSeam, val host: SeamRoom, val joiner: SeamRoom) {
        private val atHost = EventLog(host, test.backgroundScope)
        private val atJoiner = EventLog(joiner, test.backgroundScope)

        val hello: ByteArray = saidByJoiner().single()

        fun saidByJoiner(): List<ByteArray> = (joinerSeam.broadcasts + joinerSeam.directed.map { it.second }).filter(AdmitMessage::isAdmitFrame)

        fun saidByHost(): List<ByteArray> = hostSeam.directed.filter { it.first == bob }.map { it.second }.filter(AdmitMessage::isAdmitFrame)

        /** Hands [frame] to the host, and returns what it answers. */
        suspend fun toHost(frame: ByteArray): List<ByteArray> {
            val before = saidByHost().size
            hostSeam.deliver(bob, frame)
            test.runCurrent()
            return saidByHost().drop(before)
        }

        /** Hands [frame] to the joiner as the host's, and returns what it answers. */
        suspend fun toJoiner(frame: ByteArray): List<ByteArray> {
            val before = saidByJoiner().size
            joinerSeam.deliver(hostId, frame)
            test.runCurrent()
            return saidByJoiner().drop(before)
        }

        /** A challenge for the joiner's Hello, signed by [signer] under the host's peer id. */
        suspend fun challenge(signer: DeviceKey, hostNonce: ByteArray): Challenge {
            val said = AdmitMessage.decode(hello) as AdmitMessage.Hello
            return Challenge.signV3(
                signer, null, KEY_SEAT_ROOM.value, null, ProtocolVersion.SUPPORTED, ProtocolVersion.SUPPORTED, hostId.value, bob.value,
                assertNotNull(said.joinerNonce), hostNonce,
            )
        }

        suspend fun challenge(signer: DeviceKey, n: Int): Challenge = challenge(signer, ByteArray(Challenge.NONCE_SIZE) { n.toByte() })

        /** The direct Welcome that [signer] signs over [challenge], from a host that calls itself [hostName]. */
        suspend fun welcome(signer: DeviceKey, challenge: Challenge, hostName: String): ByteArray = AdmitMessage.encode(
            AdmitMessage.Welcome(
                assignedPeerId = bob.value, displayName = "Bob", sessionId = "session-bob", key = fakeKeyStore(1).deviceKey().id,
                roomId = challenge.roomId, answers = challenge.joinerNonce,
            ).signedBy(signer, challenge.roomId, challenge.hostNonce, hostDisplayName = hostName),
        )

        fun joinerEvents(): List<String> = atJoiner.since(0).map { it.describe() }

        fun joinerHolds(): List<PeerId> = joiner.roster.value.map { it.id }

        fun hostHolds(): List<PeerId> = host.roster.value.map { it.id }

        /** Each side took the other in once, nobody was refused, and nothing was undone. */
        fun assertIn(order: String) = assertAll(
            { assertEquals(listOf(hostId), joinerHolds(), "$order: the joiner is in") },
            { assertEquals(listOf(bob), hostHolds(), "$order: the host has it") },
            { assertEquals(listOf("Joined(host)"), joinerEvents(), "$order: the joiner's events") },
            { assertEquals(listOf("Joined(bob)"), atHost.since(0).map { it.describe() }, "$order: the host's events") },
            { assertEquals(emptyList(), saidByHost().map(AdmitMessage::decode).filterIsInstance<AdmitMessage.Reject>(), "$order: nothing is refused") },
        )
    }

    private fun Challenge.framed(): ByteArray = AdmitMessage.encode(AdmitMessage.Challenge(wire))

    private suspend fun TestScope.carried(joinerKeys: DeviceKeyStore = fakeKeyStore(1)): Carried {
        val hostSeam = FakeSeam(hostId, initialPeers = setOf(hostId, bob))
        val joinerSeam = FakeSeam(bob, initialPeers = setOf(hostId, bob))
        val host = hosting(hostSeam, fakeKeyStore(HOST_DEVICE))
        val joiner = joining(joinerSeam, joinerKeys)
        runCurrent()
        return Carried(this, hostSeam, joinerSeam, host, joiner)
    }

    private suspend fun TestScope.hosting(seam: Seam, keys: DeviceKeyStore): SeamRoom = SeamRoom(
        seam = seam,
        role = SessionRole.Host,
        roomId = KEY_SEAT_ROOM,
        memberName = "Host",
        scope = backgroundScope,
        clock = virtualClock(),
        device = RoomDevice.of(keys, actAs = ActAs.Device),
        heartbeatConfig = KEY_SEAT_HEARTBEAT,
        admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
    ).also { it.start() }

    private suspend fun TestScope.joining(seam: Seam, keys: DeviceKeyStore = fakeKeyStore(1)): SeamRoom = SeamRoom(
        seam = seam,
        role = SessionRole.Joiner,
        memberName = "Bob",
        scope = backgroundScope,
        clock = virtualClock(),
        device = RoomDevice.of(keys, actAs = ActAs.Device),
        heartbeatConfig = KEY_SEAT_HEARTBEAT,
    ).also { it.start() }

    /** The host has read both copies before a proof comes, so it holds the second challenge alone. */
    @Test
    fun theWelcomeForTheSecondChallengeAdmitsWhicheverTheJoinerAnsweredLast() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        for (swapped in listOf(false, true)) {
            val order = if (swapped) "the second challenge overtakes the first" else "the challenges come in order"
            val c = carried()
            val challenges = listOf(c.toHost(c.hello).single(), c.toHost(c.hello).single())
            val proofs = (if (swapped) challenges.reversed() else challenges).flatMap { c.toJoiner(it) }
            assertEquals(2, proofs.size, "rig: $order, and the joiner answers both")
            val welcomes = proofs.flatMap { c.toHost(it) }
            assertEquals(1, welcomes.size, "rig: $order, and one proof is for the challenge the host holds")
            c.toJoiner(welcomes.single())
            c.assertIn(order)
        }
    }

    /** The host has seated the joiner over the first copy when it reads the second. */
    @Test
    fun theWelcomeForTheFirstChallengeAdmitsThoughTheSecondWasAnsweredSince() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val c = carried()
        val first = c.toHost(c.toJoiner(c.toHost(c.hello).single()).single()).single()
        val secondProof = c.toJoiner(c.toHost(c.hello).single()).single()
        c.toJoiner(first)
        c.assertIn("over the first Welcome alone")

        // The late proof gets a Welcome of its own, which changes nothing on either side.
        val second = c.toHost(secondProof).single()
        c.toJoiner(second)
        c.assertIn("after the second exchange too")
        assertEquals(0, c.host.retainedChallenges, "and the host waits for nothing more")
    }

    /** As above, but the first Welcome comes last. The second admits, and the first is then one too many. */
    @Test
    fun theWelcomeForTheSecondChallengeAdmitsBeforeTheOneForTheFirst() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val c = carried()
        val first = c.toHost(c.toJoiner(c.toHost(c.hello).single()).single()).single()
        val second = c.toHost(c.toJoiner(c.toHost(c.hello).single()).single()).single()
        c.toJoiner(second)
        c.assertIn("over the second Welcome")
        c.toJoiner(first)
        c.assertIn("after the first came too")
    }

    /**
     * Two challenges answered, and one Welcome taken: the other challenge admits nobody any more, though its own
     * host signs a Welcome over it, and no further challenge for that Hello is answered.
     */
    @Test
    fun oneHelloAdmitsOnceHoweverManyChallengesItDrew() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val c = carried()
        val key = fakeDeviceKey(HOST_DEVICE)
        val (one, two, three) = listOf(1, 2, 3).map { c.challenge(key, it) }
        assertEquals(2, listOf(one, two).flatMap { c.toJoiner(it.framed()) }.size, "rig: the joiner answers two")
        c.toJoiner(c.welcome(key, one, hostName = "first"))
        val answersToLater = c.toJoiner(three.framed()) + c.toJoiner(two.framed()) + c.toJoiner(one.framed())
        for (late in listOf(two, three, one)) c.toJoiner(c.welcome(key, late, hostName = "later"))
        assertAll(
            { assertEquals(listOf("first"), c.joiner.roster.value.map { it.identity.displayName }, "the first Welcome admits, and no other counts") },
            { assertEquals(emptyList(), answersToLater, "no challenge for that Hello is answered any more") },
            { assertEquals(listOf("Joined(host)"), c.joinerEvents(), "it joined once") },
        )
    }

    /**
     * The link tears while the joiner checks the host's `Welcome`, and the reconnect forgets the Hello that it
     * answers. So the `Welcome` admits nobody when the check is done: it came over a link that has gone.
     */
    @Test
    fun aWelcomeStillBeingCheckedWhenTheLinkTearsAdmitsNobody() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val checking = CompletableDeferred<Unit>()
        val checked = CompletableDeferred<Unit>()
        val slowCheck = FakeKeyScheme(Random(1)) { op ->
            if (op is FakeKeyOperation.Verify && "kuilt/welcome" in op.message.decodeToString()) {
                checking.complete(Unit)
                checked.await()
            }
        }
        val c = carried(fakeKeyStore(1, slowCheck))
        c.toJoiner(c.toHost(c.toJoiner(c.toHost(c.hello).single()).single()).single())
        assertTrue(checking.isCompleted, "rig: the Welcome is being checked")
        c.joinerSeam.tear()
        checked.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(listOf("HostLost"), c.joinerEvents().map { it.substringBefore('(') }, "it loses the host, and never joined") },
            { assertEquals(emptyList(), c.joinerHolds(), "nobody is in its room") },
        )
    }

    /**
     * Somebody who can write the host's peer id has seen the Hello, and signs challenges for it with keys of his
     * own. One repeats the real host's nonce. Up to the limit they cost the host nothing: its Welcome names its own.
     */
    @Test
    fun challengesSomebodyElseSignedDoNotHideTheHosts() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val c = carried()
        val real = c.toHost(c.hello).single()
        val proof = c.toJoiner(real).single()
        val hostsNonce = assertNotNull(Challenge.decode((AdmitMessage.decode(real) as AdmitMessage.Challenge).statement)).hostNonce
        c.toJoiner(c.challenge(fakeDeviceKey(66), hostsNonce).framed())
        for (n in 1..AnsweredHello.MAX_CHALLENGES - 2) c.toJoiner(c.challenge(fakeDeviceKey(66 + n), n).framed())
        c.toJoiner(c.toHost(proof).single())
        c.assertIn("among the forged")
    }

    /**
     * One more than the limit pushes the host's challenge out, and its Welcome is refused. That is no more than an
     * unsigned `Reject` does. The challenge for the next copy of the Hello is the newest, so it still counts.
     */
    @Test
    fun atTheLimitTheNewestChallengesAreKept() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val c = carried()
        val welcome = c.toHost(c.toJoiner(c.toHost(c.hello).single()).single()).single()
        for (n in 1..AnsweredHello.MAX_CHALLENGES) c.toJoiner(c.challenge(fakeDeviceKey(66), n).framed())
        c.toJoiner(welcome)
        assertEquals(emptyList(), c.joinerHolds(), "the host's challenge has been pushed out")
        c.toJoiner(c.toHost(c.toJoiner(c.toHost(c.hello).single()).single()).single())
        c.assertIn("over the challenge for the next copy")
    }

    /**
     * The host has seated the joiner, which leaves before it hears so. It says one Goodbye for the two challenges of
     * the host, and one to whoever else signed one, even the last. The host takes its own.
     */
    @Test
    fun aJoinerThatLeavesBeforeItsWelcomeIsLetGoByTheHost() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val c = carried()
        val proof = c.toJoiner(c.toHost(c.hello).single()).single()
        c.toHost(proof)
        c.toJoiner(c.toHost(c.hello).single())
        c.toJoiner(c.challenge(fakeDeviceKey(66), 1).framed())
        assertEquals(listOf(bob), c.hostHolds(), "rig: the host has seated it")
        c.joiner.leave()
        val goodbyes = c.saidByJoiner().filter { AdmitMessage.decode(it) is AdmitMessage.Goodbye }
        goodbyes.forEach { c.toHost(it) }
        assertAll(
            { assertEquals(2, goodbyes.size, "one for each host key it answered") },
            { assertEquals(emptyList(), c.hostHolds(), "the host lets it go") },
            { assertEquals(0, c.host.retainedChallenges, "and ends the exchange that was open") },
        )
    }

    /**
     * A hub that hosts a room as a chosen id tells the joiner so in answer to its Hello. The joiner then sees a
     * peer it had not greeted, and says the same Hello to it.
     *
     * The host signs each challenge on a coroutine of its own, so on real threads the second can be ready first,
     * and the first can reach the joiner while the `Welcome` for the second is being signed. Here those two
     * signatures take longer, which makes it so every time.
     */
    @Test
    fun aHubThatHostsAsAChosenIdAdmitsAJoinerItChallengedTwice() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        suspend fun join(chosen: ChosenHostId?): Pair<Int, List<PeerId>> {
            val fabric = InMemoryRoomFabric(backgroundScope, StandardTestDispatcher(testScheduler))
            val keys = SlowSigner(fakeKeyStore(HOST_DEVICE))
            hosting(fabric.serverLoom.weave(Rendezvous.New(Pattern(ROOM), chosen)), keys)
            val joiner = joining(fabric.clientLoom(bob, Random(1)).join(InMemoryTag(ROOM)))
            advanceTimeBy(1.seconds)
            runCurrent()
            return keys.challenges to joiner.roster.value.map { it.id }
        }
        val renamed = join(ChosenHostId(PeerId("chosen"), ChosenHostId.OldClients.TellNothing))
        val plain = join(null)
        assertAll(
            { assertEquals(2, renamed.first, "rig: the hub's new id drew a second copy of the Hello") },
            { assertEquals(listOf(PeerId("chosen")), renamed.second, "and the joiner is in") },
            { assertEquals(1 to listOf(PeerId("server")), plain, "control: a hub that keeps its id is greeted once") },
        )
    }

    /** A host store whose key takes a while over the first challenge it signs, and longer over each `Welcome`. */
    private class SlowSigner(private val inner: DeviceKeyStore) : DeviceKeyStore by inner {
        var challenges = 0

        override suspend fun deviceKey(): DeviceKey {
            val key = inner.deviceKey()
            return object : DeviceKey {
                override val id: DidKey = key.id

                override suspend fun sign(message: ByteArray): ByteArray {
                    val statement = message.decodeToString()
                    if ("kuilt/challenge" in statement && ++challenges == 1) delay(50.milliseconds)
                    if ("kuilt/welcome" in statement) delay(100.milliseconds)
                    return key.sign(message)
                }
            }
        }
    }

    private companion object {
        const val ROOM = "table-7"
    }
}
