@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakePersonaKeyStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The persona writer under #4066 and option B, on real statements: a persona whose recovery method is
 * a passkey over the secret of K, a key a device may also hold. Each arm runs the same rig with a
 * P-256 recovery method too, which has no key behind it, so nothing here turns on a passkey by
 * accident.
 */
class PersonaRevealWritesTest {
    private val scheme = FakeKeyScheme(Random(4105))
    private val keys = fakePersonaKeyStore(scheme)

    private fun <S : PersonaStatement> written(write: PersonaWrite<S>): S =
        (write as? PersonaWrite.Written)?.statement ?: fail("expected a written statement, got $write")

    private suspend fun PersonaGraph.with(vararg statements: PersonaStatement): PersonaGraph = merge(statements.toList(), scheme).graph

    private suspend fun PersonaGraph.with(write: PersonaWrite<*>): PersonaGraph = with(written(write))

    /**
     * O's persona, committing one recovery method: K's passkey under "a.example" when [passkey], so
     * the method and device K are one secret, and otherwise a P-256 method over a key of its own.
     */
    private class Rig(val o: PersonaDeviceKey, val k: PersonaDeviceKey, val method: StatementSigner, val graph: PersonaGraph)

    private suspend fun rig(passkey: Boolean): Rig {
        val o = keys.newPersonaKey()
        val k = keys.newPersonaKey()
        val (method, committed) = if (passkey) {
            FakePasskey(k, "a.example").let { it to it.committed }
        } else {
            keys.newPersonaKey().asStatementSigner().let { it to CommittedKey(it.key, SignatureKind.P256, "") }
        }
        val salt = Random(7).nextBytes(Inception.SALT_SIZE)
        val layout = Inception.layout(o.id, o.sealingKey, listOf(Commitment.of(committed, salt)), salt)
        val signed = o.signNext(compose = { _, _ -> layout }, wire = { l, s -> PersonaStatementCodec.wire(l, listOf(s)) })
        val inception = assertIs<Inception>(PersonaStatement.decode(PersonaStatementCodec.wire(signed.layout, listOf(signed.signature))))
        return Rig(o, k, method, PersonaGraph.of(inception, scheme) ?: fail("the inception does not verify"))
    }

    /**
     * Endorses with nothing in the recovery index: the write of a device that never recorded the
     * passkey, or a peer that bypassed the guard. The engine's rules are what these arms test.
     */
    private suspend fun PersonaGraph.endorsed(by: PersonaDeviceKey, key: PersonaDeviceKey): PersonaGraph =
        with(endorse(by, key.id, key.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))

    private fun refusedAsPasskey(w: PersonaWrite<*>) = (w as? PersonaWrite.Refused)?.reason.orEmpty().contains("passkey")

    /** O's index entry for K's passkey, as `PersonaStore.recordRecovery` keeps it: K's key under [rpId]. */
    private fun indexOf(r: Rig, rpId: String?): List<RecordedRecovery> = listOf(if (rpId == null) RecordedRecovery.P256(r.k.id) else RecordedRecovery.Passkey(r.k.id, rpId, null))

