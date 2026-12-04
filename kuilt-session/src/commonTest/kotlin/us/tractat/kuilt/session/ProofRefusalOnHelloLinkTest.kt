@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmissionRequest
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * The three refusals a host makes while it checks a joiner's Proof go only to the link that said
 * Hello (#3796): the bad-proof refusal, the refusal when the proof's check cannot run, and the one
 * when a pass's check cannot run. Each carries the joiner's nonce. A peer id is no secret, and a hub
 * re-registers an id from a second connection on its first frame, so while the host checks, a link
 * authenticated as Mallory can take over the id Ada said Hello under. A refusal sent then would
 * reach Mallory's link, with Ada's nonce on it.
 *
 * The takeover lands inside the check: the host's key scheme moves the id to Mallory's link when it
 * is asked to verify the signature the arm is about, and then fails or refuses as the arm needs.
 * Each arm has a control, the same rig with no takeover, which shows the arm is reached and does
 * send its refusal there. The policy and reconnect-window arms are pinned in
 * [AdmissionRequestPrincipalTest].
 */
class ProofRefusalOnHelloLinkTest {
    /** Which refusal arm of the host's Proof handling a run drives. */
    private enum class Arm(val code: RejectCode, val reason: String) {
        /** The proof is signed by another key than the Hello named, and its check refuses it. */
        BadProof(RejectCode.BadProof, "bad-proof: BadSignature"),

        /** The platform provider fails while the proof's signature is checked. */
        ProofCheckFailed(RejectCode.HostFailed, "host-failed: the host could not check the proof"),

        /** The platform provider fails while the signature of a pass the joiner presents is checked. */
        PassCheckFailed(RejectCode.HostFailed, "host-failed: the host could not check a pass"),
    }

    /** What a run of [refuse] saw once the host had handled the Proof. */
    private class Refused(
        /** How often the rig's verify hook fired for the arm's signature. */
        val fired: Int,
        /** Who the id's link was attested as once the Proof was handled. */
        val linkAfter: Principal?,
        /** Every admit frame the host sent the id after the Proof arrived. */
        val heard: List<AdmitMessage>,
        val helloNonce: ByteArray,
        val asked: List<AdmissionRequest>,
        val seated: Member?,
    )

    /**
     * Ada's link, attested as [ADA], says Hello under `joiner-0` and then sends a Proof that [arm]
     * refuses. The host's scheme fires once, when it is asked to verify that arm's signature: with
     * [takeover], it first re-attests the id as [MALLORY], as a hub does when a second connection
     * sends under it, so from then on every frame the host sends the id reaches Mallory's link.
     *
     * For [Arm.PassCheckFailed] Ada is first admitted and leaves, so she holds a pass to present;
     * the hook is armed only once her second Hello has drawn its challenge.
     */
    private fun refuse(arm: Arm, takeover: Boolean): TestResult = runTest {
        val joiner = PeerId("joiner-0")
        val adaKey = fakeDeviceKey(1)
        val roster = MutableStateFlow(mapOf(joiner to ADA))
        var armed = false
        var fired = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { op ->
            if (armed && op is FakeKeyOperation.Verify && ("kuilt/grant" in op.message.decodeToString()) == (arm == Arm.PassCheckFailed)) {
                armed = false
                fired++
                if (takeover) roster.update { it + (joiner to MALLORY) }
                if (arm != Arm.BadProof) error("the platform provider failed")
            }
        }
        val asked = mutableListOf<AdmissionRequest>()
        val admission = HostAdmission(
            AdmissionPolicy { request ->
                asked += request
                AdmissionDecision.Admit(GrantTerms(1.hours))
            },
            RevocationList.inMemory(),
            fakePersonaCache(),
        )
        val host = rawHost(joiners = setOf(joiner), store = fakeKeyStore(HOST_DEVICE, scheme), admission = admission, adopted = { RosteredSeam(it, roster) })

        val grants = if (arm == Arm.PassCheckFailed) {
            host.admit(joiner, adaKey, nonce = 1)
            val pass = host.passesTo(joiner).single()
            host.say(joiner, AdmitMessage.Goodbye)
            listOf(pass)
        } else {
            emptyList()
        }
        val hello = host.hello("Ada", adaKey.id, nonce = 2)
        host.say(joiner, hello)
        val challenge = host.challengesTo(joiner).last()
        val prover = if (arm == Arm.BadProof) fakeDeviceKey(3) else adaKey
        val proof = host.proof(challenge, prover, joiner, grants)
        val heardBefore = host.sentTo(joiner).size
        armed = true
        host.say(joiner, proof)

        assertRefusal(
            Refused(
                fired = fired,
                linkAfter = roster.value[joiner],
                heard = host.sentTo(joiner).drop(heardBefore),
                helloNonce = assertNotNull(hello.joinerNonce, "rig: the Hello carries a nonce"),
                asked = asked.filter { it.key == adaKey.id },
                seated = host.member(joiner),
            ),
            arm,
            takeover,
        )
        host.room.leave()
    }

    private fun assertRefusal(seen: Refused, arm: Arm, takeover: Boolean) {
        // Ada's first admission, for a pass to present, is the one time the policy is asked.
        val askedBefore = if (arm == Arm.PassCheckFailed) 1 else 0
        if (takeover) {
            assertAll(
                { assertEquals(1, seen.fired, "rig: the host was asked to verify the ${arm.name} signature once") },
                { assertEquals(MALLORY, seen.linkAfter, "rig: the id's link was Mallory's by then") },
                { assertEquals(emptyList(), seen.heard, "the link that took the id over is sent nothing") },
                { assertEquals(askedBefore, seen.asked.size, "the policy is not asked about the exchange") },
                { assertNull(seen.seated, "nobody is seated under it") },
            )
        } else {
            val reject = seen.heard.singleOrNull() as? AdmitMessage.Reject
            assertAll(
                { assertEquals(1, seen.fired, "rig: the host was asked to verify the ${arm.name} signature once") },
                { assertEquals(ADA, seen.linkAfter, "rig: the id's link is still Ada's") },
                { assertEquals(1, seen.heard.size, "Ada's link hears one frame: ${seen.heard}") },
                { assertEquals(arm.code, reject?.code, "a refusal with the arm's code") },
                { assertEquals(arm.reason, reject?.reason, "from the arm under test") },
                { assertTrue(reject?.answers?.contentEquals(seen.helloNonce) == true, "naming Ada's Hello") },
                { assertEquals(askedBefore, seen.asked.size, "the policy is not asked about the exchange") },
                { assertNull(seen.seated, "nobody is seated") },
            )
        }
    }

    @Test
    fun aBadProofAfterTheLinkWasTakenOverSendsNoRefusal(): TestResult = refuse(Arm.BadProof, takeover = true)

    @Test
    fun aBadProofOnTheHelloLinkIsRefused(): TestResult = refuse(Arm.BadProof, takeover = false)

    @Test
    fun aProofCheckFailureAfterTheLinkWasTakenOverSendsNoRefusal(): TestResult = refuse(Arm.ProofCheckFailed, takeover = true)

    @Test
    fun aProofCheckFailureOnTheHelloLinkIsRefused(): TestResult = refuse(Arm.ProofCheckFailed, takeover = false)

    @Test
    fun aPassCheckFailureAfterTheLinkWasTakenOverSendsNoRefusal(): TestResult = refuse(Arm.PassCheckFailed, takeover = true)

    @Test
    fun aPassCheckFailureOnTheHelloLinkIsRefused(): TestResult = refuse(Arm.PassCheckFailed, takeover = false)

    private companion object {
        val ADA = Principal("account-ada")
        val MALLORY = Principal("account-mallory")
    }
}
