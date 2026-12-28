@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakePersonaKeyStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The persona writer: incept, endorse, revoke and retire, device-signed through
 * [PersonaDeviceKey.signNext] and recovery-signed. Every refusal has a control beside it showing the
 * same rig write when the refused condition is lifted, so no refusal passes by refusing everything.
 */
class PersonaWritesTest {
    private val scheme = FakeKeyScheme(Random(3928))
    private val keys = fakePersonaKeyStore(scheme)
    private val recoveryMethod = fakeDeviceKey(50).asStatementSigner()

    private suspend fun incept(first: PersonaDeviceKey, withRecovery: Boolean = false): PersonaGraph =
        incept(first, if (withRecovery) listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryMethod.key) }) else emptyList(), Random(7), scheme)

    private fun <S : PersonaStatement> written(write: PersonaWrite<S>): S =
        (write as? PersonaWrite.Written)?.statement ?: fail("expected a written statement, got $write")

    private suspend fun PersonaGraph.with(statement: PersonaStatement): PersonaGraph = merge(listOf(statement), scheme).graph

    private suspend fun PersonaGraph.with(write: PersonaWrite<*>): PersonaGraph = with(written(write))

    private suspend fun PersonaGraph.endorsing(by: PersonaDeviceKey, key: PersonaDeviceKey, rank: DeviceRank = DeviceRank.Trusted): PersonaGraph =
        with(endorse(by, key.id, key.sealingKey, rank, recoveryIndex = emptyList()))

    private suspend fun PersonaGraph.endorseTrusted(by: PersonaDeviceKey, key: PersonaDeviceKey): PersonaWrite<Endorsement> =
        endorse(by, key.id, key.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList())

    @Test
    fun inceptThenEndorseMakesTwoValidKeys() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val graph = incept(o)
        val inceptionHead = o.lastSigned()
        val after = graph.endorsing(o, a)
        val endorsementHead = o.lastSigned()
        assertAll(
            { assertEquals(mapOf(o.id to DeviceRank.Trusted), graph.validKeys) },
            { assertContentEquals(graph.statements.single().wire, inceptionHead, "the inception is the key's head") },
            { assertEquals(mapOf(o.id to DeviceRank.Trusted, a.id to DeviceRank.Trusted), after.validKeys) },
            { assertEquals(2L, (after.lastOf(o.id)?.causal as CausalFields.Device).dot.seq, "the endorsement takes the next seq") },
            { assertContentEquals(after.lastOf(o.id)?.wire, endorsementHead, "and is the key's head") },
        )
    }

    @Test
    fun inceptRefusesACommitmentToItsOwnFirstKey() = runTest {
        val o = keys.newPersonaKey()
        assertFailsWith<IllegalArgumentException> { incept(o, listOf(RecoveryKeySource { RecordedRecovery.P256(o.id) }), Random(7), scheme) }
        val head = o.lastSigned()
        val control = incept(o)
        assertAll(
            { assertNull(head, "nothing was signed or kept") },
            { assertEquals(setOf(o.id), control.validKeys.keys, "control: the same key incepts without it") },
        )
    }

    @Test
    fun inceptOnAKeyThatHasSignedThrows() = runTest {
        val o = keys.newPersonaKey()
        incept(o)
        val head = o.lastSigned()
        assertFailsWith<IllegalArgumentException> { incept(o) }
        assertContentEquals(head, o.lastSigned(), "the refused inception kept nothing")
    }

    @Test
    fun ordinaryKeyCannotEndorse() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val b = keys.newPersonaKey()
        val refused = incept(o).endorsing(o, a, DeviceRank.Ordinary).endorseTrusted(a, b)
        val head = a.lastSigned()
        val o2 = keys.newPersonaKey()
        val control = incept(o2).endorsing(o2, a).endorseTrusted(a, b)
        assertAll(
            { assertIs<PersonaWrite.Refused>(refused) },
            { assertNull(head, "the refusal spent nothing") },
            { assertIs<PersonaWrite.Written<*>>(control, "control: trusted, the same key endorses") },
        )
    }

    /**
     * A device that cut its own chain (the shape the model checker still generates, signed here by
     * hand, since the writer never signs it) has no authority in its own context and writes nothing.
     * A device revoked by another device is the race P10 keeps mutual: see
     * [aKeyRevokedByAnotherStillSignsButNothingItEndorsesCounts].
     */
    @Test
    fun revokedKeyCannotWrite() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val d = keys.newPersonaKey()
        val x = keys.newPersonaKey()
        val graph = incept(o).endorsing(o, a).endorsing(a, d)
        // Signed through D's own signNext, so D's head is the cut and only authority can refuse what follows.
        val context = graph.authorityContextAsDevice(d.id)
        val signed = d.signNext(
            compose = { seq, prev -> Revocation.layout(graph.persona, CausalFields.Device(Dot(d.id.replica, seq), prev, context), a.id, emptyList()) },
            wire = { layout, signature -> PersonaStatementCodec.wire(layout, listOf(signature)) },
        )
        val cut = assertIs<Revocation>(PersonaStatement.decode(PersonaStatementCodec.wire(signed.layout, listOf(signed.signature))))
        val after = graph.with(cut)
        val endorse = after.endorseTrusted(d, x)
        val revoke = after.revoke(d, o.id)
        assertAll(
            { assertTrue(graph.isValid(d.id) && graph.hasAuthorityAsDevice(d.id), "precondition: D was a trusted key") },
            { assertFalse(after.isValid(d.id), "the cut stands and leaves D no chain") },
            { assertFalse(after.hasAuthorityAsDevice(d.id), "and no authority in its own context") },
            { assertTrue((endorse as? PersonaWrite.Refused)?.reason.orEmpty().contains("no authority"), "$endorse") },
            { assertTrue((revoke as? PersonaWrite.Refused)?.reason.orEmpty().contains("no authority"), "$revoke") },
        )
    }

    @Test
    fun aKeyRevokedByAnotherStillSignsButNothingItEndorsesCounts() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val x = keys.newPersonaKey()
        val graph = incept(o).endorsing(o, a)
        val revoked = graph.with(graph.revoke(o, a.id))
        val after = revoked.with(revoked.endorseTrusted(a, x))
        assertAll(
            { assertFalse(revoked.isValid(a.id)) },
            { assertTrue(revoked.hasAuthorityAsDevice(a.id), "A keeps authority in its own context: it cannot tell its revoker from a thief") },
            { assertFalse(after.isValid(x.id), "but nothing it endorses counts") },
        )
    }

    @Test
    fun revokeWithKeepReplacesTheFirstDevice() = runTest {
        val o = keys.newPersonaKey()
        val n = keys.newPersonaKey()
        val graph = incept(o).endorsing(o, n)
        val revocation = written(graph.revoke(n, o.id, keep = setOf(n.id)))
        val after = graph.with(revocation)
        assertAll(
            { assertEquals(listOf(n.id), revocation.keep) },
            { assertEquals(mapOf(n.id to DeviceRank.Trusted), after.validKeys) },
        )
    }

    @Test
    fun aRevocationAlwaysKeepsTheWritersOwnChain() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val d = keys.newPersonaKey()
        val x = keys.newPersonaKey()
        val graph = incept(o).endorsing(o, a).endorsing(a, d)
        // The control: the same revocation signed by hand with the empty keep the caller asked for cuts D.
        val bare = Revocation.signed(
            graph.persona, CausalFields.Device(Dot(d.id.replica, 1), null, graph.authorityContextAsDevice(d.id)), o.id, emptyList(), listOf(d.asStatementSigner()),
        )
        val afterBare = graph.with(bare)
        val revocation = written(graph.revoke(d, o.id))
        val after = graph.with(revocation)
        val stillSigns = after.endorseTrusted(d, x)
        assertAll(
            { assertEquals(listOf(a.id), revocation.keep, "keep is extended by D's own chain, through A") },
            { assertEquals(mapOf(a.id to DeviceRank.Trusted, d.id to DeviceRank.Trusted), after.validKeys) },
            { assertIs<PersonaWrite.Written<*>>(stillSigns, "D still signs afterwards") },
            { assertFalse(afterBare.isValid(d.id), "control: without the extension D's chain is cut") },
        )
    }

    /**
     * Ruling D's second half: a revocation of anything but the first key that would cut the writer
     * is refused, since `keep` spares nothing there. D's first write, so its head and the graph agree
     * and only the self-cut check can refuse it; the control is the same D revoking a sibling.
     */
    @Test
    fun revokingItsOwnParentIsRefusedAsACut() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val b = keys.newPersonaKey()
        val d = keys.newPersonaKey()
        val graph = incept(o).endorsing(o, a).endorsing(o, b).endorsing(a, d)
        val ownParent = graph.revoke(d, a.id)
        val head = d.lastSigned()
        val sibling = graph.revoke(d, b.id)
        assertAll(
            { assertTrue((ownParent as? PersonaWrite.Refused)?.reason.orEmpty().contains("would cut"), "$ownParent") },
            { assertNull(head, "the refusal spent nothing") },
            { assertIs<PersonaWrite.Written<*>>(sibling, "control: a revocation that leaves D its chain is written") },
        )
    }

    /** P10 end to end: a device a thief revoked revokes the thief from its authority context. */
    @Test
    fun revokedOwnerSignsFromItsAuthorityContextAndRevokesTheThief() = runTest {
        val o = keys.newPersonaKey()
        val t = keys.newPersonaKey()
        val x = keys.newPersonaKey()
        val graph = incept(o).endorsing(o, t)
        val theft = graph.with(graph.revoke(t, o.id, keep = setOf(t.id)))
        val answer = written(theft.revoke(o, t.id))
        val after = theft.with(answer)
        val thiefAdds = after.with(after.endorseTrusted(t, x))
        assertAll(
            { assertEquals(mapOf(t.id to DeviceRank.Trusted), theft.validKeys, "precondition: the thief holds the persona") },
            { assertTrue(theft.hasAuthorityAsDevice(o.id)) },
            { assertTrue(answer.causal.context.none { it.replica == t.id.replica }, "O signs from a context without the thief's revocation") },
            { assertFalse(after.isValid(t.id), "the thief keeps nothing") },
            { assertFalse(thiefAdds.isValid(x.id), "and adds nothing") },
        )
    }

    @Test
    fun retireByKeyIsRefusedWhenAnInceptionRecoveryMethodExists() = runTest {
        val o = keys.newPersonaKey()
        val write = incept(o, withRecovery = true).retire(o)
        val head = o.lastSigned()?.let(PersonaStatement::decode)
        val plain = keys.newPersonaKey()
        val control = incept(plain).let { it.with(it.retire(plain)) }
        assertAll(
            { assertIs<PersonaWrite.Refused>(write) },
            { assertIs<Inception>(head, "the refusal spent nothing: the head is still the inception") },
            { assertTrue(control.isRetired, "control: without a recovery method the device retires it") },
        )
    }

    /**
     * [first]'s persona, incepted as [incept] does, committing [first]'s own point as a passkey under
     * "a.example" when [ownPasskey]: the commitment [incept] cannot make, and an inception cannot refuse.
     */
    private suspend fun inceptCommittingOwnPasskey(first: PersonaDeviceKey, ownPasskey: Boolean): PersonaGraph {
        val salt = Random(7).nextBytes(Inception.SALT_SIZE)
        val commitments = if (ownPasskey) listOf(Commitment.of(CommittedKey(first.id, SignatureKind.WebAuthn, "a.example"), salt)) else emptyList()
        val layout = Inception.layout(first.id, first.sealingKey, commitments, salt)
        val signed = first.signNext(compose = { _, _ -> layout }, wire = { l, s -> PersonaStatementCodec.wire(l, listOf(s)) })
        val inception = assertIs<Inception>(PersonaStatement.decode(PersonaStatementCodec.wire(signed.layout, listOf(signed.signature))))
        return PersonaGraph.of(inception, scheme) ?: fail("the inception does not verify")
    }

    /**
     * #4025's cost: a persona whose only commitment is its first key's passkey commits a recovery
     * method that never opens, so the first key's device [retire] is refused as for any committed
     * recovery method. The control is the same inception with no commitment, which the device retires.
     */
    @Test
    fun retireIsRefusedWhenTheOnlyCommitmentIsTheFirstKeysPasskey() = runTest {
        val o = keys.newPersonaKey()
        val write = inceptCommittingOwnPasskey(o, ownPasskey = true).retire(o)
        val plain = keys.newPersonaKey()
        val control = inceptCommittingOwnPasskey(plain, ownPasskey = false).let { it.with(it.retire(plain)) }
        assertAll(
            { assertIs<PersonaWrite.Refused>(write) },
            { assertTrue(control.isRetired, "control: without the commitment the device retires it") },
        )
    }

    @Test
    fun recoverySignedRetireCounts() = runTest {
        val o = keys.newPersonaKey()
        val graph = incept(o, withRecovery = true)
        val stranger = fakeDeviceKey(51).asStatementSigner()
        val after = graph.with(graph.retireAsRecovery(recoveryMethod))
        val byStranger = graph.retireAsRecovery(stranger)
        assertAll(
            { assertTrue(after.isRetired) },
            { assertTrue(after.validKeys.isEmpty()) },
            { assertIs<PersonaWrite.Refused>(byStranger, "a key the persona never committed retires nothing") },
        )
    }

    @Test
    fun recoveryEndorsesAndRevokes() = runTest {
        val o = keys.newPersonaKey()
        val n = keys.newPersonaKey()
        val graph = incept(o, withRecovery = true)
        val revoked = graph.with(graph.revokeAsRecovery(recoveryMethod, o.id))
        val recovered = revoked.with(revoked.endorseAsRecovery(recoveryMethod, n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        assertAll(
            { assertFalse(revoked.isValid(o.id)) },
            { assertEquals(mapOf(n.id to DeviceRank.Trusted), recovered.validKeys) },
            { assertTrue(recovered.statements.filterIsInstance<Endorsement>().single().causal is CausalFields.Recovery, "recovery-signed, with no dot") },
        )
    }

    @Test
    fun recoveryMethodsAreNeverEndorsedOrRevoked() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val graph = incept(o, withRecovery = true)
        val rm = recoveryMethod.key
        val sealing = PersonaSealingKey(rm.compressedPoint())
        val writes = listOf(
            graph.endorse(o, rm, sealing, DeviceRank.Trusted, recoveryIndex = emptyList()),
            graph.revoke(o, rm),
            graph.endorseAsRecovery(recoveryMethod, rm, sealing, DeviceRank.Trusted, recoveryIndex = emptyList()),
            graph.revokeAsRecovery(recoveryMethod, rm),
        )
        val control = graph.endorseTrusted(o, a)
        assertAll(
            { assertTrue(writes.all { (it as? PersonaWrite.Refused)?.reason.orEmpty().contains("recovery methods") }, "$writes") },
            { assertIs<PersonaWrite.Written<*>>(control, "control: any other key is endorsed") },
        )
    }

    @Test
    fun keepNamingAKeyTheContextNeverMentionsIsRefused() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val stranger = keys.newPersonaKey()
        val graph = incept(o).endorsing(o, a)
        val refused = graph.revoke(a, o.id, keep = setOf(a.id, stranger.id))
        val control = graph.revoke(a, o.id, keep = setOf(a.id))
        assertAll(
            { assertIs<PersonaWrite.Refused>(refused) },
            { assertIs<PersonaWrite.Written<*>>(control, "control: a mentioned key is kept") },
        )
    }

    /**
     * `hasAuthority` alone stays true for a device that never saw the retirement; the writer checks
     * both. Each write gets its own rig, so a write that wrongly signed cannot leave the next one
     * refused for a head mismatch instead, and each refusal must name the retirement.
     */
    @Test
    fun aRetiredPersonaRefusesEveryWrite() = runTest {
        class Rig(val o: PersonaDeviceKey, val a: PersonaDeviceKey, val graph: PersonaGraph, val retired: PersonaGraph)
        suspend fun rig(): Rig {
            val o = keys.newPersonaKey()
            val a = keys.newPersonaKey()
            val graph = incept(o).endorsing(o, a)
            return Rig(o, a, graph, graph.with(graph.retire(o)))
        }
        val x = keys.newPersonaKey()
        val forEndorse = rig()
        val forRevoke = rig()
        val forRetire = rig()
        val endorse = forEndorse.retired.endorseTrusted(forEndorse.a, x)
        val revoke = forRevoke.retired.revoke(forRevoke.a, forRevoke.o.id, keep = setOf(forRevoke.a.id))
        val retire = forRetire.retired.retire(forRetire.a)
        val control = rig().let { it.graph.endorseTrusted(it.a, x) }
        fun refusedAsRetired(write: PersonaWrite<*>) = (write as? PersonaWrite.Refused)?.reason.orEmpty().contains("retired")
        assertAll(
            { assertTrue(forEndorse.retired.isRetired) },
            { assertTrue(forEndorse.retired.hasAuthorityAsDevice(forEndorse.a.id), "precondition: A never saw the retirement and keeps authority in its own context") },
            { assertTrue(refusedAsRetired(endorse), "$endorse") },
            { assertTrue(refusedAsRetired(revoke), "$revoke") },
            { assertTrue(refusedAsRetired(retire), "$retire") },
            { assertIs<PersonaWrite.Written<*>>(control, "control: before it, A writes") },
        )
    }

    @Test
    fun aRetiredPersonaRefusesRecoveryWrites() = runTest {
        val o = keys.newPersonaKey()
        val n = keys.newPersonaKey()
        val graph = incept(o, withRecovery = true)
        val retired = graph.with(graph.retireAsRecovery(recoveryMethod))
        val writes = listOf(
            retired.endorseAsRecovery(recoveryMethod, n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()),
            retired.revokeAsRecovery(recoveryMethod, o.id),
            retired.retireAsRecovery(recoveryMethod),
        )
        val control = graph.endorseAsRecovery(recoveryMethod, n.id, n.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList())
        assertAll(
            { assertTrue(writes.all { (it as? PersonaWrite.Refused)?.reason.orEmpty().contains("retired") }, "$writes") },
            { assertIs<PersonaWrite.Written<*>>(control, "control: before it, the recovery method writes") },
        )
    }

    @Test
    fun aGraphBehindTheKeysHeadIsRefused() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val b = keys.newPersonaKey()
        val stale = incept(o)
        val current = stale.endorsing(o, a)
        val head = o.lastSigned()
        val refused = stale.endorseTrusted(o, b)
        val headAfter = o.lastSigned()
        val control = current.endorseTrusted(o, b)
        assertAll(
            { assertIs<PersonaWrite.Refused>(refused) },
            { assertContentEquals(head, headAfter, "the refusal kept nothing") },
            { assertIs<PersonaWrite.Written<*>>(control, "control: the current graph writes") },
        )
    }

    @Test
    fun twoDevicesViaFixtureConvergeWhateverTheMergeOrder() = runTest {
        val o = keys.newPersonaKey()
        val b = keys.newPersonaKey()
        val c = keys.newPersonaKey()
        val d = keys.newPersonaKey()
        val shared = incept(o).endorsing(o, b)
        val byO = written(shared.endorseTrusted(o, c))
        val byB = written(shared.endorse(b, d.id, d.sealingKey, DeviceRank.Ordinary, recoveryIndex = emptyList()))
        val onO = shared.with(byO).with(byB)
        val onB = shared.with(byB).with(byO)
        assertAll(
            { assertEquals(onO.statements.map { it.wire.toHexString() }, onB.statements.map { it.wire.toHexString() }) },
            { assertEquals(onO.validKeys, onB.validKeys) },
            { assertEquals(setOf(o.id, b.id, c.id, d.id), onO.validKeys.keys) },
            { assertEquals(DeviceRank.Ordinary, onO.validKeys[d.id]) },
        )
    }

    /** Every field of a written layout is one the statement names: no clock reading has a field to sit in. */
    @Test
    fun writesCarryNoTimestamp() = runTest {
        val o = keys.newPersonaKey()
        val a = keys.newPersonaKey()
        val graph = incept(o).endorsing(o, a)
        val revocation = written(graph.revoke(a, o.id))
        val retirement = written(graph.with(revocation).retire(a))
        val endorsement = graph.statements.filterIsInstance<Endorsement>().single()
        fun fields(s: PersonaScopedStatement, tag: String, arm: List<ByteArray>): Pair<List<String>, List<String>> {
            val expected = listOf(StatementCodec.persona(s.persona)) + PersonaStatementCodec.causal(s.causal) + arm
            val actual = requireNotNull(Layout.decode(s.layout, tag, 1, expected.size)) { "$tag does not decode with ${expected.size} fields" }
            return expected.map { it.toHexString() } to actual.map { it.toHexString() }
        }
        val e = fields(endorsement, Endorsement.TAG, listOf(StatementCodec.key(a.id), a.sealingKey.compressedPoint(), byteArrayOf(0x01)))
        val r = fields(revocation, Revocation.TAG, listOf(StatementCodec.key(o.id), StatementCodec.key(a.id)))
        val t = fields(retirement, Retirement.TAG, emptyList())
        assertAll(
            { assertEquals(e.first, e.second) },
            { assertEquals(r.first, r.second) },
            { assertEquals(t.first, t.second) },
        )
    }

    /**
     * Two stores on one key with no lock between them (two media restored from one snapshot, the
     * case Decided 28 accepts): both write at the same seq, the merge reports the fork, and no key is
     * lost by it.
     */
    @Test
    fun twoProcessesOnOneKeyForkAndTheForkIsReported() = runTest {
        val sealing: suspend () -> PersonaSealingKey = { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
        val first = InMemoryDeviceKeyStore.Medium()
        val o = InMemoryDeviceKeyStore.over(first, scheme, sealing).newPersonaKey()
        val graph = incept(o)
        val second = InMemoryDeviceKeyStore.Medium().apply { restore(first.snapshot()) }
        val oAgain = InMemoryDeviceKeyStore.over(second, scheme, sealing).personaKey(o.handle) ?: fail("the restored medium holds the key")
        val a = keys.newPersonaKey()
        val b = keys.newPersonaKey()
        val one = written(graph.endorseTrusted(o, a))
        val two = written(graph.endorseTrusted(oAgain, b))
        val merge = graph.merge(listOf(one, two), scheme)
        assertAll(
            { assertEquals(oAgain.id, o.id, "precondition: one key in two processes") },
            { assertEquals((one.causal as CausalFields.Device).dot, (two.causal as CausalFields.Device).dot, "both took seq 2") },
            { assertEquals(listOf(o.id), merge.newForks.map { it.key }) },
            { assertEquals(setOf(o.id, a.id, b.id), merge.graph.validKeys.keys, "the fork removes nothing") },
        )
    }
}
