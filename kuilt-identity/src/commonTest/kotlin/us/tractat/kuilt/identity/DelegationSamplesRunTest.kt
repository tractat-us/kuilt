package us.tractat.kuilt.identity

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Executes the delegation samples on every target, so the snippet the cookbook quotes verbatim cannot
 * drift from code that runs. The sample reads a delegation it did not sign; this test signs one with
 * the module's internal encoder, then shows the sample another person, a missing scope, a pass and a
 * damaged signature, each of which it must refuse.
 */
class DelegationSamplesRunTest {
    @Test
    fun readDelegationSampleRuns(): TestResult = runTest {
        val device = DeviceKey.generate()
        val sealing = PersonaSealingKey(DeviceKey.generate().id.compressedPoint())
        val person = Inception.create(device.asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
        val agent = Inception.create(DeviceKey.generate().asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
        val stranger = Inception.create(DeviceKey.generate().asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
        val now = 1_700_000_000_000L
        val later = now + 3_600_000
        val issuer = GrantAuthority.Persona(person, device.id)
        val wire = Delegation.issue(device, issuer, GrantSubject.Persona(agent), setOf(DelegatedScope("board:write")), now, later).wire
        val readOnly = Delegation.issue(device, issuer, GrantSubject.Persona(agent), setOf(DelegatedScope("board:read")), now, later).wire
        val pass = Grant.issue(device, issuer, GrantSubject.Persona(agent), GrantScope.AnyRoomOfIssuer, now, later).wire
        val damaged = wire.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }

        val genuine = sampleReadDelegation(wire, person)
        val forAnotherPerson = sampleReadDelegation(wire, stranger)
        val withoutTheScope = sampleReadDelegation(readOnly, person)
        val asAPass = sampleReadDelegation(pass, person)
        val badSignature = sampleReadDelegation(damaged, person)
        assertAll(
            { assertTrue(genuine, "control: the person's delegation holding board:write") },
            { assertFalse(forAnotherPerson, "another person's agent") },
            { assertFalse(withoutTheScope, "a delegation without the scope") },
            { assertFalse(asAPass, "a pass on the same terms") },
            { assertFalse(badSignature, "one signature byte changed") },
        )
    }
}
