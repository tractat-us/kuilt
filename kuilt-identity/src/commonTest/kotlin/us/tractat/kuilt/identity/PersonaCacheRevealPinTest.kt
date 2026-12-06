@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakePersonaKeyStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * #4159's third question, #4109's class one rule over: a standing **reveal** (#4066) makes a key
 * invalid without any revocation. O endorses K while K's passkey signs, neither seeing the other; the
 * reveal kills the endorsement, so K is not a device of the persona. An entry holding that reveal is
 * kept past the bound like one holding a standing revocation, since a host that forgot it would take
 * K back on the endorsement alone.
 */
class PersonaCacheRevealPinTest {
    private val scheme = FakeKeyScheme(Random(4159))
    private val keys = fakePersonaKeyStore(scheme)

    private fun <S : PersonaStatement> written(write: PersonaWrite<S>): S =
        (write as? PersonaWrite.Written)?.statement ?: fail("expected a written statement, got $write")

    /** O's persona, committing K's passkey under "a.example" as its recovery method; O's endorsement of K; the passkey's concurrent reveal. */
    private class Rig(val graph: PersonaGraph, val k: DidKey, val endorsement: Endorsement, val reveal: Endorsement) {
        val persona: PersonaId get() = graph.persona
    }

    private suspend fun rig(): Rig {
        val o = keys.newPersonaKey()
        val k = keys.newPersonaKey()
        val n = keys.newPersonaKey()
        val passkey = FakePasskey(k, "a.example")
        val salt = Random(7).nextBytes(Inception.SALT_SIZE)
        val layout = Inception.layout(o.id, o.sealingKey, listOf(Commitment.of(passkey.committed, salt)), salt)
        val signed = o.signNext(compose = { _, _ -> layout }, wire = { l, s -> PersonaStatementCodec.wire(l, listOf(s)) })
        val inception = assertIs<Inception>(PersonaStatement.decode(PersonaStatementCodec.wire(signed.layout, listOf(signed.signature))))
        val empty = PersonaGraph.of(inception, scheme) ?: fail("the inception does not verify")
        val ok = written(empty.endorse(o, k.id, k.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        val reveal = written(empty.endorseAsRecovery(passkey, n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        return Rig(empty.merge(listOf(ok, reveal), scheme).graph, k.id, ok, reveal)
    }

    @Test
    fun aStandingRevealOutlivesAFloodOfAdmittedThrowaways() = runTest {
        val r = rig()
        val cache = PersonaCache.inMemory(bound = 2, scheme, revocationCap = 1)
        // The control: the same persona's inception and endorsement, with no reveal, in a cache of its own.
        val control = PersonaCache.inMemory(bound = 2, scheme, revocationCap = 1)
        cache.merge(r.persona, r.graph.statements, presenterAdmitted = true, now = 0)
        control.merge(r.persona, listOf(r.graph.inceptionStatement, r.endorsement), presenterAdmitted = true, now = 0)
        val first = incept(900).persona
        for (i in 0 until 6) {
            val throwaway = incept(900 + i)
            cache.merge(throwaway.persona, listOf(throwaway), presenterAdmitted = true, now = 0)
            control.merge(throwaway.persona, listOf(throwaway), presenterAdmitted = true, now = 0)
        }
        val kept = cache.graph(r.persona)
        val stale = kept?.merge(listOf(r.graph.inceptionStatement, r.endorsement), scheme)?.graph
        assertAll(
            { assertTrue(r.reveal.hash in r.graph.counted && r.endorsement.hash in r.graph.killed(), "the rig: the reveal stands and kills O's endorsement of K") },
            { assertFalse(r.graph.isValid(r.k), "the rig: so K is not a device of the persona") },
            { assertTrue(r.graph.statements.none { it is Revocation }, "the rig: and no revocation is involved") },
            { assertTrue(cache.graph(first) == null && control.graph(first) == null, "the rig: both floods evicted") },
            { assertNull(control.graph(r.persona), "the control: with no reveal, the persona is evicted") },
            { assertNotNull(kept, "an entry holding a standing reveal is kept past the bound") },
            { assertEquals(false, stale?.isValid(r.k), "and K's endorsement alone does not make it valid again") },
            { assertEquals(1, cache.revocationCapAlerts, "it is counted against the cap with the revocations") },
        )
    }
}
