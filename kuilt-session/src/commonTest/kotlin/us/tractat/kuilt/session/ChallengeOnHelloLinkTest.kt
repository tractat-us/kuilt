@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a host sends in answer to a Hello, its signed challenge or the refusal when it cannot sign one,
 * goes only to the link that said Hello (#3810). Both carry the joiner's nonce. The host signs on a
 * launched coroutine, after the Hello, through the platform's provider, so while it signs, a link
 * authenticated as Mallory can take over the id Ada said Hello under: a hub re-registers an id from a
 * second connection on its first frame, and a peer id is no secret. Anything sent then would reach
 * Mallory's link, with Ada's nonce on it.
 *
 * The takeover lands inside the signing: the host's key scheme moves the id to Mallory's link when it
 * is asked to sign the challenge, and then signs or fails as the arm needs. Each arm has a control,
 * the same rig with no takeover, which shows the arm is reached and does send there. The refusals the
 * host makes later, while it checks the Proof, are pinned in [ProofRefusalOnHelloLinkTest].
 */
class ChallengeOnHelloLinkTest {
    /** Which answer to a Hello a run drives. */
    private enum class Arm {
        /** The host signs its challenge and sends it. */
        Signed,

        /** The platform provider fails while the host signs, so it refuses the joiner retryably. */
        SignFailed,
    }

    /** What a run of [answer] saw once the host had handled the Hello. */
    private class Answered(
        /** How often the rig's sign hook fired for the challenge. */
        val fired: Int,
        /** Who the id's link was attested as once the Hello was handled. */
        val linkAfter: Principal?,
        /** Every admit frame the host sent the id after the Hello arrived. */
        val heard: List<AdmitMessage>,
        val helloNonce: ByteArray,
        val seated: Member?,
    )

    /**
     * Ada's link, attested as [ADA], says Hello under `joiner-0`. The host's scheme fires once, when it
     * is asked to sign the challenge: with [takeover], it first re-attests the id as [MALLORY], as a hub
     * does when a second connection sends under it, so from then on every frame the host sends the id
     * reaches Mallory's link. For [Arm.SignFailed] it then fails.
     */
    private fun answer(arm: Arm, takeover: Boolean): TestResult = runTest {
        val joiner = PeerId("joiner-0")
        val adaKey = fakeDeviceKey(1)
        val roster = MutableStateFlow(mapOf(joiner to ADA))
        var armed = false
        var fired = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { op ->
            if (armed && op is FakeKeyOperation.Sign && "kuilt/challenge" in op.message.decodeToString()) {
                armed = false
                fired++
                if (takeover) roster.update { it + (joiner to MALLORY) }
                if (arm == Arm.SignFailed) error("the platform provider failed")
            }
        }
        val host = rawHost(joiners = setOf(joiner), store = fakeKeyStore(HOST_DEVICE, scheme), adopted = { RosteredSeam(it, roster) })

        val hello = host.hello("Ada", adaKey.id, nonce = 1)
        val heardBefore = host.sentTo(joiner).size
        armed = true
        host.say(joiner, hello)

        assertAnswer(
            Answered(
                fired = fired,
                linkAfter = roster.value[joiner],
                heard = host.sentTo(joiner).drop(heardBefore),
                helloNonce = assertNotNull(hello.joinerNonce, "rig: the Hello carries a nonce"),
                seated = host.member(joiner),
            ),
            arm,
            takeover,
        )
        host.room.leave()
    }

    private fun assertAnswer(seen: Answered, arm: Arm, takeover: Boolean) {
        if (takeover) {
            assertAll(
                { assertEquals(1, seen.fired, "rig: the host was asked to sign the challenge once") },
                { assertEquals(MALLORY, seen.linkAfter, "rig: the id's link was Mallory's by then") },
                { assertEquals(emptyList(), seen.heard, "the link that took the id over is sent nothing") },
                { assertNull(seen.seated, "nobody is seated under it") },
            )
            return
        }
        val only = seen.heard.singleOrNull()
        val named = when (arm) {
            Arm.Signed -> (only as? AdmitMessage.Challenge)?.let { Challenge.decode(it.statement)?.joinerNonce }
            Arm.SignFailed -> (only as? AdmitMessage.Reject)?.answers
        }
        assertAll(
            { assertEquals(1, seen.fired, "rig: the host was asked to sign the challenge once") },
            { assertEquals(ADA, seen.linkAfter, "rig: the id's link is still Ada's") },
            { assertEquals(1, seen.heard.size, "Ada's link hears one frame: ${seen.heard}") },
            {
                when (arm) {
                    Arm.Signed -> assertTrue(only is AdmitMessage.Challenge, "a challenge: $only")
                    Arm.SignFailed -> {
                        val reject = only as? AdmitMessage.Reject
                        assertEquals(RejectCode.HostFailed, reject?.code, "a retryable refusal")
                        assertEquals("host-failed: the host could not sign its challenge", reject?.reason, "from the sign-failure arm")
                    }
                }
            },
            { assertTrue(named?.contentEquals(seen.helloNonce) == true, "naming Ada's Hello") },
            { assertNull(seen.seated, "nobody is seated") },
        )
    }

    @Test
    fun aChallengeSignedAfterTheLinkWasTakenOverIsNotSent(): TestResult = answer(Arm.Signed, takeover = true)

    @Test
    fun aChallengeOnTheHelloLinkIsSent(): TestResult = answer(Arm.Signed, takeover = false)

    @Test
    fun aSignFailureAfterTheLinkWasTakenOverSendsNoRefusal(): TestResult = answer(Arm.SignFailed, takeover = true)

    @Test
    fun aSignFailureOnTheHelloLinkIsRefused(): TestResult = answer(Arm.SignFailed, takeover = false)

    private companion object {
        val ADA = Principal("account-ada")
        val MALLORY = Principal("account-mallory")
    }
}
