@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.HostWelcome
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.KeyAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.session.admit.ReturnKind
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Spec § Crypto agility A9 (personas Task 5.5): a host signs a joiner's direct `Welcome` as
 * [HostWelcome] version 2, whose signature covers what travels beside it — the membership, the return
 * kind, the previous peer id and the pass, by digest — so none can be rewritten, stripped or swapped
 * on the path without the joiner refusing it ([KeyAdmission.checkWelcome]). Since protocol 17 it signs
 * no version 1 (personas Task 10.1).
 */
class WelcomeV2Test {
    private val bob = PeerId("bob")
    private val dave = PeerId("dave")
    private val scheme = fakeKeyStore(HOST_DEVICE).keyScheme

    /**
     * An admission and a return, each as a current joiner hears it. Each signed welcome is version 2 and
     * carries the very membership, return kind, previous peer id and pass its `Welcome` does, and the
     * joiner accepts each.
     */
    @Test
    fun welcomeV2SignsMembershipReturnKindPreviousPeerIdAndGrantDigest() = runTest {
        val host = rawHost(joiners = setOf(bob, dave))
        val first = admitted(host, bob, nonce = 1)
        val pass = host.passesTo(bob).last()
        host.say(bob, AdmitMessage.Goodbye)
        val back = admitted(host, dave, nonce = 2, grants = listOf(pass))
        host.room.leave()
        val signedFirst = signedOf(first.welcome)
        val signedBack = signedOf(back.welcome)
        val firstTaken = verdict(first)
        val backTaken = verdict(back)
        assertAll(
            { assertEquals(2, signedFirst.version, "an admission is signed as version 2") },
            { assertEquals(first.welcome.membership, signedFirst.membership, "over its membership") },
            { assertNull(signedFirst.returnKind, "and no return kind, as it carries none") },
            { assertNull(signedFirst.previousPeerId, "nor a previous peer id") },
            { assertNotNull(first.welcome.grant, "rig: it carries a pass") },
            { assertTrue(signedFirst.signsGrant(first.welcome.grant), "whose digest it signs") },
            { assertEquals(ReturnKind.Returning, back.welcome.returnKind, "rig: the second is a return") },
            { assertEquals(bob.value, back.welcome.previousPeerId, "rig: naming the id that left") },
            { assertEquals(2.toByte(), signedBack.returnKind, "a return signs its kind") },
            { assertEquals(bob.value, signedBack.previousPeerId, "and the id that left") },
            { assertEquals(back.welcome.membership, signedBack.membership, "and its own membership") },
            { assertIs<KeyAdmission.WelcomeVerdict.Accepted>(firstTaken, "the joiner takes the admission") },
            { assertIs<KeyAdmission.WelcomeVerdict.Accepted>(backTaken, "and the return") },
        )
    }

    /** Each field the signature covers, rewritten on the path, is refused; the controls are the `Welcome`s as sent. */
    @Test
    fun rewrittenMembershipIsRefused() = runTest {
        val host = rawHost(joiners = setOf(bob, dave))
        val sent = admitted(host, bob, nonce = 1)
        val pass = host.passesTo(bob).last()
        host.say(bob, AdmitMessage.Goodbye)
        val back = admitted(host, dave, nonce = 2, grants = listOf(pass))
        host.room.leave()
        val membership = refusal(sent, sent.welcome.copy(membership = "m-rewritten"))
        val stripped = refusal(sent, sent.welcome.copy(membership = null))
        val returnKind = refusal(sent, sent.welcome.copy(returnKind = ReturnKind.Restored))
        val previous = refusal(back, back.welcome.copy(previousPeerId = "someone-else"))
        val unreturned = refusal(back, back.welcome.copy(returnKind = null, previousPeerId = null))
        val room = refusal(sent, sent.welcome.copy(roomId = "another-room"))
        val key = refusal(sent, sent.welcome.copy(key = TEST_DEVICE_B.id))
        val persona = refusal(sent, sent.welcome.copy(persona = "persona:zSomeoneElse"))
        val asSent = refusal(sent, sent.welcome)
        val backAsSent = refusal(back, back.welcome)
        assertAll(
            { assertEquals("its membership is not the one it signs", membership) },
            { assertEquals("its membership is not the one it signs", stripped, "nor stripped") },
            { assertEquals("its return kind is not the one it signs", returnKind, "an admission marked a restore") },
            { assertEquals("its previous peer id is not the one it signs", previous, "a return naming another id") },
            { assertEquals("its return kind is not the one it signs", unreturned, "a return stripped of its mark") },
            { assertEquals("its room is not the one it signs", room, "signed under another name, the room id") },
            { assertEquals("its key is not the one it signs", key, "the joiner key") },
            { assertEquals("its persona is not the one it signs", persona, "the joiner persona") },
            { assertNull(asSent, "control: as sent, it is taken") },
            { assertNull(backAsSent, "control: the return as sent, too") },
        )
    }

    /** The pass beside a signed welcome, stripped or swapped for another the same host signed, is refused. */
    @Test
    fun swappedOrStrippedGrantIsRefused() = runTest {
        val host = rawHost(joiners = setOf(bob, dave))
        val sent = admitted(host, bob, nonce = 1)
        admitted(host, dave, nonce = 2)
        val davesPass = host.passesTo(dave).last()
        host.room.leave()
        val stripped = refusal(sent, sent.welcome.copy(grant = null))
        val swapped = refusal(sent, sent.welcome.copy(grant = davesPass.wire))
        val asSent = refusal(sent, sent.welcome)
        assertAll(
            { assertEquals("its pass is not the one it signs", stripped, "stripped") },
            { assertEquals("its pass is not the one it signs", swapped, "swapped for another of the host's") },
            { assertNull(asSent, "control: as sent, it is taken") },
        )
    }

