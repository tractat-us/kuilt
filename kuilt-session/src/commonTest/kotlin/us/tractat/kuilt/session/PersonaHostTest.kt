@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.HostWelcome
import us.tractat.kuilt.identity.Inception
import us.tractat.kuilt.identity.PersonaDeviceKey
import us.tractat.kuilt.identity.PersonaGraph
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.merge
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import kotlinx.coroutines.flow.filterIsInstance
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.KeyAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Instant

/**
 * A host proves its persona in the `Welcome` (personas Task 5.3).
 *
 * The host signs the direct `Welcome` with the key that signed its challenge, over the room, both
 * keys, both personas and both nonces (ProVerif finding F3), and shows its own persona statements
 * beside it, only once the joiner's proof has verified, so a `Hello` never gets a graph back. A
 * joiner refuses a `Welcome` that key did not sign before it reads the statements, and trusts the
 * statements only as a host trusts a joiner's (spec Decided 32). The host refuses a proof naming
 * another host persona than its own (F1), and its persona reaches every member's roster.
 */
class PersonaHostTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())
    private val bob = PeerId("bob")

    // ── What the host sends ───────────────────────────────────────────────────

    /**
     * A persona host answers a `Hello` with its challenge alone, and a proof that fails with a refusal
     * alone: neither carries a statement. The control is a joiner whose proof verifies, whose direct
     * `Welcome` does carry the host's statements.
     */
    @Test
    fun helloGetsNoGraphBack() = runTest {
        val (_, stored, actAs) = personaHost(fakeKeyStore(HOST_DEVICE))
        val host = rawHost(joiners = setOf(bob, CAROL, DAVE), actAs = actAs)
        host.say(bob, host.hello("bob", TEST_KEY_A, nonce = 1))
        host.say(CAROL, host.hello("carol", TEST_KEY_B, nonce = 2))
        val carolsChallenge = assertNotNull(host.challengesTo(CAROL).singleOrNull(), "rig: Carol's Hello drew a challenge")
        // Signed by another key than her Hello named: refused.
        host.say(CAROL, host.proof(carolsChallenge, TEST_DEVICE_A, CAROL))
        host.admit(DAVE, TEST_DEVICE_B, nonce = 3)
        val toDave = host.sentTo(DAVE).filterIsInstance<AdmitMessage.Welcome>().single { it.assignedPeerId == DAVE.value }
        assertAll(
            { assertEquals(listOf("Challenge"), host.sentTo(bob).map { it::class.simpleName }, "a Hello alone draws the challenge and nothing else") },
            { assertEquals(listOf("Challenge", "Reject"), host.sentTo(CAROL).map { it::class.simpleName }, "a proof that fails draws a refusal and nothing else") },
            { assertEquals(listOf<RejectCode>(RejectCode.BadProof), host.rejectsTo(CAROL).map { it.code }, "rig: refused as a bad proof") },
            { assertTrue(toDave.hostPersonaStatements.isNotEmpty(), "control: a proof that verifies draws the host's statements") },
            { assertEquals(stored.id, host.challengesTo(bob).single().hostPersona, "rig: the host challenges as its persona") },
        )
        host.room.leave()
    }

    /**
     * The direct `Welcome` to a joiner whose proof verified carries the host's signature over the
     * exchange, by the key that signed the challenge, and the statements that prove that key valid
     * for the host's persona now. The rest of the burst carries neither.
     */
    @Test
    fun welcomeCarriesTheHostProofAfterTheJoinersProofVerifies() = runTest {
        val store = fakeKeyStore(HOST_DEVICE)
        val (personas, stored, actAs) = personaHost(store)
        val host = rawHost(joiners = setOf(bob, CAROL), actAs = actAs)
        host.admit(CAROL, TEST_DEVICE_B, nonce = 1)
        val challenge = host.admit(bob, TEST_DEVICE_A, nonce = 2)
        val burst = host.sentTo(bob).filterIsInstance<AdmitMessage.Welcome>()
        val direct = burst.single { it.assignedPeerId == bob.value }
        val signed = assertNotNull(direct.hostWelcome?.let(HostWelcome::decode), "the direct Welcome carries a signed welcome that decodes")
        val signedByHost = signed.isSignedByHost(store.keyScheme)
        val proven = judged(direct.hostPersonaStatements, stored.id, stored.key.id, store)
        assertAll(
            { assertEquals(KEY_SEAT_ROOM.value, signed.roomId, "it names the room") },
            { assertEquals(challenge.hostKey, signed.hostKey, "and the key that signed the challenge") },
            { assertEquals(stored.key.id, signed.hostKey, "rig: the persona's key") },
            { assertEquals(TEST_KEY_A, signed.joinerKey, "and the joiner's key") },
            { assertEquals(stored.id, signed.hostPersona, "the host's persona") },
            { assertNull(signed.joinerPersona, "and no joiner persona: Bob joined as his device") },
            { assertEquals(challenge.joinerNonce.toHexString(), signed.joinerNonce.toHexString(), "both nonces: the Hello's") },
            { assertEquals(challenge.hostNonce.toHexString(), signed.hostNonce.toHexString(), "and the challenge's") },
            { assertTrue(signedByHost, "signed by the challenge key") },
            { assertTrue(proven, "the statements beside it hold that key valid for the persona") },
            { assertTrue(burst.filter { it !== direct }.all { it.hostWelcome == null && it.hostPersonaStatements.isEmpty() }, "the rest of the burst carries neither") },
            { assertTrue(burst.size >= 3, "rig: the burst also held Carol's Welcome and the host's intro") },
            { assertTrue(personas.graph(stored.id) != null, "rig: the host's store holds its persona") },
            { assertEquals(stored.id.value, burst.single { it.assignedPeerId == KEY_SEAT_HOST.value }.persona, "the host's intro names its persona") },
        )
        host.room.leave()
    }

    /**
     * A host that cannot sign the version-1 `Welcome` a v12 joiner reads refuses the joiner
     * retryably, with [RejectCode.HostFailed], before it seats it, as it does a challenge it cannot
     * sign: nobody is seated, and the joiner is sent no `Welcome` it would have to refuse. The
     * control's signer works.
     */
    @Test
    fun aWelcomeTheHostCannotSignRefusesBeforeSeating() = runTest {
        val (fired, heard, seated) = answeredWelcome(fails = true, joinerVersion = 12)
        val (controlFired, controlHeard, controlSeated) = answeredWelcome(fails = false, joinerVersion = 12)
        val reject = heard.singleOrNull() as? AdmitMessage.Reject
        assertAll(
            { assertEquals(1, fired, "rig: the host was asked to sign the Welcome once") },
            { assertEquals(RejectCode.HostFailed, reject?.code, "the joiner hears one retryable refusal: $heard") },
            { assertEquals("host-failed: the host could not sign its Welcome", reject?.reason, "from the Welcome's signing") },
            { assertNull(seated, "and nobody is seated") },
            { assertEquals(1, controlFired, "rig: the control signed its Welcome once") },
            { assertNotNull(controlSeated, "control: a host that can sign seats the joiner") },
            { assertNotNull(controlHeard.filterIsInstance<AdmitMessage.Welcome>().singleOrNull { it.assignedPeerId == bob.value }?.hostWelcome, "control: on a signed Welcome") },
        )
    }

    /**
     * Version 2 signs what only seating decides (spec § A9), so a v13 joiner's `Welcome` is signed
     * after it is seated. A host that cannot sign it sends none of the burst, releases the seat it had
     * just announced, and refuses the joiner with a retryable [RejectCode.HostFailed] answering its
     * Hello, as a v12 joiner is refused before seating. A joiner says its first Hello once, so an
     * unanswered one would end its join for good. The control's signer works, and its `Welcome` is
     * signed as version 2.
     */
    @Test
    fun aVersionTwoWelcomeTheHostCannotSignIsRefusedRetryably() = runTest {
        val (fired, heard, seated) = answeredWelcome(fails = true, joinerVersion = 13)
        val (controlFired, controlHeard, controlSeated) = answeredWelcome(fails = false, joinerVersion = 13)
        val controlSigned = controlHeard.filterIsInstance<AdmitMessage.Welcome>().singleOrNull { it.assignedPeerId == bob.value }?.hostWelcome
        val refused = heard.filterIsInstance<AdmitMessage.Reject>().singleOrNull()
        assertAll(
            { assertEquals(1, fired, "rig: the host was asked to sign the Welcome once") },
            { assertNull(seated, "the seat it had just announced is released") },
            { assertEquals(RejectCode.HostFailed, refused?.code, "and the joiner is refused: $heard") },
            { assertTrue(refused?.code?.retryable == true, "retryably") },
            { assertTrue(heard.none { it is AdmitMessage.Welcome }, "with no Welcome of the burst sent: $heard") },
            { assertEquals(1, controlFired, "rig: the control signed its Welcome once") },
            { assertNotNull(controlSeated, "control: seated") },
            { assertEquals(2, controlSigned?.let { HostWelcome.decode(it) }?.version, "control: on a version-2 signed Welcome") },
        )
    }

    /**
     * The same failure seen by a real v13 joiner, beside a member admitted before it. The joiner ends
     * `AdmissionFailed(Rejected(HostFailed))`, retryable, rather than waiting out its deadline on a
     * Hello it says only once (`TimedOut`, terminal). The member already in the room holds no seat for
     * it once the host has released it. Before the fix the joiner timed out while every roster kept it.
     */
    @Test
    fun aRealJoinerWhoseWelcomeCannotBeSignedIsRefusedRetryably() = runTest {
        var welcomes = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { op ->
            // The first Welcome, the member's, signs; every one after fails.
            if (op is FakeKeyOperation.Sign && "kuilt/welcome" in op.message.decodeToString() && welcomes++ >= 1) error("the platform provider failed")
        }
        val loom = InMemoryLoom()
        val host = SeamRoomFactory(loom, backgroundScope, virtualClock(), fakeKeyStore(HOST_DEVICE, scheme), actAs = { ActAs.Device }, deviceId = { "device-$HOST_DEVICE" }, admitTimeout = KEY_SEAT_ADMIT_TIMEOUT)
            .host(Pattern("room"), memberName = "Host", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        val carol = SeamRoomFactory(loom, backgroundScope, virtualClock(), fakeKeyStore(2), actAs = { ActAs.Device }, deviceId = { "device-2" }, admitTimeout = KEY_SEAT_ADMIT_TIMEOUT)
            .join(InMemoryTag("room"), memberName = "Carol")
        host.roster.first { roster -> roster.any { it.identity.displayName == "Carol" } }
        val bob = SeamRoomFactory(loom, backgroundScope, virtualClock(), fakeKeyStore(1), actAs = { ActAs.Device }, deviceId = { "device-1" }, admitTimeout = KEY_SEAT_ADMIT_TIMEOUT)
            .join(InMemoryTag("room"), memberName = "Bob")
        val failed = bob.events.filterIsInstance<MembershipEvent.AdmissionFailed>().first()
        runCurrent()
        val code = (failed.reason as? AdmissionFailure.Rejected)?.code
        assertAll(
            { assertEquals(2, welcomes, "rig: the member's Welcome signed, and the joiner's failed") },
            { assertEquals(RejectCode.HostFailed, code, "the joiner is refused for the host's failure: $failed") },
            { assertTrue(code?.retryable == true, "retryably") },
            { assertEquals(listOf("Carol"), host.roster.value.map { it.identity.displayName }, "the host holds no seat for it") },
            { assertTrue(carol.roster.value.none { it.identity.displayName == "Bob" }, "nor does the member: ${carol.roster.value}") },
        )
        bob.leave()
        carol.leave()
        host.leave()
    }

    /**
     * What a joiner declaring [joinerVersion] hears from a host whose `Welcome` signer [fails], once its
     * proof is in: how many times the host was asked to sign a Welcome, every frame but the challenge,
     * and its seat.
     */
    private suspend fun TestScope.answeredWelcome(fails: Boolean, joinerVersion: Int): Triple<Int, List<AdmitMessage>, Member?> {
        var fired = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { op ->
            if (op is FakeKeyOperation.Sign && "kuilt/welcome" in op.message.decodeToString()) {
                fired++
                if (fails) error("the platform provider failed")
            }
        }
        val host = rawHost(joiners = setOf(bob), store = fakeKeyStore(HOST_DEVICE, scheme))
        host.say(bob, host.hello("bob", TEST_DEVICE_A.id, nonce = 1).copy(protocolVersion = joinerVersion))
        val challenge = assertNotNull(host.challengesTo(bob).singleOrNull(), "rig: the Hello drew a challenge")
        host.say(bob, host.proof(challenge, TEST_DEVICE_A, bob))
        return Triple(fired, host.sentTo(bob).filter { it !is AdmitMessage.Challenge }, host.member(bob)).also { host.room.leave() }
    }

    /**
     * F1: a host acting as persona P refuses a proof that names another host persona, or none, since
     * a thief with the host's key could otherwise show the joiner one persona while the host admits it
     * as another. The control names P.
     */
    @Test
    fun proofNamingAnotherHostPersonaIsRefused() = runTest {
        val (personas, _, actAs) = personaHost(fakeKeyStore(HOST_DEVICE))
        val other = personas.mint(Random(9))
        val host = rawHost(joiners = setOf(bob, CAROL, DAVE), actAs = actAs)
        host.knockNaming(bob, TEST_DEVICE_A, nonce = 1) { other.id }
        host.knockNaming(DAVE, TEST_DEVICE_A, nonce = 2) { null }
        val challenge = host.knockNaming(CAROL, TEST_DEVICE_B, nonce = 3) { it.hostPersona }
        assertAll(
            { assertEquals(listOf<RejectCode>(RejectCode.BadProof), host.rejectsTo(bob).map { it.code }, "a proof naming another host persona is refused") },
            { assertEquals(listOf<RejectCode>(RejectCode.BadProof), host.rejectsTo(DAVE).map { it.code }, "and one naming none") },
            { assertNull(host.member(bob), "and seated nowhere") },
            { assertNotNull(challenge.hostPersona, "rig: the challenge named the host's persona") },
            { assertNotNull(host.member(CAROL), "control: a proof naming the persona the host challenged as is admitted") },
        )
        host.room.leave()
    }

    // ── What the joiner accepts ───────────────────────────────────────────────

    /**
     * F3: after a version-2 challenge, a joiner refuses a direct `Welcome` the challenge key did not
     * sign: one with no signature (today's Welcome), one signed by another key, and one whose signature
     * was tampered with. The control is signed by the challenge key. A version-1 exchange, whose
     * unsigned Welcome a device joiner took until protocol 17, admits nobody: its challenge goes
     * unanswered (personas Task 10.1).
     */
    @Test
    fun joinerRefusesAWelcomeNotSignedByTheChallengeKey() = runTest {
        val host = TEST_DEVICE_B
        val unsigned = handHost().apply { welcome(challenge(host), signed = null) }
        val otherKey = handHost().apply { val c = challenge(host); welcome(c, signed = sign(TEST_DEVICE_A, c)) }
        val tampered = handHost().apply {
            val c = challenge(host)
            welcome(c, signed = sign(host, c).let { it.copyOf().also { w -> w[w.lastIndex] = (w[w.lastIndex] + 1).toByte() } })
        }
        val honest = handHost().apply { val c = challenge(host); welcome(c, signed = sign(host, c)) }
        val versionOne = handHost().apply { versionOneExchange(host) }
        assertAll(
            { assertEquals(false, unsigned.admitted(), "an unsigned Welcome after a version-2 challenge admits nobody") },
            { assertEquals(false, otherKey.admitted(), "nor one signed by another key") },
            { assertEquals(false, tampered.admitted(), "nor one whose signature was tampered with") },
            { assertEquals(true, honest.admitted(), "control: signed by the challenge key, it admits") },
            { assertEquals(0, versionOne.proofs(), "a version-1 challenge is not answered (personas Task 10.1)") },
            { assertEquals(false, versionOne.admitted(), "and the unsigned Welcome after it admits nobody") },
        )
        listOf(unsigned, otherKey, tampered, honest, versionOne).forEach { it.room.leave() }
    }

    /**
     * F3, field by field: a `Welcome` the challenge key did sign, but over another exchange than the
     * one this joiner answered, admits nobody. Each arm changes one signed field: the room, the host's
     * persona, the joiner's key, the joiner's persona, either nonce. The `otherKey` arm above covers
     * the host key. The control signs the exchange as it was.
     */
    @Test
    fun joinerRefusesAWelcomeSignedOverAnotherExchange() = runTest {
        val host = TEST_DEVICE_B
        val stranger = mint(fakeKeyStore(50), seed = 5).second.id
        val otherNonce = ByteArray(Challenge.NONCE_SIZE) { 9 }
        val arms: List<Pair<String, suspend HandHost.(Challenge) -> ByteArray>> = listOf(
            "another room" to { c -> signedV2(host, "room-elsewhere", joinerKey, null, null, c.joinerNonce, c.hostNonce).wire },
            "another host persona" to { c -> signedV2(host, c.roomId, joinerKey, stranger, null, c.joinerNonce, c.hostNonce).wire },
            "another joiner key" to { c -> signedV2(host, c.roomId, TEST_KEY_A, null, null, c.joinerNonce, c.hostNonce).wire },
            "another joiner persona" to { c -> signedV2(host, c.roomId, joinerKey, null, stranger, c.joinerNonce, c.hostNonce).wire },
            "another Hello's nonce" to { c -> signedV2(host, c.roomId, joinerKey, null, null, otherNonce, c.hostNonce).wire },
            "another challenge's nonce" to { c -> signedV2(host, c.roomId, joinerKey, null, null, c.joinerNonce, otherNonce).wire },
            "control: this exchange" to { c -> signedV2(host, c.roomId, joinerKey, null, null, c.joinerNonce, c.hostNonce).wire },
        )
        val admitted = arms.map { (name, signed) ->
            val hand = handHost()
            assertTrue(hand.joinerKey != TEST_KEY_A, "rig: the joiner's own key is not the other one")
            val c = hand.challenge(host)
            hand.welcome(c, signed = hand.signed(c))
            name to hand.admitted().also { hand.room.leave() }
        }
        assertEquals(
            arms.map { (name, _) -> name to name.startsWith("control") },
            admitted,
            "only the Welcome signed over this exchange admits",
        )
    }

    /**
     * The host persona the `Welcome` signs must be the one its challenge named. A host that challenged
     * as its device cannot claim a persona in its `Welcome`, even with statements that hold its key
     * valid for it, and one that challenged as a persona cannot drop it there. The control names the
     * same persona in both.
     */
    @Test
    fun joinerRefusesAWelcomeNamingAnotherHostPersonaThanItsChallenge() = runTest {
        val (personas, stored, _) = personaHost(fakeKeyStore(HOST_DEVICE))
        val proof = proofOf(personas, stored)
        val claimed = handHost().apply {
            val c = challenge(stored.key, hostPersona = null)
            welcome(c, signed = sign(stored.key, c, hostPersona = stored.id), statements = proof)
        }
        val dropped = handHost().apply {
            val c = challenge(stored.key, hostPersona = stored.id)
            welcome(c, signed = sign(stored.key, c, hostPersona = null))
        }
        val control = personaWelcomed(stored, proof)
        assertAll(
            { assertEquals(false, claimed.admitted(), "a device challenge, then a persona in the Welcome, admits nobody") },
            { assertEquals(false, dropped.admitted(), "nor a persona challenge, then none in the Welcome") },
            { assertEquals(true, control.admitted(), "control: the persona the challenge named admits") },
        )
        listOf(claimed, dropped, control).forEach { it.room.leave() }
    }

    /**
     * An exchange admits once. After the host's `Welcome` admitted a Hello, a second direct `Welcome`
     * for that Hello, the same signed one with a heavy statement list beside it, is refused before any
     * of it is read: it costs not one signature check. So it does when the host's own challenge is
     * replayed first: the joiner does not answer it again, so the replay cannot make the exchange new.
     * The control is the first `Welcome`, which did cost checks.
     */
    @Test
    fun aSecondWelcomeForOneHelloIsRefusedUnread() = runTest {
        val (personas, stored, _) = personaHost(fakeKeyStore(HOST_DEVICE))
        class Cost(val admitted: Boolean, val first: Int, val replayedChallenge: Int, val second: Int, val proofs: Int)
        suspend fun secondWelcome(replayChallenge: Boolean): Cost {
            var verifies = 0
            val hand = handHost(fakeKeyStore(41, FakeKeyScheme(Random(41)) { if (it is FakeKeyOperation.Verify) verifies++ }))
            val c = hand.challenge(stored.key, hostPersona = stored.id)
            val signed = hand.sign(stored.key, c, hostPersona = stored.id)
            val before = verifies
            hand.welcome(c, signed = signed, statements = proofOf(personas, stored))
            val first = verifies - before
            val admitted = hand.admitted()
            val beforeReplay = verifies
            if (replayChallenge) hand.replay(c)
            val replayed = verifies - beforeReplay
            val beforeSecond = verifies
            hand.welcome(c, signed = signed, statements = List(64) { ByteArray(4 * 1024) { 1 } }, intro = false)
            return Cost(admitted, first, replayed, verifies - beforeSecond, hand.proofs()).also { hand.room.leave() }
        }
        val plain = secondWelcome(replayChallenge = false)
        val afterReplay = secondWelcome(replayChallenge = true)
        assertAll(
            { assertTrue(plain.admitted && afterReplay.admitted, "rig: the first Welcome admitted the Hello") },
            { assertTrue(plain.first > 0, "control: the first Welcome cost signature checks (${plain.first})") },
            { assertEquals(0, plain.second, "the second Welcome for that Hello cost none") },
            { assertTrue(afterReplay.replayedChallenge > 0, "rig: the replayed challenge reached the joiner's check (${afterReplay.replayedChallenge})") },
            { assertEquals(1, afterReplay.proofs, "the joiner did not answer the replayed challenge") },
            { assertEquals(0, afterReplay.second, "and the second Welcome after it cost none") },
        )
    }

    /**
     * [KeyAdmission.checkWelcome] on its own ties the signed joiner nonce to both the challenge it
     * answers and the nonce the `Welcome` answers, which travels unsigned beside it. A `Welcome` whose
     * unsigned answer was swapped is refused, and so is one signed over another Hello though its answer
     * matches the signature. The control is the exchange as it was.
     */
    @Test
    fun checkWelcomeTiesTheSignedNonceToTheChallengeAndTheAnswer() = runTest {
        val scheme = fakeKeyStore(HOST_DEVICE).keyScheme
        val joiner = fakeKeyStore(41).deviceKey().id
        val nonce = ByteArray(Challenge.NONCE_SIZE) { 3 }
        val other = ByteArray(Challenge.NONCE_SIZE) { 9 }
        val hostNonce = ByteArray(Challenge.NONCE_SIZE) { 7 }
        val challenge = Challenge.signV2(TEST_DEVICE_B, null, KEY_SEAT_ROOM.value, null, KEY_SEAT_HOST.value, bob.value, nonce, hostNonce)
        suspend fun signedOver(joinerNonce: ByteArray) = signedV2(TEST_DEVICE_B, KEY_SEAT_ROOM.value, joiner, null, null, joinerNonce, hostNonce, membership = null).wire
        suspend fun verdict(answers: ByteArray, signed: ByteArray) =
            KeyAdmission.checkWelcome(AdmitMessage.Welcome(bob.value, "Bob", "s", joiner, roomId = KEY_SEAT_ROOM.value, answers = answers, hostWelcome = signed), challenge, joiner, null, scheme)
        val swapped = verdict(answers = other, signed = signedOver(nonce))
        val elsewhere = verdict(answers = other, signed = signedOver(other))
        val honest = verdict(answers = nonce, signed = signedOver(nonce))
        assertAll(
            { assertEquals("it answers another Hello than it signs", (swapped as? KeyAdmission.WelcomeVerdict.Refused)?.reason, "a swapped answer is refused") },
            { assertEquals("it answers another Hello", (elsewhere as? KeyAdmission.WelcomeVerdict.Refused)?.reason, "and one signed over another Hello") },
            { assertIs<KeyAdmission.WelcomeVerdict.Accepted>(honest, "control: the exchange as it was") },
        )
    }

    /**
     * F3's order: the joiner checks the signature before it reads one host statement. A `Welcome` whose
     * signature was tampered with, carrying statements past the ceiling, is refused for its signature,
     * not for its statements. The control carries the same statements under a sound signature, and is
     * refused for them.
     */
    @Test
    fun theSignatureIsCheckedBeforeTheHostStatementsAreRead() = runTest {
        val store = fakeKeyStore(HOST_DEVICE)
        val (_, stored, _) = personaHost(store)
        val joiner = fakeKeyStore(41).deviceKey().id
        val joinerNonce = ByteArray(Challenge.NONCE_SIZE) { 3 }
        val hostNonce = ByteArray(Challenge.NONCE_SIZE) { 7 }
        val challenge = Challenge.signV2(stored.key, stored.id, KEY_SEAT_ROOM.value, null, KEY_SEAT_HOST.value, bob.value, joinerNonce, hostNonce)
        val sound = signedV2(stored.key, KEY_SEAT_ROOM.value, joiner, stored.id, null, joinerNonce, hostNonce, membership = null).wire
        val tampered = sound.copyOf().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }
        val oversized = listOf(ByteArray(KeyAdmission.MAX_PERSONA_PROOF_BYTES + 1))
        fun welcome(signed: ByteArray) = AdmitMessage.Welcome(bob.value, "Bob", "s", joiner, roomId = KEY_SEAT_ROOM.value, answers = joinerNonce, hostWelcome = signed, hostPersonaStatements = oversized)
        val forged = KeyAdmission.checkWelcome(welcome(tampered), challenge, joiner, null, store.keyScheme)
        val honest = KeyAdmission.checkWelcome(welcome(sound), challenge, joiner, null, store.keyScheme)
        assertAll(
            { assertEquals("the challenge key did not sign it", assertIs<KeyAdmission.WelcomeVerdict.Refused>(forged).reason, "the forgery is refused for its signature") },
            { assertTrue(assertIs<KeyAdmission.WelcomeVerdict.Refused>(honest).reason.contains("bytes"), "control: under a sound signature the same statements are refused for their size") },
        )
    }

    /**
     * The joiner's roster shows the persona the host's signed `Welcome` proved, never the one its
     * unsigned intro names. A host acting as its device whose intro names a persona is seen with none;
     * the control, a host that proved its persona, is seen with it.
     */
    @Test
    fun theHostsRosterEntryCarriesTheProvenPersona() = runTest {
        val store = fakeKeyStore(HOST_DEVICE)
        val (personas, stored, _) = personaHost(store)
        val claimed = handHost().apply {
            val c = challenge(TEST_DEVICE_B)
            welcome(c, signed = sign(TEST_DEVICE_B, c), introPersona = stored.id)
        }
        val proven = personaWelcomed(stored, proofOf(personas, stored))
        val seen = listOf(claimed, proven).map { hand ->
            assertTrue(hand.admitted(), "rig: admitted")
            hand.room.roster.value.single { it.id == KEY_SEAT_HOST }.persona.also { hand.room.leave() }
        }
        assertEquals(listOf(null, stored.id), seen, "only the persona the signed Welcome proved reaches the roster")
    }

    /**
     * A host acting as a persona whose statements do not hold the challenge key valid for it is
     * refused, as a host refuses such a joiner: its laptop key, endorsed into the persona, shown with
     * the inception alone, or with nothing. The control shows the whole minimal proof.
     */
    @Test
    fun joinerRefusesAWelcomeWhoseProofDoesNotShowTheChallengeKeyValid() = runTest {
        val fixture = laptopEndorsed()
        val whole = proofOf(fixture.personas, fixture.persona, key = fixture.laptop)
        val inceptionOnly = whole.filter { PersonaStatement.decode(it) is Inception }
        val arms = listOf(inceptionOnly, emptyList(), whole).map { statements ->
            handHost().apply {
                val c = challenge(fixture.laptop, hostPersona = fixture.persona.id)
                welcome(c, signed = sign(fixture.laptop, c, hostPersona = fixture.persona.id), statements = statements)
            }
        }
        assertAll(
            { assertEquals(1, inceptionOnly.size, "rig: the inception alone") },
            { assertTrue(whole.size > 1, "rig: the whole proof carries the endorsement too") },
            { assertEquals(false, arms[0].admitted(), "the inception alone does not hold the laptop key valid") },
            { assertEquals(false, arms[1].admitted(), "nor does nothing") },
            { assertEquals(true, arms[2].admitted(), "control: the whole minimal proof does") },
        )
        arms.forEach { it.room.leave() }
    }

    /** A host copy carrying two signatures proves nothing, as a joiner's does not; the same proof as sent admits. */
    @Test
    fun aHostCopyCarryingTwoSignaturesProvesNothing() = runTest {
        val (personas, stored) = mint(fakeKeyStore(HOST_DEVICE))
        val honest = proofOf(personas, stored)
        val twice = listOf(twiceSigned(honest.first())) + honest.drop(1)
        val arms = listOf(twice, honest).map { statements -> personaWelcomed(stored, statements) }
        assertAll(
            { assertEquals(2, PersonaStatement.decode(twice.first())?.signatures?.size, "rig: the copy decodes, with two signatures") },
            { assertEquals(false, arms[0].admitted(), "a copy with two signatures proves nothing") },
            { assertEquals(true, arms[1].admitted(), "control: the proof as sent admits") },
        )
        arms.forEach { it.room.leave() }
    }

    /**
     * Over 256 KiB of host statements is refused unread; exactly 256 KiB, the honest proof padded with
     * bytes no statement decodes from, is read and admits.
     */
    @Test
    fun anOversizedHostProofIsRefused() = runTest {
        val (personas, stored) = mint(fakeKeyStore(HOST_DEVICE))
        val honest = proofOf(personas, stored)
        val cap = 256 * 1024
        fun padded(total: Int) = honest + ByteArray(total - honest.sumOf { it.size })
        val arms = listOf(padded(cap + 1), padded(cap)).map { statements -> personaWelcomed(stored, statements) }
        assertAll(
            { assertEquals(false, arms[0].admitted(), "one byte over the cap admits nobody") },
            { assertEquals(true, arms[1].admitted(), "control: at the cap it is read, and admits") },
        )
        arms.forEach { it.room.leave() }
    }

    /**
     * A valid statement of another persona beside the host's honest proof proves nothing and refuses
     * nothing. The stray alone does not prove the host's key.
     */
    @Test
    fun aHostStatementFromAnotherPersonaIsIgnored() = runTest {
        val store = fakeKeyStore(HOST_DEVICE)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val mine = personas.mint(Random(1))
        val other = personas.mint(Random(2))
        val stray = proofOf(personas, other)
        // The stray comes first: read without the persona filter, its inception would build the graph.
        val arms = listOf(stray + proofOf(personas, mine), stray).map { statements -> personaWelcomed(mine, statements) }
        assertAll(
            { assertEquals(true, arms[0].admitted(), "the honest proof with a stray beside it admits") },
            { assertEquals(false, arms[1].admitted(), "the stray alone proves nothing") },
        )
        arms.forEach { it.room.leave() }
    }

    // ── Rosters ───────────────────────────────────────────────────────────────

    /**
     * Every member sees the host's persona on the host's roster entry: C, a device, and B, a persona,
     * each from the Welcome that admitted it. The control is a host acting as its device, which every
     * member sees with no persona.
     */
    @Test
    fun everyMemberSeesTheHostPersona() = runTest {
        val hostStore = fakeKeyStore(30)
        val (_, stored, actAs) = personaHost(hostStore)
        val asPersona = seen(hostActsAs = actAs, hostStore = hostStore)
        val asDevice = seen(hostActsAs = ActAs.Device, hostStore = fakeKeyStore(35))
        assertAll(
            { assertEquals(listOf(stored.id, stored.id), asPersona, "C and B both see the host's persona") },
            { assertEquals(listOf<PersonaId?>(null, null), asDevice, "control: a host acting as its device shows none") },
        )
    }

    // ── An older joiner ───────────────────────────────────────────────────────

    /**
     * A v11 joiner (the build before this one) is challenged with version 2, as before, and admitted
     * on today's unsigned Welcome, which carries no statements: it reads neither field. The control,
     * a v12 joiner, gets both.
     */
    @Test
    fun aVersion11JoinerGetsTheUnsignedWelcome() = runTest {
        val (_, _, actAs) = personaHost(fakeKeyStore(HOST_DEVICE))
        val host = rawHost(joiners = setOf(bob, CAROL), actAs = actAs)
        host.say(bob, host.hello("bob", TEST_KEY_A, nonce = 1).copy(protocolVersion = 11))
        val challenge = assertNotNull(host.challengesTo(bob).singleOrNull(), "rig: the v11 Hello drew a challenge")
        host.say(bob, host.proof(challenge, TEST_DEVICE_A, bob))
        host.admit(CAROL, TEST_DEVICE_B, nonce = 2)
        val toBob = host.sentTo(bob).filterIsInstance<AdmitMessage.Welcome>().single { it.assignedPeerId == bob.value }
        val toCarol = host.sentTo(CAROL).filterIsInstance<AdmitMessage.Welcome>().single { it.assignedPeerId == CAROL.value }
        assertAll(
            { assertEquals(2, challenge.version, "the v11 joiner is challenged with version 2") },
            { assertNotNull(host.member(bob), "and admitted") },
            { assertNull(toBob.hostWelcome, "on an unsigned Welcome") },
            { assertTrue(toBob.hostPersonaStatements.isEmpty(), "with no statements") },
            { assertNotNull(toCarol.hostWelcome, "control: the v12 joiner's Welcome is signed") },
            { assertTrue(toCarol.hostPersonaStatements.isNotEmpty(), "control: and carries the statements") },
        )
        host.room.leave()
    }

    // ── Rigs ──────────────────────────────────────────────────────────────────

    /** A persona minted on [store], a store holding it, and the `ActAs` hosting as it. */
    private suspend fun personaHost(store: DeviceKeyStore): Triple<PersonaStore, StoredPersona, ActAs.Persona> {
        val (personas, stored) = mint(store)
        return Triple(personas, stored, ActAs.Persona(stored, personas))
    }

    /** The persona on the host's roster entry as C (a device) and then B (a persona) see it. */
    private suspend fun TestScope.seen(hostActsAs: ActAs, hostStore: DeviceKeyStore): List<PersonaId?> {
        val loom = InMemoryLoom()
        val host = SeamHostRoomFactory(loom, backgroundScope, clock, hostStore, actAs = { hostActsAs })
            .host(Pattern("p"), memberName = "Host", admission = open)
        val c = SeamRoomFactory(loom, backgroundScope, clock, fakeKeyStore(31), actAs = { ActAs.Device }, deviceId = { "c" })
            .join(InMemoryTag("p"), memberName = "C")
        host.roster.first { it.size == 1 }
        val (personas, stored) = mint(fakeKeyStore(33), seed = 3)
        val b = SeamRoomFactory(loom, backgroundScope, clock, fakeKeyStore(33), actAs = { ActAs.Persona(stored, personas) }, deviceId = { "b" })
            .join(InMemoryTag("p"), memberName = "B")
        host.roster.first { it.size == 2 }
        val personasSeen = listOf(c, b).map { joiner -> joiner.roster.first { r -> r.any { it.id == host.selfId } }.single { it.id == host.selfId }.persona }
        listOf(b, c, host).forEach { it.leave() }
        return personasSeen
    }

    /** A hand-built host's Welcome, signed by [stored]'s key as [stored], with [statements] beside it. */
    private suspend fun TestScope.personaWelcomed(stored: StoredPersona, statements: List<ByteArray>): HandHost =
        handHost().apply {
            val c = challenge(stored.key, hostPersona = stored.id)
            welcome(c, signed = sign(stored.key, c, hostPersona = stored.id), statements = statements)
        }

    /**
     * A real joiner room at [bob], acting as its device, on a [Switchboard] whose host is the test: it
     * injects the challenge and the Welcome, and reads what the joiner sent.
     */
    private class HandHost(val test: TestScope, val board: Switchboard, val room: Room, val bob: PeerId, val joinerKey: DidKey) {
        private val hello get() = board.sent(from = bob).filterIsInstance<AdmitMessage.Hello>().last()

        /** Inject a challenge signed by [host] as [hostPersona]; the joiner answers it. */
        suspend fun challenge(host: DeviceKey, hostPersona: PersonaId? = null): Challenge {
            val joinerNonce = checkNotNull(hello.joinerNonce)
            val hostNonce = ByteArray(Challenge.NONCE_SIZE) { 7 }
            val statement = Challenge.signV2(host, hostPersona, KEY_SEAT_ROOM.value, null, KEY_SEAT_HOST.value, bob.value, joinerNonce, hostNonce)
            board.inject(KEY_SEAT_HOST, bob, AdmitMessage.Challenge(statement.wire))
            test.testScheduler.runCurrent()
            assertEquals(1, proofs(), "rig: the joiner answered the challenge")
            return statement
        }

        /**
         * Inject a version-1 challenge signed by [host], as builds before protocol 17 sent it, then
         * the unsigned direct Welcome and intro such a host sent after it.
         */
        suspend fun versionOneExchange(host: DeviceKey) {
            val joinerNonce = checkNotNull(hello.joinerNonce)
            val hostNonce = ByteArray(Challenge.NONCE_SIZE) { 7 }
            board.inject(KEY_SEAT_HOST, bob, AdmitMessage.Challenge(legacyV1Challenge(host, KEY_SEAT_ROOM.value, KEY_SEAT_HOST.value, bob.value, joinerNonce, hostNonce)))
            test.testScheduler.runCurrent()
            board.inject(
                KEY_SEAT_HOST,
                bob,
                AdmitMessage.Welcome(bob.value, "Bob", "session-bob", joinerKey, roomId = KEY_SEAT_ROOM.value, answers = joinerNonce, membership = HAND_MEMBERSHIP),
            )
            board.inject(KEY_SEAT_HOST, bob, AdmitMessage.Welcome(KEY_SEAT_HOST.value, "Host", KEY_SEAT_HOST.value, host.id, answers = joinerNonce))
            test.testScheduler.runCurrent()
        }

        /** The welcome [host] signs for this joiner in [challenge]'s exchange, as [hostPersona]. */
        suspend fun sign(host: DeviceKey, challenge: Challenge, hostPersona: PersonaId? = null): ByteArray =
            signedV2(host, challenge.roomId, joinerKey, hostPersona, null, challenge.joinerNonce, challenge.hostNonce).wire

        /**
         * Inject the direct Welcome answering [challenge]'s Hello, carrying [signed] and [statements],
         * then, when [intro], the host's intro, naming [introPersona].
         */
        suspend fun welcome(
            challenge: Challenge,
            signed: ByteArray?,
            statements: List<ByteArray> = emptyList(),
            introPersona: PersonaId? = null,
            intro: Boolean = true,
        ) {
            val nonce = challenge.joinerNonce
            board.inject(
                KEY_SEAT_HOST,
                bob,
                AdmitMessage.Welcome(
                    assignedPeerId = bob.value,
                    displayName = "Bob",
                    sessionId = "session-bob",
                    key = joinerKey,
                    roomId = KEY_SEAT_ROOM.value,
                    answers = nonce,
                    membership = HAND_MEMBERSHIP,
                    hostWelcome = signed,
                    hostPersonaStatements = statements,
                ),
            )
            if (intro) board.inject(KEY_SEAT_HOST, bob, AdmitMessage.Welcome(KEY_SEAT_HOST.value, "Host", KEY_SEAT_HOST.value, challenge.hostKey, answers = nonce, persona = introPersona?.value))
            test.testScheduler.runCurrent()
        }

        fun admitted(): Boolean = (room as SeamRoom).admittedForTest()

        /** Inject [challenge] again, as an attacker replaying the host's own would. */
        suspend fun replay(challenge: Challenge) {
            board.inject(KEY_SEAT_HOST, bob, AdmitMessage.Challenge(challenge.wire))
            test.testScheduler.runCurrent()
        }

        /** How many proofs the joiner sent the host. */
        fun proofs(): Int = board.sent(from = bob, to = KEY_SEAT_HOST).filterIsInstance<AdmitMessage.Proof>().size
    }

    private suspend fun TestScope.handHost(store: DeviceKeyStore = fakeKeyStore(41)): HandHost {
        val board = Switchboard(setOf(KEY_SEAT_HOST, bob))
        val room = SeamRoomFactory(
            loom = InMemoryLoom(),
            scope = backgroundScope,
            clock = virtualClock(),
            deviceKeyStore = store,
            actAs = { ActAs.Device },
            deviceId = { "test-device" },
            heartbeatConfig = KEY_SEAT_HEARTBEAT,
            admitTimeout = KEY_SEAT_ADMIT_TIMEOUT,
        ).adopt(board.plug(bob), AdoptRole.Joiner, memberName = "Bob")
        testScheduler.runCurrent()
        return HandHost(this, board, room, bob, store.deviceKey().id)
    }

    /**
     * A hand-built joiner at [from]: says Hello under [device]'s key, then answers the challenge with
     * a version-2 proof that names [hostPersona] of the challenge as the host's persona. Returns the
     * challenge.
     */
    private suspend fun RawHost.knockNaming(from: PeerId, device: DeviceKey, nonce: Byte, hostPersona: (Challenge) -> PersonaId?): Challenge {
        say(from, hello(from.value, device.id, nonce))
        val challenge = assertNotNull(challengesTo(from).lastOrNull(), "rig: ${from.value}'s Hello drew a challenge")
        val named = hostPersona(challenge)
        val proof = AdmissionProof.signV2(device, null, challenge.roomId, challenge.hostKey, named, KEY_SEAT_HOST.value, from.value, null, challenge.hostNonce)
        say(from, AdmitMessage.Proof(proof.wire))
        return challenge
    }

    /** Whether [statements] hold [key] valid for [persona], judged as the spec's trust rule judges them. */
    private suspend fun judged(statements: List<ByteArray>, persona: PersonaId, key: DidKey, store: DeviceKeyStore): Boolean {
        val decoded = statements.mapNotNull(PersonaStatement::decode)
        val inception = decoded.filterIsInstance<Inception>().singleOrNull { it.persona == persona } ?: return false
        val graph = PersonaGraph.of(inception, store.keyScheme) ?: return false
        return graph.merge(decoded.filterNot { it is Inception }, store.keyScheme).graph.isValid(key)
    }

    private suspend fun mint(store: DeviceKeyStore, seed: Int = 1): Pair<PersonaStore, StoredPersona> {
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        return personas to personas.mint(Random(seed))
    }

    private fun proofOf(personas: PersonaStore, stored: StoredPersona, key: DeviceKey = stored.key): List<ByteArray> =
        checkNotNull(personas.graph(stored.id)).proofFor(key.id, hostHasSeen = emptySet(), budgetBytes = 16 * 1024).statements.map { it.wire }

    /** A persona minted on a phone, which endorsed a laptop key into it; the phone's store holds both statements. */
    private class LaptopEndorsed(val personas: PersonaStore, val persona: StoredPersona, val laptop: PersonaDeviceKey)

    private suspend fun laptopEndorsed(): LaptopEndorsed {
        val (personas, phone) = mint(fakeKeyStore(42))
        val laptop = fakeKeyStore(43).newPersonaKey()
        assertIs<PersonaWrite.Written<*>>(personas.endorse(phone.id, phone.key, laptop.id, laptop.sealingKey, DeviceRank.Trusted))
        return LaptopEndorsed(personas, phone, laptop)
    }

    /** [wire], a statement with one signature, with that signature listed twice. */
    private fun twiceSigned(wire: ByteArray): ByteArray {
        assertEquals(1, PersonaStatement.decode(wire)?.signatures?.size, "rig: the statement carries one signature")
        for (at in wire.size - 2 downTo 0) {
            if (wire[at] != 0.toByte() || wire[at + 1] != 1.toByte()) continue
            val signature = wire.copyOfRange(at + 2, wire.size)
            val candidate = wire.copyOfRange(0, at) + byteArrayOf(0, 2) + signature + signature
            if (PersonaStatement.decode(candidate)?.signatures?.size == 2) return candidate
        }
        fail("rig: no signer count of one found in the wire")
    }

    private companion object {
        const val HAND_MEMBERSHIP = "m-1"

        /**
         * The version-2 [HostWelcome] a v13 joiner reads (spec § A9), over a `Welcome` carrying
         * [membership] — [HandHost.welcome]'s, by default — and no return kind, previous peer id or pass.
         */
        suspend fun signedV2(
            host: DeviceKey,
            roomId: String,
            joinerKey: DidKey,
            hostPersona: PersonaId?,
            joinerPersona: PersonaId?,
            joinerNonce: ByteArray,
            hostNonce: ByteArray,
            membership: String? = HAND_MEMBERSHIP,
        ): HostWelcome = HostWelcome.signV2(host, roomId, joinerKey, hostPersona, joinerPersona, joinerNonce, hostNonce, membership, null, null, null)

        val CAROL = PeerId("carol")
        val DAVE = PeerId("dave")
    }
}
