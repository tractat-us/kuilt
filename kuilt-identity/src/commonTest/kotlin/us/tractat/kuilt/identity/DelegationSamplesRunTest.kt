package us.tractat.kuilt.identity

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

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

    /**
     * The signing sample, on the real clock it reads: a person who says yes gives the agent bytes the
     * reading sample accepts, and the store keeps them; one who says no gives nothing; and a request
     * past the ceiling is never put to the person at all.
     */
    @Test
    fun delegateSampleRuns(): TestResult = runTest {
        val personas = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val me = personas.mint(Random(4258))
        val agent = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore()).mint(Random(4259)).id
        val now = Clock.System.now().toEpochMilliseconds()
        val origin = object : RequestOrigin {
            override val description: String = "an agent on this machine"
        }

        fun request(notAfter: Long) = DelegationRequest(me.id, agent, setOf(DelegatedScope("board:write")), notAfter, origin)
        val questions = ArrayList<String>()
        val yes = sampleDelegate(personas, me, request(now + 3_600_000)) { questions += it; true }
        val no = sampleDelegate(personas, me, request(now + 3_600_000)) { questions += it; false }
        val tooLong = sampleDelegate(personas, me, request(Grant.NO_EXPIRY)) { questions += it; true }
        val accepted = yes?.let { sampleReadDelegation(it, me.id) } == true
        assertAll(
            { assertTrue(accepted, "the reading sample accepts what the person granted") },
            { assertEquals(listOf(Delegation.decode(assertNotNull(yes))), personas.delegations(me.id), "and the store keeps it, only it") },
            { assertNull(no, "the person said no") },
            { assertNull(tooLong, "a delegation with no expiry is refused") },
            { assertEquals(2, questions.size, "the person was asked twice, never about the one with no expiry: $questions") },
            { assertEquals("an agent on this machine asks to act for you with [board:write]", questions.first()) },
        )
    }
}