    /**
     * The guard (#4105, ruled on #4066 and #4105): the writer refuses to endorse a key the persona
     * commits as a recovery passkey, reading the passkey's rpId from this device's recovery index.
     * This is the endorsement that opens the theft hole `PersonaRevealRulesTest` pins: O→K, then K's
     * passkey signs, and K's answer to a theft stops counting.
     *
     * Both writers refuse it, a device's and a recovery method's. The controls: the same write with
     * nothing in the index, or K under an rpId the persona did not commit, signs, so the refusal reads
     * the commitment and the recorded rpId together; and a P-256 method has no key behind it, so the
     * same index refuses nothing there.
     */
    @Test
    fun theGuardRefusesToEndorseARecordedPasskeysKey() = runTest {
        suspend fun arm(passkey: Boolean): List<() -> Unit> {
            // Each write on a fresh rig: one that signs moves O's head, and the next write from the
            // same graph would be refused for that instead.
            suspend fun asDevice(index: (Rig) -> List<RecordedRecovery>) =
                rig(passkey).let { r -> r.graph.endorse(r.o, r.k.id, r.k.sealingKey, DeviceRank.Trusted, index(r)) }
            suspend fun asMethod(index: (Rig) -> List<RecordedRecovery>) =
                rig(passkey).let { r -> r.graph.endorseAsRecovery(r.method, r.k.id, r.k.sealingKey, DeviceRank.Trusted, index(r)) }
            val device = asDevice { indexOf(it, "a.example") }
            val method = asMethod { indexOf(it, "a.example") }
            val unrecorded = asDevice { emptyList() }
            val otherRp = asDevice { indexOf(it, "b.example") }
            val asP256 = asDevice { indexOf(it, rpId = null) }
            return listOf(
                { assertTrue(refusedAsPasskey(device) == passkey, "passkey=$passkey: a device's endorsement of K, $device") },
                { assertTrue(refusedAsPasskey(method) == passkey, "passkey=$passkey: a recovery method's endorsement of K, $method") },
                { assertIs<PersonaWrite.Written<*>>(unrecorded, "passkey=$passkey: nothing recorded, so nothing to refuse") },
                { assertIs<PersonaWrite.Written<*>>(otherRp, "passkey=$passkey: K under an rpId the persona did not commit") },
                { assertIs<PersonaWrite.Written<*>>(asP256, "passkey=$passkey: K recorded with no rpId names no passkey") },
            )
        }
        assertAll(*(arm(passkey = true) + arm(passkey = false)).toTypedArray())
    }

