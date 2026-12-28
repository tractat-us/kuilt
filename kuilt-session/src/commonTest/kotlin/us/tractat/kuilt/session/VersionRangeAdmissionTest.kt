@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.EchoedTarget
import us.tractat.kuilt.identity.VersionRange
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HelloWireForm
import us.tractat.kuilt.session.admit.ProtocolVersion
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A joiner says which versions it speaks, and the host signs what it heard (#4572): who is let in, who is
 * refused by name, and what somebody on the path gains by writing another range (nothing). The rule is in
 * `docs/architecture/session.md`, *The version range at admission*.
 *
 * Every range here is written from [ProtocolVersion.SUPPORTED], so a step of the version line changes none.
 */
class VersionRangeAdmissionTest {
    private val bob = PeerId("bob")
    private val device = fakeDeviceKey(1)

    private val oldest = ProtocolVersion.SUPPORTED.oldest
    private val newest = ProtocolVersion.SUPPORTED.newest

    // ── Who the host lets in ─────────────────────────────────────────────────

    /** Ranges that share one number are enough, and the challenge signs the range the Hello stated and the host's own. */
    @Test
    fun rangesThatMeetWithoutBeingEqualAreAdmitted() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val meeting = listOf(
            VersionRange(oldest - 1, newest + 1),
            VersionRange(oldest - 1, oldest),
            VersionRange(newest, newest + 1),
        )
        val outcomes = meeting.associateWith { stated ->
            val host = rawHost(setOf(bob))
            host.say(bob, host.hello("Bob", device.id, nonce = 1).stating(stated))
            val challenge = assertNotNull(host.challengesTo(bob).singleOrNull(), "rig: $stated drew a challenge")
            host.say(bob, host.proof(challenge, device, bob))
            challenge to host.room.roster.value.map { it.id }
        }
        assertAll(
            *outcomes.flatMap { (stated, outcome) ->
                val (challenge, roster) = outcome
                listOf(
                    { assertTrue(stated != ProtocolVersion.SUPPORTED, "rig: $stated is not the host's own range") },
                    { assertEquals(stated, challenge.joinerVersions, "what the host heard") },
                    { assertEquals(ProtocolVersion.SUPPORTED, challenge.hostVersions, "what the host speaks") },
                    { assertEquals(listOf(bob), roster, "$stated is let in") },
                )
            }.toTypedArray(),
        )
    }

    /** No number in common, or none that can be read as a range: refused by name, and never challenged. */
    @Test
    fun aRangeThatDoesNotMeetTheHostsIsRefusedByName() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val refused = mapOf(
            "wholly below" to (oldest - 2 to oldest - 1),
            "wholly above" to (newest + 1 to newest + 2),
            "one number" to (null to newest),
            "the oldest alone" to (oldest to null),
            "upside down" to (newest + 1 to oldest - 1),
        )
        val outcomes = refused.mapValues { (_, stated) ->
            val host = rawHost(setOf(bob))
            host.say(bob, host.hello("Bob", device.id, nonce = 1).copy(oldestVersion = stated.first, protocolVersion = stated.second))
            Triple(host.rejectsTo(bob).map { it.code }, host.challengesTo(bob).size, host.room.roster.value.size)
        }
        assertAll(
            *outcomes.map { (name, outcome) ->
                { assertEquals(Triple(listOf<RejectCode>(RejectCode.ProtocolMismatch), 0, 0), outcome, "$name: the refusals, challenges and members") }
            }.toTypedArray(),
        )
    }

    // ── Somebody on the path writes another range ────────────────────────────

    /** A real host and a real joiner, with [rewrite] on the path between them. Who each lists at the end. */
    private inner class Path(private val test: TestScope, rewrite: (Switchboard.Frame) -> AdmitMessage) {
        val board = Switchboard(setOf(KEY_SEAT_HOST, bob)).also { it.rewrite = rewrite }

        suspend fun met(): Pair<Set<PeerId>, Set<PeerId>> {
            val host = test.boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host)
            val joiner = test.boardRoom(board, bob, fakeKeyStore(1), SessionRole.Joiner)
            test.testScheduler.runCurrent()
            return host.ids() to joiner.ids()
        }

        val challenged: Boolean get() = board.delivered(KEY_SEAT_HOST, bob).any { it is AdmitMessage.Challenge }
    }

    private val nobody = emptySet<PeerId>() to emptySet<PeerId>()

    /**
     * The Hello travels unsigned, so its range can be written over. The host signs the range it heard, and
     * the joiner answers only a challenge that repeats the one it stated: neither lists the other.
     */
    @Test
    fun aHelloRangeRewrittenOnThePathDoesNotGetIn() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rewritten = listOf(
            VersionRange(oldest, newest + 1),
            VersionRange(oldest - 1, newest),
            VersionRange(oldest - 1, oldest),
            VersionRange(newest, newest + 1),
        )
        val outcomes = rewritten.associateWith { other ->
            Path(this) { frame -> (frame.message as? AdmitMessage.Hello)?.stating(other) ?: frame.message }.let { it.met() to it.challenged }
        }
        val untouched = Path(this) { it.message }.met()
        assertAll(
            *outcomes.flatMap { (other, outcome) ->
                listOf(
                    { assertTrue(outcome.second, "rig: the host took $other and challenged it") },
                    { assertEquals(nobody, outcome.first, "$other in place of ${ProtocolVersion.SUPPORTED}") },
                )
            }.toTypedArray(),
            { assertEquals(setOf(bob) to setOf(KEY_SEAT_HOST), untouched, "control: with nobody on the path they meet") },
        )
    }

    /** The host's own range is inside its signature: written over, the challenge is nobody's. */
    @Test
    fun aHostRangeRewrittenOnThePathDoesNotGetIn() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val outcomes = listOf(VersionRange(oldest, newest + 1), VersionRange(oldest - 1, newest)).associateWith { other ->
            Path(this) { frame ->
                (frame.message as? AdmitMessage.Challenge)?.let { AdmitMessage.Challenge(it.statement.withHostVersions(other)) } ?: frame.message
            }.let { it.met() to it.board.delivered(KEY_SEAT_HOST, bob).filterIsInstance<AdmitMessage.Challenge>().map { c -> Challenge.decode(c.statement)?.hostVersions } }
        }
        assertAll(
            *outcomes.flatMap { (other, outcome) ->
                listOf(
                    { assertEquals(listOf<VersionRange?>(other), outcome.second.distinct(), "rig: the challenge arrives saying $other") },
                    { assertEquals(nobody, outcome.first, "$other in place of ${ProtocolVersion.SUPPORTED}") },
                )
            }.toTypedArray(),
        )
    }

    /**
     * The best the path can do is to rewrite the Hello and then repair the challenge, which takes signing it
     * anew with a key of its own. The joiner answers that one, naming the key it answered, and the host
     * refuses a proof for a key that is not its own.
     */
    @Test
    fun aChallengeRepairedUnderAnotherKeyDoesNotGetIn() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val mallory = fakeDeviceKey(66)
        val board = Switchboard(setOf(KEY_SEAT_HOST, bob))
        board.rewrite = { frame -> (frame.message as? AdmitMessage.Hello)?.stating(VersionRange(oldest - 1, newest)) ?: frame.message }
        board.swallow = { it.from == KEY_SEAT_HOST && it.message is AdmitMessage.Challenge }
        val host = boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host)
        val joiner = boardRoom(board, bob, fakeKeyStore(1), SessionRole.Joiner)
        testScheduler.runCurrent()
        val real = assertNotNull(
            board.sent(KEY_SEAT_HOST, bob).filterIsInstance<AdmitMessage.Challenge>().singleOrNull()?.let { Challenge.decode(it.statement) },
            "rig: the host challenged the rewritten Hello",
        )
        val repaired = Challenge.signV3(
            mallory, null, real.roomId, real.targetRoom?.let(EchoedTarget::ofOrNull), ProtocolVersion.SUPPORTED, real.hostVersions,
            real.hostPeerId, real.joinerPeerId, real.joinerNonce, real.hostNonce,
        )
        board.swallow = { false }
        board.inject(KEY_SEAT_HOST, bob, AdmitMessage.Challenge(repaired.wire))
        testScheduler.runCurrent()
        assertAll(
            { assertEquals(1, board.delivered(bob, KEY_SEAT_HOST).filterIsInstance<AdmitMessage.Proof>().size, "rig: the joiner answers the repaired challenge") },
            { assertEquals(emptySet(), host.ids(), "the host seats nobody") },
            { assertEquals(emptySet(), joiner.ids(), "the joiner lists nobody") },
        )
    }

    // ── What a change from the floor on may not be ───────────────────────────

    /**
     * A new kind of frame, with a first byte this build does not know, from a member: it is handed to the app
     * as the app's own. So a build may not send one to a member that does not say it knows it. The control is
     * a new message of a kind it does know the byte of, which is dropped.
     */
    @Test
    fun aFrameWithAnUnknownFirstByteReachesTheAppAsAppData() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val unknown = byteArrayOf(0x71, 1, 2, 3)
        val unknownAdmit = byteArrayOf(RoomFramePrefix.Admit.byte, 1, 2, 3)
        assertTrue(RoomFramePrefix.entries.none { it.matches(unknown) }, "rig: no kind of room frame has this first byte")
        val host = rawHost(setOf(bob))
        val toTheApp = mutableListOf<RoomFrame>()
        backgroundScope.launch { host.room.incoming.collect { toTheApp += it } }
        host.admit(bob, device, nonce = 1)

        host.seam.deliver(bob, unknownAdmit)
        host.seam.deliver(bob, unknown)
        testScheduler.runCurrent()

        assertAll(
            { assertEquals(listOf(bob), toTheApp.map { it.sender }, "one frame reaches the app") },
            { assertContentEquals(unknown, toTheApp.singleOrNull()?.payload, "and it is the one of the unknown kind") },
        )
    }

    private fun Room.ids(): Set<PeerId> = roster.value.map { it.id }.toSet()

    @OptIn(HelloWireForm::class)
    private fun AdmitMessage.Hello.stating(versions: VersionRange) = copy(protocolVersion = versions.newest, oldestVersion = versions.oldest)

    /** This challenge with its last field, the host's range, written over, and its signature left as it was. */
    private fun ByteArray.withHostVersions(versions: VersionRange): ByteArray {
        fun int32(n: Int) = ByteArray(4) { (n ushr (24 - 8 * it)).toByte() }
        val signature = 64
        return copyOfRange(0, size - signature - 8) + int32(versions.oldest) + int32(versions.newest) + copyOfRange(size - signature, size)
    }
}