    /**
     * A v12 joiner, which reads only a version-1 signed `Welcome`, is refused before it is challenged
     * (personas Task 10.1): this host signs no version-1 `Welcome`. The control is a current joiner,
     * challenged and sent version 2.
     */
    @Test
    fun aV12JoinerIsRefused() = runTest {
        val host = rawHost(joiners = setOf(bob, dave))
        host.say(bob, host.hello(bob.value, TEST_DEVICE_A.id, 1).copy(protocolVersion = 12))
        val current = admitted(host, dave, nonce = 2)
        host.room.leave()
        assertAll(
            { assertEquals(listOf(RejectCode.ProtocolMismatch), host.rejectsTo(bob).map { it.code }, "a v12 Hello is refused") },
            { assertNull(host.challengesTo(bob).lastOrNull(), "and not challenged") },
            { assertEquals(2, signedOf(current.welcome).version, "control: version 2 for a current joiner") },
        )
    }

    /**
     * A downgrade on the path: the protocol version is not signed, so a rewritten Hello could once
     * draw a version-1 signed welcome. No host signs one now, and a current joiner cannot read one:
     * this one is signed by the challenge key over the exchange it answered, so only its version is
     * wrong. The control is the joiner's own version-2 welcome.
     */
    @Test
    fun aVersionOneWelcomeIsRefusedByACurrentJoiner() = runTest {
        val host = rawHost(joiners = setOf(bob))
        val current = admitted(host, bob, nonce = 1)
        host.room.leave()
        val versionOne = versionOneOf(assertNotNull(current.welcome.hostWelcome, "rig: the direct Welcome is signed"))
        val signedByTheChallengeKey = scheme.verify(current.challenge.hostKey, versionOne.layout, versionOne.signature)
        val refused = refusal(current, current.welcome.copy(hostWelcome = versionOne.wire))
        val taken = refusal(current, current.welcome)
        assertAll(
            { assertTrue(signedByTheChallengeKey, "rig: the challenge key signed the version-1 layout") },
            { assertEquals("its signed welcome does not decode", refused) },
            { assertNull(taken, "control: version 2 is taken") },
        )
    }

    // ── Rigs ──────────────────────────────────────────────────────────────────

    /** One admission as its joiner heard it: the challenge its Hello drew, the key it proved, and its direct `Welcome`. */
    private class Heard(val challenge: Challenge, val joiner: us.tractat.kuilt.identity.DidKey, val welcome: AdmitMessage.Welcome)

    private suspend fun TestScope.admitted(
        host: RawHost,
        from: PeerId,
        nonce: Byte,
        grants: List<us.tractat.kuilt.identity.Grant> = emptyList(),
    ): Heard {
        val device = TEST_DEVICE_A
        host.say(from, host.hello(from.value, device.id, nonce))
        val challenge = assertNotNull(host.challengesTo(from).lastOrNull(), "rig: ${from.value}'s Hello drew a challenge")
        host.say(from, host.proof(challenge, device, from, grants))
        val welcome = assertNotNull(
            host.sentTo(from).filterIsInstance<AdmitMessage.Welcome>().lastOrNull { it.assignedPeerId == from.value },
            "rig: ${from.value} was sent its direct Welcome",
        )
        return Heard(challenge, device.id, welcome)
    }

    /** A version-1 welcome: its [layout], the host's [signature] over it, and the [wire] carrying both. */
    private class VersionOne(val layout: ByteArray, val signature: ByteArray, val wire: ByteArray)

    /**
     * The version-1 welcome a host before protocol 13 signed for the exchange [versionTwo] signs: the
     * same header with version byte 1, the first seven of its eleven fields, and the same signer list
     * carrying the host key's signature over that layout. Written from the layout's bytes
     * (`u16` tag length ‖ tag ‖ version ‖ `u16`-prefixed fields), since nothing signs one any more.
     */
    private suspend fun versionOneOf(versionTwo: ByteArray): VersionOne {
        fun u16(at: Int) = ((versionTwo[at].toInt() and 0xFF) shl 8) or (versionTwo[at + 1].toInt() and 0xFF)
        val versionAt = 2 + u16(0)
        fun endOfFields(count: Int) = (0 until count).fold(versionAt + 1) { at, _ -> at + 2 + u16(at) }
        assertEquals(2, versionTwo[versionAt].toInt(), "rig: the version byte is where the layout puts it")
        val layout = versionTwo.copyOfRange(0, versionAt) + byteArrayOf(1) + versionTwo.copyOfRange(versionAt + 1, endOfFields(7))
        val signature = fakeDeviceKey(HOST_DEVICE).sign(layout)
        val signerList = versionTwo.copyOfRange(endOfFields(11), versionTwo.size)
        return VersionOne(layout, signature, layout + signerList.copyOfRange(0, signerList.size - signature.size) + signature)
    }

    private fun signedOf(welcome: AdmitMessage.Welcome): HostWelcome =
        assertNotNull(welcome.hostWelcome?.let { HostWelcome.decode(it) }, "rig: the Welcome carries a signed welcome that decodes")

    /** Why the joiner of [heard] refuses [rewritten], or `null` when it takes it. */
    private suspend fun refusal(heard: Heard, rewritten: AdmitMessage.Welcome): String? =
        (verdict(heard, rewritten) as? KeyAdmission.WelcomeVerdict.Refused)?.reason

    private suspend fun verdict(heard: Heard, welcome: AdmitMessage.Welcome = heard.welcome): KeyAdmission.WelcomeVerdict =
        KeyAdmission.checkWelcome(welcome, heard.challenge, heard.joiner, joinerPersona = null, scheme)
}