    /**
     * The guard needs no record once the passkey has revealed: K's reveal counts in the graph, so the
     * writer refuses an endorsement of K that would not stand over it. A P-256 method's statement
     * reveals nothing, and the same endorsement signs.
     */
    @Test
    fun theGuardRefusesToEndorseARevealedKeyWithNothingRecorded() = runTest {
        suspend fun arm(passkey: Boolean): List<() -> Unit> {
            val r = rig(passkey)
            val n = keys.newPersonaKey()
            val signed = written(r.graph.endorseAsRecovery(r.method, n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
            val after = r.graph.with(signed)
            val write = after.endorse(r.o, r.k.id, r.k.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList())
            return listOf(
                { assertTrue(signed.hash in after.counted, "the rig, passkey=$passkey: the method's statement stands") },
                { assertTrue(after.revealedAsRecovery(r.k.id) == passkey, "the rig, passkey=$passkey: only a passkey reveals K") },
                { assertTrue((write as? PersonaWrite.Refused)?.reason.orEmpty().contains("passkey") == passkey, "passkey=$passkey: $write") },
            )
        }
        assertAll(*(arm(passkey = true) + arm(passkey = false)).toTypedArray())
    }

    /**
     * One passkey's statement shows its rpId, and the guard reads it for every passkey of the persona
     * (#4105 review): a persona committing passkeys over K and J under one rpId, where K's has signed
     * and J's has not, refuses an endorsement of J with nothing recorded. The control is a persona
     * whose second passkey is under another rpId, which nothing here shows, so J signs.
     */
    @Test
    fun aPasskeysSignatureShowsItsRpIdForEveryPasskey() = runTest {
        suspend fun endorseJ(jRpId: String): PersonaWrite<*> {
            val o = keys.newPersonaKey()
            val k = keys.newPersonaKey()
            val j = keys.newPersonaKey()
            val n = keys.newPersonaKey()
            val salt = Random(8).nextBytes(Inception.SALT_SIZE)
            val committed = listOf(CommittedKey(k.id, SignatureKind.WebAuthn, "a.example"), CommittedKey(j.id, SignatureKind.WebAuthn, jRpId))
            val layout = Inception.layout(o.id, o.sealingKey, committed.map { Commitment.of(it, salt) }, salt)
            val signed = o.signNext(compose = { _, _ -> layout }, wire = { l, s -> PersonaStatementCodec.wire(l, listOf(s)) })
            val inception = assertIs<Inception>(PersonaStatement.decode(PersonaStatementCodec.wire(signed.layout, listOf(signed.signature))))
            val graph = PersonaGraph.of(inception, scheme) ?: fail("the inception does not verify")
            val revealed = graph.with(graph.endorseAsRecovery(FakePasskey(k, "a.example"), n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
            return revealed.endorse(o, j.id, j.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList())
        }
        val sameRp = endorseJ("a.example")
        val otherRp = endorseJ("b.example")
        assertAll(
            { assertTrue(refusedAsPasskey(sameRp), "J's passkey under the rpId K's showed: $sameRp") },
            { assertIs<PersonaWrite.Written<*>>(otherRp, "control: under an rpId nothing showed, J signs") },
        )
    }

    /**
     * Option B's accepted cost (the model's `honestEndorseThenReveal`): O endorses K, then K's passkey
     * signs. The writer reads a passkey nothing has revealed as the recovery method it signs as, not
     * as device K, and its context leaves O's endorsement of K out. So the reveal stands, kills the
     * endorsement, and K is never a device again. A P-256 method writes all it saw, and K stays.
     */
    @Test
    fun afterTheOwnersEndorseThenRevealTheRevealWins() = runTest {
        suspend fun arm(passkey: Boolean): List<() -> Unit> {
            val r = rig(passkey)
            val n = keys.newPersonaKey()
            val endorsedK = r.graph.endorsed(r.o, r.k)
            val ok = endorsedK.lastOf(r.o.id)?.hash ?: fail("no endorsement of K")
            val signed = written(endorsedK.endorseAsRecovery(r.method, n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
            val after = endorsedK.with(signed)
            val sawIt = signed.causal.context.any { it.hash == ok }
            return listOf(
                { assertTrue(endorsedK.isValid(r.k.id), "the rig, passkey=$passkey: K is a device before the method signs") },
                { assertTrue(signed.hash in after.counted, "passkey=$passkey: the recovery statement stands") },
                if (passkey) {
                    { assertFalse(sawIt, "the honest write leaves O's endorsement of K out") }
                } else {
                    { assertTrue(sawIt, "a P-256 method writes all it saw") }
                },
                { assertTrue((ok in after.killed()) == passkey, "passkey=$passkey: the reveal kills the endorsement") },
                { assertTrue(after.isValid(r.k.id) != passkey, "passkey=$passkey: K is a device again only when nothing revealed it") },
                { assertTrue(after.isValid(n.id)) },
            )
        }
        assertAll(*(arm(passkey = true) + arm(passkey = false)).toTypedArray())
    }

    /**
     * P5 past a thief's endorsement (the model's `recoveryPastAThiefsEndorsement`): the thief, holding
     * trusted T, endorses K before K's passkey ever signs. Recovery revokes T and endorses N, each
     * written honestly; both stand, N is trusted and T is gone. Under option A the thief's endorsement
     * in their contexts would refuse both, which `PersonaRevealRulesTest` pins on the engine.
     */
    @Test
    fun recoveryPastAThiefsEndorsementOfThePasskeysKey() = runTest {
        suspend fun arm(passkey: Boolean): List<() -> Unit> {
            val r = rig(passkey)
            val t = keys.newPersonaKey()
            val n = keys.newPersonaKey()
            val stolen = r.graph.endorsed(r.o, t)
            val thiefs = stolen.endorsed(t, r.k)
            val tk = thiefs.lastOf(t.id)?.hash ?: fail("no thief endorsement")
            val revokeT = written(thiefs.revokeAsRecovery(r.method, t.id))
            val revoked = thiefs.with(revokeT)
            val endorseN = written(revoked.endorseAsRecovery(r.method, n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
            val after = revoked.with(endorseN)
            return listOf(
                { assertTrue(thiefs.isValid(r.k.id), "the rig, passkey=$passkey: the thief's endorsement of K stands") },
                { assertTrue(revokeT.hash in after.counted && endorseN.hash in after.counted, "passkey=$passkey: recovery's statements stand") },
                { assertTrue(after.validKeys[n.id] == DeviceRank.Trusted, "passkey=$passkey: N is trusted") },
                { assertFalse(after.isValid(t.id), "passkey=$passkey: T is gone") },
                { assertTrue(revokeT.causal.context.none { it.hash == tk } == passkey, "passkey=$passkey: only a passkey leaves the thief's endorsement of its key out") },
            )
        }
        assertAll(*(arm(passkey = true) + arm(passkey = false)).toTypedArray())
    }

    /**
     * The writer's backstop (the Fable review of #4083): once K's passkey has revealed it, device K
     * refuses to sign as a device, loudly, instead of signing statements that would stand only in a
     * context that leaves the reveal out. Before the reveal it signs; after a P-256 method signs it
     * still does, since that reveals nothing.
     *
     * And a refused reveal leaves K a device (the review of #4118): K's passkey signs over O's
     * endorsement of K, so the reveal does not stand, and K still signs as a device, and what it
     * signs counts. The writer judges K as a device, never
     * as the recovery method a statement by its passkey names.
     */
    @Test
    fun aRevealedKeyRefusesToSignAsADevice() = runTest {
        suspend fun arm(passkey: Boolean): List<() -> Unit> {
            val r = rig(passkey)
            val d = keys.newPersonaKey()
            val e = keys.newPersonaKey()
            val n = keys.newPersonaKey()
            val endorsedK = r.graph.endorsed(r.o, r.k)
            val before = endorsedK.endorse(r.k, d.id, d.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList())
            val withD = endorsedK.with(before)
            val after = withD.with(withD.endorseAsRecovery(r.method, n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
            val writes = listOf(
                after.endorse(r.k, e.id, e.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()),
                after.revoke(r.k, d.id),
                after.retire(r.k),
            )
            val refusedAsRevealed = writes.map { (it as? PersonaWrite.Refused)?.reason.orEmpty().contains("revealed") }
            return listOf(
                { assertIs<PersonaWrite.Written<*>>(before, "the rig, passkey=$passkey: K signs as a device before") },
                { assertTrue(after.isRetired.not()) },
                { assertTrue(after.isValid(r.k.id) != passkey, "passkey=$passkey: a reveal that counts ends K as a device") },
                { assertTrue(after.hasAuthorityAsDevice(r.k.id), "passkey=$passkey: K's own context leaves the reveal out, as a revoked device's does its revoker") },
                { assertTrue(refusedAsRevealed.all { it == passkey }, "passkey=$passkey: refused as revealed $refusedAsRevealed, writes $writes") },
            )
        }

        suspend fun refusedRevealArm(passkey: Boolean): List<() -> Unit> {
            val r = rig(passkey)
            val d = keys.newPersonaKey()
            val n = keys.newPersonaKey()
            val endorsedK = r.graph.endorsed(r.o, r.k)
            val ok = endorsedK.lastOf(r.o.id)?.hash ?: fail("no endorsement of K")
            // Signed over O's endorsement of K: not the honest write, so a passkey's reveal is refused.
            val layout = Endorsement.layout(endorsedK.persona, CausalFields.Recovery(r.method.key, endorsedK.authorityContextAsDevice(r.o.id)), n.id, n.sealingKey, DeviceRank.Trusted)
            val overIt = PersonaStatement.decode(PersonaStatementCodec.wire(layout, listOf(r.method.sign(layout)))) as? PersonaScopedStatement ?: fail("no recovery statement")
            val after = endorsedK.with(overIt)
            val write = after.endorse(r.k, d.id, d.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList())
            val signed = (write as? PersonaWrite.Written)?.statement
            val merged = signed?.let { after.with(it) }
            // The guard is keyed on knowledge, not standing (#4105 review): the refused statement
            // still proves K is the passkey's, so O endorsing K again is refused with nothing recorded.
            val again = after.endorse(r.o, r.k.id, r.k.sealingKey, DeviceRank.Ordinary, recoveryIndex = emptyList())
            return listOf(
                { assertTrue(refusedAsPasskey(again) == passkey, "passkey=$passkey: a refused reveal still tells the writer K is the passkey's, $again") },
                { assertTrue(overIt.causal.context.any { it.hash == ok }, "the rig, passkey=$passkey: the statement saw O's endorsement of K") },
                { assertTrue((overIt.hash in after.counted) != passkey, "the rig, passkey=$passkey: only a passkey's statement is refused") },
                { assertTrue(after.isValid(r.k.id), "passkey=$passkey: K is still a device") },
                { assertIs<PersonaWrite.Written<*>>(write, "passkey=$passkey: K signs as a device") },
                { assertTrue(signed != null && merged != null && signed.hash in merged.counted && merged.isValid(d.id), "passkey=$passkey: and what it signs counts") },
            )
        }
        assertAll(*(arm(passkey = true) + arm(passkey = false) + refusedRevealArm(passkey = true) + refusedRevealArm(passkey = false)).toTypedArray())
    }

    /** Every statement here that a statement signed from [context] has seen: those it names, and theirs in turn. */
    private fun PersonaGraph.reached(context: List<ContextEntry>): Set<StatementHash> {
        val byHash = statements.filterIsInstance<PersonaScopedStatement>().associateBy { it.hash }
        val seen = LinkedHashSet<StatementHash>()
        val next = ArrayDeque(context.map { it.hash })
        while (next.isNotEmpty()) {
            val hash = next.removeFirst()
            if (seen.add(hash)) byHash.getValue(hash).let { s -> if (s !is Inception) next += s.causal.context.map { it.hash } }
        }
        return seen
    }

    /**
     * One key in two roles, asked by role (#4125). O endorses K as a device, then K's passkey signs
     * over that endorsement, so its reveal is refused and K is still a device. The device answer is
     * then the rank O gave K, and the recovery answer is the persona's commitment, whatever that rank.
     *
     * With K [DeviceRank.Ordinary] the two answers differ, so neither can stand in for the other. With
     * K trusted both are yes, and the contexts tell them apart: the device's reaches O's endorsement
     * of K, and the passkey's leaves it out. Each yes is checked by signing from the context it is about.
     */
    @Test
    fun aRefusedRevealLeavesEachRoleItsOwnAuthority() = runTest {
        suspend fun arm(rank: DeviceRank): List<() -> Unit> {
            val r = rig(passkey = true)
            val method = RecordedRecovery.Passkey(r.k.id, "a.example", null)
            val n = keys.newPersonaKey()
            val d = keys.newPersonaKey()
            val beforeAnyReveal = r.graph.hasAuthorityAsRecovery(method)
            val endorsedK = r.graph.with(r.graph.endorse(r.o, r.k.id, r.k.sealingKey, rank, recoveryIndex = emptyList()))
            val ok = endorsedK.lastOf(r.o.id)?.hash ?: fail("no endorsement of K")
            suspend fun endorsedBy(signer: StatementSigner, causal: CausalFields, key: PersonaDeviceKey): Endorsement {
                val layout = Endorsement.layout(endorsedK.persona, causal, key.id, key.sealingKey, DeviceRank.Trusted)
                return assertIs<Endorsement>(PersonaStatement.decode(PersonaStatementCodec.wire(layout, listOf(signer.sign(layout)))))
            }
            val overIt = endorsedBy(r.method, CausalFields.Recovery(r.method.key, endorsedK.authorityContextAsDevice(r.o.id)), n)
            val graph = endorsedK.with(overIt)

            val deviceContext = graph.authorityContextAsDevice(r.k.id)
            val recoveryContext = graph.authorityContextAsRecovery(method)
            val asDevice = endorsedBy(r.k.asStatementSigner(), CausalFields.Device(Dot(r.k.id.replica, 1), null, deviceContext), d)
            val asRecovery = endorsedBy(r.method, CausalFields.Recovery(r.method.key, recoveryContext), d)
            val deviceCounts = graph.with(asDevice).isValid(d.id)
            val recoveryCounts = graph.with(asRecovery).isValid(d.id)
            @Suppress("DEPRECATION") // What the role-blind form still answers: the recovery method's.
            val roleBlind = graph.hasAuthority(r.k.id)
            val trusted = rank == DeviceRank.Trusted
            return listOf(
                { assertTrue(overIt.hash in graph.judged && overIt.hash !in graph.counted, "the rig, $rank: the reveal is judged and refused") },
                { assertEquals(rank, graph.validKeys[r.k.id], "the rig, $rank: K is still a device") },
                { assertEquals(trusted, graph.hasAuthorityAsDevice(r.k.id), "$rank: K as a device") },
                { assertEquals(trusted, deviceCounts, "$rank: and whether what device K signs there counts") },
                { assertTrue(ok in graph.reached(deviceContext), "$rank: device K signs from what made it a device") },
                { assertTrue(graph.hasAuthorityAsRecovery(method), "$rank: K's passkey as the recovery method") },
                { assertTrue(roleBlind, "$rank: the deprecated form answers for the recovery method") },
                { assertTrue(recoveryCounts, "$rank: and what the passkey signs there counts") },
                { assertTrue(ok !in graph.reached(recoveryContext), "$rank: the passkey leaves the endorsement of its key out") },
                { assertTrue(beforeAnyReveal, "$rank: the passkey has authority before it signs anything") },
            )
        }
        assertAll(*(arm(DeviceRank.Trusted) + arm(DeviceRank.Ordinary)).toTypedArray())
    }

    /**
     * What each role refuses. A recovery method is asked for by its whole commitment, so K under an
     * rpId the persona never committed, or as a P-256 key, is none; a committed P-256 method is one
     * and is no device; and the first key is never a recovery method (#4025). Once the persona is
     * retired by the method, neither role has authority.
     */
    @Test
    fun aRoleTheKeyDoesNotHoldHasNoAuthority() = runTest {
        val r = rig(passkey = true)
        val p256 = rig(passkey = false)
        val phrase = RecordedRecovery.P256(p256.method.key)
        val retired = p256.graph.with(p256.graph.retireAsRecovery(p256.method))
        assertAll(
            { assertTrue(r.graph.hasAuthorityAsRecovery(RecordedRecovery.Passkey(r.k.id, "a.example", null)), "control: as committed") },
            { assertFalse(r.graph.hasAuthorityAsRecovery(RecordedRecovery.Passkey(r.k.id, "b.example", null)), "another rpId") },
            { assertFalse(r.graph.hasAuthorityAsRecovery(RecordedRecovery.P256(r.k.id)), "a passkey's key as a P-256 method") },
            { assertFalse(r.graph.hasAuthorityAsDevice(r.k.id), "K was never endorsed") },
            { assertTrue(p256.graph.hasAuthorityAsRecovery(phrase), "a committed P-256 method") },
            { assertFalse(p256.graph.hasAuthorityAsDevice(p256.method.key), "which is no device") },
            { assertTrue(r.graph.hasAuthorityAsDevice(r.o.id), "control: the first key is a device") },
            { assertFalse(r.graph.hasAuthorityAsRecovery(RecordedRecovery.P256(r.o.id)), "and never a recovery method") },
            { assertTrue(retired.isRetired, "the rig: the method retired the persona") },
            { assertFalse(retired.hasAuthorityAsRecovery(phrase), "so it has no more to sign") },
        )
    }

    /**
     * A host shown a key holds the reveal that killed it (#4066 for [proofFor]): O endorses K while
     * K's passkey signs, neither seeing the other. The reveal kills the endorsement, so K is invalid,
     * and the proof shows a host that has seen K why: the reveal itself, as the statement that kills.
     */
    @Test
    fun aProofCarriesTheRevealThatKillsAnEndorsement() = runTest {
        val r = rig(passkey = true)
        val n = keys.newPersonaKey()
        val ok = written(r.graph.endorse(r.o, r.k.id, r.k.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        val reveal = written(r.graph.endorseAsRecovery(r.method, n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        val graph = r.graph.with(ok, reveal)
        val proof = graph.proofFor(r.o.id, hostHasSeen = setOf(r.k.id), budgetBytes = 0)
        val inception = graph.inceptionStatement
        val host = (PersonaGraph.of(inception, scheme) ?: fail("no host graph")).with(*proof.statements.toTypedArray())
        val hostOfEndorsement = (PersonaGraph.of(inception, scheme) ?: fail("no host graph")).with(ok)
        assertAll(
            { assertTrue(ok.hash in graph.counted && reveal.hash in graph.counted, "the rig: neither saw the other, so both stand") },
            { assertFalse(graph.isValid(r.k.id), "the reveal kills the endorsement") },
            { assertTrue(proof.statements.any { it.hash == reveal.hash }, "the proof carries the reveal") },
            { assertFalse(host.isValid(r.k.id), "so a host holds K invalid") },
            { assertTrue(hostOfEndorsement.isValid(r.k.id), "control: the endorsement alone makes K valid to a host") },
        )
    }
}
