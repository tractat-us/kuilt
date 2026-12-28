package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * [AutoMode] (personas spec § *Approval and auto mode*, #4263): yes by itself only within its ceiling
 * and only for a request attested local, and every other request goes to the fallback.
 *
 * The fallback here says no, so a grant can only be auto mode's own; each arm that must fall back sits
 * beside one that differs in one thing and is granted.
 */
class AutoModeTest {
    private val person = PersonaId.of(StatementHash(ByteArray(StatementHash.SIZE) { 1 }))
    private val agent = PersonaId.of(StatementHash(ByteArray(StatementHash.SIZE) { 2 }))

    private class Answered(val answer: DelegationAnswer?, val fellBack: List<DelegationRequest>, val attested: Int)

    private suspend fun ask(
        scopes: Set<DelegatedScope> = setOf(READ, WRITE),
        notAfter: Long = CEILING,
        origin: RequestOrigin = ThisMachine,
        attestation: LocalAttestation = LocalAttestation { it is ThisMachine },
    ): Answered {
        val fellBack = ArrayList<DelegationRequest>()
        var attested = 0
        val auto = AutoMode({ attested++; attestation.isLocal(it) }, DelegationAnswer(setOf(READ, WRITE), CEILING)) { fellBack += it; null }
        return Answered(auto.answer(DelegationRequest(person, agent, scopes, notAfter, origin)), fellBack, attested)
    }

    private fun granted(name: String, asked: Answered, scopes: Set<DelegatedScope>, notAfter: Long): List<() -> Unit> = listOf(
        { assertEquals(scopes to notAfter, asked.answer?.let { it.scopes to it.notAfter }, "$name: granted what was asked, no more") },
        { assertEquals(0, asked.fellBack.size, "$name: nobody was asked") },
    )

    private fun fellBack(name: String, asked: Answered): List<() -> Unit> = listOf(
        { assertEquals(null, asked.answer, "$name: auto mode granted nothing") },
        { assertEquals(1, asked.fellBack.size, "$name: the fallback was asked") },
    )

    @Test
    fun aLocalRequestWithinTheCeilingIsGrantedAsAsked(): TestResult = runTest {
        val atTheCeiling = ask()
        val under = ask(scopes = setOf(READ), notAfter = CEILING - 1)
        assertAll(
            *granted("at the ceiling", atTheCeiling, setOf(READ, WRITE), CEILING).toTypedArray(),
            *granted("under it", under, setOf(READ), CEILING - 1).toTypedArray(),
        )
    }

    /** Past the ceiling the request is the person's to judge, whole: it is not trimmed to fit. */
    @Test
    fun aRequestPastTheCeilingGoesToTheFallbackAsItWasMade(): TestResult = runTest {
        val scope = ask(scopes = setOf(READ, ADMIN))
        val later = ask(notAfter = CEILING + 1)
        val forGood = ask(notAfter = Grant.NO_EXPIRY)
        assertAll(
            *fellBack("a scope past it", scope).toTypedArray(),
            *fellBack("a millisecond past it", later).toTypedArray(),
            *fellBack("no expiry", forGood).toTypedArray(),
            { assertEquals(setOf(READ, ADMIN), scope.fellBack.single().scopes) },
            { assertEquals(CEILING + 1, later.fellBack.single().notAfter) },
        )
    }

    @Test
    fun aRequestNotAttestedLocalGoesToTheFallback(): TestResult = runTest {
        val elsewhere = ask(origin = Elsewhere)
        val threw = ask(attestation = { error("the socket is gone") })
        val timedOut = ask(attestation = { withTimeout(1.seconds) { awaitCancellation() } })
        assertAll(
            *fellBack("called not local", elsewhere).toTypedArray(),
            *fellBack("the attestation threw", threw).toTypedArray(),
            *fellBack("the attestation timed out", timedOut).toTypedArray(),
            { assertEquals(listOf(1, 1, 1), listOf(elsewhere, threw, timedOut).map { it.attested }, "rig: each was put to the attestation") },
        )
    }

    /** The caller's own cancellation is not a failed attestation: nobody is asked after it. */
    @Test
    fun aCancelledCallerAsksNobody(): TestResult = runTest {
        val attesting = CompletableDeferred<Unit>()
        var fellBack = 0
        var returned = false
        val auto = AutoMode({ attesting.complete(Unit); awaitCancellation() }, DelegationAnswer(setOf(READ), CEILING)) { fellBack++; null }
        val call = launch {
            auto.answer(DelegationRequest(person, agent, setOf(READ), CEILING, ThisMachine))
            returned = true
        }
        attesting.await()
        call.cancel()
        call.join()
        assertAll(
            { assertTrue(call.isCancelled) },
            { assertEquals(false, returned) },
            { assertEquals(0, fellBack) },
        )
    }

    /** An attestation that calls everything local still cannot make a held agent's request local. */
    @Test
    fun anAgentAHostHoldsIsNeverLocal(): TestResult = runTest {
        val everything = LocalAttestation { true }
        val held = ask(origin = OnAServer, attestation = everything)
        val control = ask(origin = Elsewhere, attestation = everything)
        assertAll(
            *fellBack("a held agent", held).toTypedArray(),
            { assertEquals(0, held.attested, "and the attestation was not asked") },
            *granted("control: the same attestation, another origin", control, setOf(READ, WRITE), CEILING).toTypedArray(),
        )
    }

    /** Through the store that signs, for an agent a host really holds and one that is this machine's. */
    @Test
    fun throughTheStoreAutoModeSignsForTheLocalAgentAndNotTheHeldOne(): TestResult = runTest {
        val clock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(CEILING - 60_000)
        }
        val page = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val me = page.mint(Random(1))
        val held = sampleHoldAgents(InMemoryDurableStore(), InMemoryDeviceKeyStore()).mint(Random(2)).id
        val local = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore()).mint(Random(3)).id
        var asked = 0
        val auto = AutoMode({ true }, DelegationAnswer(setOf(READ), CEILING)) { asked++; null }
        val forHeld = page.delegate(me.key, DelegationRequest(me.id, held, setOf(READ), CEILING, OnAServer), clock, auto)
        val askedForHeld = asked
        val forLocal = page.delegate(me.key, DelegationRequest(me.id, local, setOf(READ), CEILING, ThisMachine), clock, auto)
        assertAll(
            { assertEquals(DelegationOutcome.Declined, forHeld, "the person was asked, and said no") },
            { assertEquals(1, askedForHeld) },
            { assertEquals(local, assertIs<DelegationOutcome.Delegated>(forLocal, "control").delegation.subject.persona) },
            { assertEquals(1, asked, "control: nobody was asked for the local one") },
        )
    }

    /** The sample: off, the person is asked even for a local agent; on, only past the ceiling. */
    @Test
    fun autoModeSampleRuns(): TestResult = runTest {
        val personas = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val me = personas.mint(Random(4))
        val until = Clock.System.now().toEpochMilliseconds() + 3_600_000
        suspend fun run(on: Boolean, scope: DelegatedScope): Pair<DelegationOutcome, Int> {
            val agent = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore()).mint(Random(5)).id
            var asked = 0
            val outcome = sampleAutoMode(personas, me, DelegationRequest(me.id, agent, setOf(scope), until, ThisMachine), on, until, { it is ThisMachine }) { asked++; null }
            return assertNotNull(outcome) to asked
        }
        val off = run(on = false, READ)
        val on = run(on = true, READ)
        val past = run(on = true, WRITE)
        assertAll(
            { assertEquals(DelegationOutcome.Declined to 1, off, "off: the person is asked") },
            { assertIs<DelegationOutcome.Delegated>(on.first, "on") },
            { assertEquals(0, on.second, "on: nobody is asked") },
            { assertEquals(DelegationOutcome.Declined to 1, past, "on, past the ceiling: the person is asked") },
        )
    }

    private object ThisMachine : RequestOrigin {
        override val description: String = "a process on this machine"
    }

    private object Elsewhere : RequestOrigin {
        override val description: String = "somewhere else"
    }

    private object OnAServer : HostHeldOrigin {
        override val description: String = "an agent a server holds"
    }

    private companion object {
        const val CEILING = 1_700_000_000_000L
        val READ = DelegatedScope("board:read")
        val WRITE = DelegatedScope("board:write")
        val ADMIN = DelegatedScope("board:admin")
    }
}
