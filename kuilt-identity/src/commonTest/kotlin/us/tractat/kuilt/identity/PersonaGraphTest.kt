@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.identity.Graphs.device
import us.tractat.kuilt.identity.Graphs.endorse
import us.tractat.kuilt.identity.Graphs.entryOf
import us.tractat.kuilt.identity.Graphs.graphOf
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.relisted
import us.tractat.kuilt.identity.Graphs.retire
import us.tractat.kuilt.identity.Graphs.revoke
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.Graphs.storedWires
import us.tractat.kuilt.identity.Graphs.with
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [PersonaGraph] over the shipped engine: holding, the held bound, merge under ruling B on #3971
 * (one stored signature, its proposer's smallest that checks out), reveals, forks and retirement.
 * Every arm that asserts an absence has a control beside it showing the same rig produce the
 * presence.
 */
class PersonaGraphTest {
    private val o = key(1)
    private val a = key(2)
    private val b = key(3)
    private val c = key(4)

    @Test
    fun heldUntilEveryContextEntryArrives() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val ab = endorse(p, a, device(a, null, listOf(oa)), b.id)
        val graph = graphOf(inception)
        val early = graph.merge(listOf(ab), scheme)
        val late = early.graph.merge(listOf(oa), scheme)
        assertAll(
            { assertEquals(listOf(ab.hash), early.graph.held.map { it.hash }, "A→B names O→A, which has not arrived") },
            { assertFalse(early.graph.isValid(b.id)) },
            { assertTrue(early.added.isEmpty()) },
            { assertTrue(late.graph.held.isEmpty()) },
            { assertEquals(setOf(oa.hash, ab.hash), late.added.map { it.hash }.toSet(), "the held one is added once it is ready") },
            { assertTrue(late.graph.isValid(b.id)) },
        )
    }

    @Test
    fun contextNamingAnUnheldHashStaysHeld() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val junk = StatementHash(ByteArray(StatementHash.SIZE) { 0x77 })
        val named = CausalFields.Device(Dot(o.id.replica, 2), inception.hash, listOf(entryOf(inception), ContextEntry(c.id.replica, 1, junk)))
        val forged = endorse(p, o, named, a.id)
        // The control: the same endorsement without the unheld entry counts.
        val control = endorse(p, o, device(o, inception), a.id)
        val graph = graphOf(inception).with(forged).with(endorse(p, o, device(o, inception), b.id))
        val controlCounts = graphOf(inception).with(control).isValid(a.id)
        assertAll(
            { assertEquals(listOf(forged.hash), graph.held.map { it.hash }) },
            { assertFalse(graph.isValid(a.id)) },
            { assertTrue(graph.isValid(b.id), "the rest of the graph is judged as usual") },
            { assertTrue(controlCounts) },
        )
    }

    @Test
    fun heldSetIsBoundedAndNeverRecursedInto() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val flood = (0 until PersonaGraph.MAX_HELD + 50).map { i ->
            val junk = StatementHash(Sha256.digest(byteArrayOf(i.toByte(), (i shr 8).toByte())))
            val causal = CausalFields.Device(Dot(o.id.replica, 2), inception.hash, listOf(entryOf(inception), ContextEntry(c.id.replica, 1, junk)))
            endorse(p, o, causal, key(1_000 + i).id)
        }
        val honest = endorse(p, o, device(o, inception), a.id)
        val merge = graphOf(inception).merge(flood + honest, scheme)
        val graph = merge.graph
        assertAll(
            { assertEquals(PersonaGraph.MAX_HELD, graph.held.size) },
            { assertEquals(flood.take(PersonaGraph.MAX_HELD).map { it.hash }, graph.held.map { it.hash }, "the oldest are kept") },
            { assertEquals(flood.drop(PersonaGraph.MAX_HELD).map { it.hash }, merge.refused.map { it.hash }, "the newest past the bound are dropped") },
            { assertEquals(setOf(inception.hash, honest.hash), graph.judged, "the rules saw the ready statements and nothing held") },
            { assertTrue(graph.held.none { it.hash in graph.judged }) },
            { assertTrue(graph.isValid(a.id)) },
        )
    }

    @Test
    fun foreignPersonaStatementIsRefused() = runTest {
        val inception = incept(1)
        val other = incept(1, saltSeed = 99)
        val foreign = endorse(other.persona, o, device(o, other), a.id)
        // The control: the same endorsement in this persona is taken in.
        val own = endorse(inception.persona, o, device(o, inception), a.id)
        val merge = graphOf(inception).merge(listOf(foreign, other), scheme)
        val ownCounts = graphOf(inception).with(own).isValid(a.id)
        assertAll(
            { assertNotEquals(inception.persona, other.persona) },
            { assertEquals(listOf(foreign.hash, other.hash), merge.refused.map { it.hash }) },
            { assertEquals(listOf(inception.hash), merge.graph.statements.map { it.hash }) },
            { assertFalse(merge.graph.isValid(a.id)) },
            { assertTrue(ownCounts) },
        )
    }

    @Test
    fun mergeKeepsOneProposerSignatureAndNoStrangers() = runTest {
        // Real P-256 here: ECDSA signs one layout two ways, which is what "the smaller" is about.
        val first = DeviceKey.generate()
        val stranger = DeviceKey.generate()
        val salt = countingBytes(0, Inception.SALT_SIZE)
        val inception = Inception.incept(first.asStatementSigner(), PersonaSealingKey(stranger.id.compressedPoint()), emptyList(), salt)
        val one = inception.signatures.single()
        val two = first.asStatementSigner().sign(inception.layout)
        val garbage = StatementSignature(first.id, SignatureKind.P256, PLACEHOLDER_SIGNATURE)
        val strangers = stranger.asStatementSigner().sign(inception.layout)
        val smaller = listOf(one, two).minWith { x, y -> compareUnsigned(x.value, y.value) }
        // Garbage listed first, a stranger's good co-signature beside: the inception still stands.
        val graph = assertNotNull(PersonaGraph.of(relisted(inception, listOf(garbage, strangers, one)) as Inception, KeyScheme.P256))
        val merged = graph.merge(listOf(relisted(inception, listOf(garbage)), relisted(inception, listOf(two, strangers))), KeyScheme.P256)
        val stored = merged.graph.statements.single()
        // One copy listing both good signatures, the larger first, stores the smaller.
        val larger = listOf(one, two).maxWith { x, y -> compareUnsigned(x.value, y.value) }
        val bothInOne = assertNotNull(PersonaGraph.of(relisted(inception, listOf(larger, smaller)) as Inception, KeyScheme.P256)).statements.single()
        // Either order of the two good copies stores the same bytes.
        val otherOrder = assertNotNull(PersonaGraph.of(relisted(inception, listOf(two)) as Inception, KeyScheme.P256))
            .merge(listOf(relisted(inception, listOf(one))), KeyScheme.P256).graph.statements.single()
        val noGoodProposer = PersonaGraph.of(relisted(inception, listOf(garbage, strangers)) as Inception, KeyScheme.P256)
        assertAll(
            { assertNotEquals(one, two, "the rig: two good signatures that differ") },
            { assertEquals(listOf(one), graph.statements.single().signatures, "a garbage entry never displaces a good one") },
            { assertNull(noGoodProposer, "no good proposer signature, no persona") },
            { assertEquals(listOf(smaller), stored.signatures, "of two good ones, the smaller; no stranger's") },
            { assertEquals(listOf(smaller), bothInOne.signatures, "within one copy too") },
            { assertEquals(stored.wire.toHexString(), otherOrder.wire.toHexString()) },
            { assertTrue(merged.refused.isEmpty(), "a garbage copy of a held statement is not news, and not refused") },
            { assertEquals(1, merged.discardedCoSignatures, "the stranger's entry was discarded, not refused") },
            { assertTrue(merged.graph.isValid(first.id)) },
        )
    }

    @Test
    fun aCoSignedCopyArrivingFirstDoesNotVoidTheStatement() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val plain = endorse(p, o, device(o, inception), a.id)
        val coSigned = endorse(p, o, device(o, inception), a.id, signers = listOf(o.asStatementSigner(), key(50).asStatementSigner()))
        val first = graphOf(inception).merge(listOf(coSigned), scheme)
        val then = first.graph.merge(listOf(plain), scheme)
        val plainOnly = graphOf(inception).with(plain)
        assertAll(
            { assertEquals(plain.hash, coSigned.hash, "the rig: one layout, two signer lists") },
            { assertEquals(2, coSigned.signatures.size) },
            { assertTrue(first.graph.isValid(a.id), "the co-signed copy, alone, is the statement") },
            { assertEquals(plainOnly.validKeys, first.graph.validKeys) },
            { assertEquals(plainOnly.storedWires(), first.graph.storedWires(), "stored as the plain statement") },
            { assertEquals(1, first.discardedCoSignatures) },
            { assertTrue(then.added.isEmpty()) },
            { assertEquals(plainOnly.storedWires(), then.graph.storedWires()) },
        )
    }

    @Test
    fun tenThousandStrangerCoSignaturesLeaveTheStoredBytesUnchanged() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val plain = endorse(p, o, device(o, inception), a.id)
        val good = plain.signatures.single()
        val copies = (0 until 10_000).map { i -> relisted(plain, listOf(good, key(20_000 + i).asStatementSigner().sign(plain.layout))) }
        val baseline = graphOf(inception).with(plain)
        val merge = graphOf(inception).merge(copies, scheme)
        assertAll(
            { assertEquals(10_000, copies.map { it.signatures[1].signer }.toSet().size, "the rig: ten thousand different strangers") },
            { assertEquals(10_000, merge.discardedCoSignatures, "every copy reached the merge and lost its stranger") },
            { assertEquals(baseline.storedWires(), merge.graph.storedWires()) },
            { assertEquals(plain.wire.toHexString(), merge.graph.statements.single { it.hash == plain.hash }.wire.toHexString()) },
            { assertEquals(baseline.validKeys, merge.graph.validKeys) },
            { assertTrue(merge.refused.isEmpty()) },
        )
    }

    @Test
    fun revealComesOnlyFromAnEntryThatVerified() = runTest {
        val passkey = FakePasskey(60, "a.example")
        val elsewhere = FakePasskey(60, "b.example")
        val inception = incept(1, recovery = listOf(passkey.committed))
        val p = inception.persona
        val causal = CausalFields.Recovery(passkey.key, listOf(entryOf(inception)))
        val good = Endorsement.signed(p, causal, a.id, Graphs.sealing(2), DeviceRank.Trusted, listOf(passkey))
        val committedButBad = good.signatures.single().let { sig ->
            StatementSignature(sig.signer, sig.kind, sig.value.also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() })
        }
        val goodElsewhere = elsewhere.sign(good.layout)
        // A good assertion under an rpId the persona never committed, beside a bad one under the committed rpId.
        val mixed = relisted(good, listOf(committedButBad, goodElsewhere))
        val misled = graphOf(inception).merge(listOf(mixed), scheme)
        val control = graphOf(inception).with(good)
        assertAll(
            { assertEquals(listOf(goodElsewhere), misled.graph.statements.single { it.hash == good.hash }.signatures, "stored: the entry that verified") },
            { assertFalse(misled.graph.isValid(a.id), "a bad entry reveals nothing") },
            { assertTrue(control.isValid(a.id), "the control: the committed passkey's good assertion") },
        )
    }

    @Test
    fun passkeyCommitmentIsRevealedThroughItsCommittedKey() = runTest {
        val passkey = FakePasskey(60, "a.example")
        val inception = incept(1, recovery = listOf(passkey.committed))
        val p = inception.persona
        val causal = CausalFields.Recovery(passkey.key, listOf(entryOf(inception)))
        val byPasskey = Endorsement.signed(p, causal, a.id, Graphs.sealing(2), DeviceRank.Trusted, listOf(passkey))
        val graph = graphOf(inception).with(byPasskey)
        // A P-256 commitment to the same point would not be revealed by this assertion.
        val p256Inception = incept(1, recovery = listOf(CommittedKey(passkey.key, SignatureKind.P256, "")))
        val p256Causal = CausalFields.Recovery(passkey.key, listOf(entryOf(p256Inception)))
        val p256Copy = Endorsement.signed(p256Inception.persona, p256Causal, a.id, Graphs.sealing(2), DeviceRank.Trusted, listOf(passkey))
        val p256Revealed = graphOf(p256Inception).with(p256Copy).isValid(a.id)
        assertAll(
            { assertEquals(SignatureKind.WebAuthn, byPasskey.signatures.single().kind) },
            { assertEquals(mapOf(o.id to DeviceRank.Trusted, a.id to DeviceRank.Trusted), graph.validKeys) },
            { assertFalse(p256Revealed) },
            { assertTrue(graph.hasAuthorityAsRecovery(RecordedRecovery.Passkey(passkey.key, "a.example", null)), "the recovery method has authority, by its commitment") },
        )
    }

    @Test
    fun p256CommitmentNeverRevealsAPasskey() = runTest {
        val recoveryKey = key(70)
        val passkey = FakePasskey(70, "a.example")
        val inception = incept(1, recovery = listOf(CommittedKey(recoveryKey.id, SignatureKind.P256, "")))
        val p = inception.persona
        val causal = CausalFields.Recovery(recoveryKey.id, listOf(entryOf(inception)))
        val byPasskey = Endorsement.signed(p, causal, a.id, Graphs.sealing(2), DeviceRank.Trusted, listOf(passkey))
        // The control: the same body signed as the committed kind.
        val byKey = Endorsement.signed(p, causal, a.id, Graphs.sealing(2), DeviceRank.Trusted, listOf(recoveryKey.asStatementSigner()))
        val passkeyCounts = graphOf(inception).with(byPasskey).isValid(a.id)
        val keyCounts = graphOf(inception).with(byKey).isValid(a.id)
        val bothCount = graphOf(inception).with(byPasskey, byKey).isValid(a.id)
        val oneCopyBoth = graphOf(inception).with(relisted(byKey, byPasskey.signatures + byKey.signatures)).isValid(a.id)
        assertAll(
            { assertEquals(passkey.key, recoveryKey.id, "the rig: one point, two kinds") },
            { assertEquals(byKey.hash, byPasskey.hash) },
            { assertFalse(passkeyCounts) },
            { assertTrue(keyCounts) },
            { assertTrue(bothCount, "the committed kind is the stored entry") },
            { assertTrue(oneCopyBoth, "one copy listing the passkey's entry first: the committed kind is still the one stored") },
        )
    }

    @Test
    fun abandonNeedsTheTargetEarlierOnTheProposersChain() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val added = listOf(AmendedCommitment(CommitmentRole.Recovery, Commitment(ByteArray(Commitment.SIZE) { 0x11 })))
        val amendment = Amendment.signed(p, device(o, inception), added, emptyList(), listOf(o.asStatementSigner()))
        val after = Abandoned.signed(p, device(o, amendment), amendment.hash, listOf(o.asStatementSigner()))
        // An abandon at the amendment's own seq, on a fork of O's chain: not earlier, so not abandoned.
        val sameSeq = Abandoned.signed(p, device(o, inception), amendment.hash, listOf(o.asStatementSigner()))
        val merge = graphOf(inception).merge(listOf(amendment, after), scheme)
        assertAll(
            { assertTrue(after.abandons(amendment)) },
            { assertFalse(sameSeq.abandons(amendment)) },
            { assertEquals(listOf(amendment.hash, after.hash), merge.refused.map { it.hash }, "a v1 graph drops both kinds") },
            { assertEquals(listOf(inception.hash), merge.graph.statements.map { it.hash }) },
        )
    }

    @Test
    fun mergeIsIdempotentAndArrivalOrderFree() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val ob = endorse(p, o, device(o, oa), b.id, DeviceRank.Ordinary)
        val ac = endorse(p, a, device(a, null, listOf(oa)), c.id)
        val rev = revoke(p, o, device(o, ob, listOf(ac)), a.id)
        val all = listOf(oa, ob, ac, rev)
        val once = graphOf(inception).merge(all, scheme).graph
        val reversed = graphOf(inception).merge(all.reversed(), scheme).graph
        val oneByOne = all.shuffled(kotlin.random.Random(7)).fold(graphOf(inception)) { g, s -> g.with(s) }
        val twice = once.merge(all, scheme)
        assertAll(
            { assertEquals(mapOf(o.id to DeviceRank.Trusted, b.id to DeviceRank.Ordinary), once.validKeys, "the rig: a verdict that removed a chain") },
            { assertEquals(once.storedWires(), reversed.storedWires()) },
            { assertEquals(once.storedWires(), oneByOne.storedWires()) },
            { assertEquals(once.validKeys, reversed.validKeys) },
            { assertEquals(once.validKeys, oneByOne.validKeys) },
            { assertEquals(once.storedWires(), twice.graph.storedWires()) },
            { assertTrue(twice.added.isEmpty() && twice.refused.isEmpty() && twice.newForks.isEmpty()) },
        )
    }

    @Test
    fun forkIsKeptReportedAndRemovesNothing() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val ab = endorse(p, a, device(a, null, listOf(oa)), b.id)
        val ac = endorse(p, a, device(a, null, listOf(oa)), c.id)
        val unforked = graphOf(inception).with(oa, ab)
        val merge = unforked.merge(listOf(ac), scheme)
        val fork = merge.newForks.singleOrNull()
        assertAll(
            { assertEquals(Dot(a.id.replica, 1), (ac.causal as CausalFields.Device).dot) },
            { assertTrue(unforked.forks.isEmpty(), "the control: one statement per dot is no fork") },
            { assertEquals(a.id, fork?.key) },
            { assertEquals(setOf(ab.hash, ac.hash), setOf(fork?.first?.hash, fork?.second?.hash)) },
            { assertEquals(merge.newForks, merge.graph.forks) },
            { assertEquals(setOf(o.id, a.id, b.id, c.id), merge.graph.validKeys.keys, "both sides stand; nobody is removed") },
            { assertEquals(setOf(ab.hash, ac.hash, oa.hash, inception.hash), merge.graph.statements.map { it.hash }.toSet()) },
        )
    }

    @Test
    fun newEndorsementByAnotherDeviceIsReported() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val ab = endorse(p, a, device(a, null, listOf(oa)), b.id)
        val merge = graphOf(inception).merge(listOf(ab, oa), scheme)
        assertAll(
            { assertEquals(listOf(ab.hash), merge.endorsementsNotBy(setOf(o.id)).map { it.hash }) },
            { assertEquals(listOf(oa.hash), merge.endorsementsNotBy(setOf(a.id)).map { it.hash }) },
            { assertTrue(merge.endorsementsNotBy(setOf(o.id, a.id)).isEmpty()) },
        )
    }

    @Test
    fun destroyedPersonaHasNoValidKeysAndSaysSo() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val retired = retire(p, o, device(o, oa))
        val before = graphOf(inception).with(oa)
        val after = before.with(retired)
        assertAll(
            { assertFalse(before.isRetired) },
            { assertEquals(setOf(o.id, a.id), before.validKeys.keys) },
            { assertTrue(after.isRetired) },
            { assertTrue(after.validKeys.isEmpty()) },
            { assertFalse(after.isValid(o.id)) },
            { assertTrue(after.authorityContextAsDevice(o.id).isNotEmpty(), "the context still names what it signed from") },
        )
    }

    @Test
    fun deviceCannotRetireAPersonaWhoseRecoveryMethodIsStillBlinded() = runTest {
        val recoveryKey = key(70)
        val blinded = incept(1, recovery = listOf(CommittedKey(recoveryKey.id, SignatureKind.P256, "")))
        val open = incept(1)
        val byDevice = retire(blinded.persona, o, device(o, blinded))
        val control = retire(open.persona, o, device(o, open))
        val byRecovery = retire(blinded.persona, recoveryKey, CausalFields.Recovery(recoveryKey.id, listOf(entryOf(blinded))))
        val deviceRetired = graphOf(blinded).with(byDevice)
        val controlRetired = graphOf(open).with(control)
        val recoveryRetired = graphOf(blinded).with(byRecovery)
        assertAll(
            { assertFalse(deviceRetired.isRetired, "no statement has revealed the recovery method, and it still counts as one") },
            { assertTrue(deviceRetired.isValid(o.id)) },
            { assertTrue(controlRetired.isRetired, "the control: with no recovery method a device retires") },
            { assertTrue(recoveryRetired.isRetired, "the recovery method itself retires") },
        )
    }

    @Test
    fun anEndorsementOfACommittedRecoveryKeyDoesNotCount() = runTest {
        val recoveryKey = key(70)
        val inception = incept(1, recovery = listOf(CommittedKey(recoveryKey.id, SignatureKind.P256, "")))
        val p = inception.persona
        val ofRecovery = endorse(p, o, device(o, inception), recoveryKey.id)
        val control = endorse(p, o, device(o, inception), a.id)
        val endorsedRecovery = graphOf(inception).with(ofRecovery)
        val endorsedDevice = graphOf(inception).with(control)
        assertAll(
            { assertFalse(endorsedRecovery.isValid(recoveryKey.id), "nothing endorses a recovery method (rule 2), blinded or not") },
            { assertTrue(endorsedDevice.isValid(a.id)) },
        )
    }

    /**
     * The graph from the first-key-committed finding on #4019: O's inception commits O itself as a
     * P-256 recovery key, O endorses A, and A revokes O keeping A. It read O as a device for validity
     * and as a recovery method for revocation, so O could never be revoked. Under the ruling (option
     * a) that inception cannot be made, and its bytes, signed by O, do not decode, so it never
     * enters a graph and neither statement after it has one to join. The control builds the same
     * graph with another key committed, and there A's revocation of O stands.
     */
    @Test
    fun anInceptionCommittingItsOwnFirstKeyNeverEntersAGraph() = runTest {
        val recoveryKey = key(70)
        val control = incept(1, recovery = listOf(CommittedKey(recoveryKey.id, SignatureKind.P256, "")))
        val p = control.persona
        val oa = endorse(p, o, device(o, control), a.id)
        val aRevokesO = revoke(p, a, device(a, null, listOf(oa)), o.id, keep = listOf(a.id))
        val controlGraph = graphOf(control).with(oa, aRevokesO)

        // The control's layout with O's own commitment in place of the recovery key's, signed by O.
        val fields = assertNotNull(Layout.decode(control.layout, Inception.TAG, Inception.VERSION, Inception.FIELD_COUNT))
        val ownLayout = Layout.encode(
            Inception.TAG,
            Inception.VERSION,
            fields.withField(Inception.RECOVERY, PersonaStatementCodec.commitments(listOf(Commitment.of(o.id, control.salt)))),
        )
        val ownWire = PersonaStatementCodec.wire(ownLayout, listOf(o.asStatementSigner().sign(ownLayout)))
        val refused = refusalOf { incept(1, recovery = listOf(CommittedKey(o.id, SignatureKind.P256, ""))) }
        assertAll(
            { assertEquals(setOf(oa.hash, aRevokesO.hash), controlGraph.judged - control.hash, "the rig: both statements are judged") },
            { assertEquals(setOf(a.id), controlGraph.validKeys.keys, "control: A's revocation of O stands") },
            { assertTrue("first key" in assertNotNull(refused, "an inception committing O itself").message.orEmpty(), refused?.message) },
            { assertNull(PersonaStatement.decode(ownWire), "O's own signature over the layout is no inception either") },
        )
    }

    /**
     * The passkey half of ruling (a) (#4025). An inception cannot see that a passkey commitment is
     * to its own first key, since the commitment hides the key, so it is refused when a signature
     * opens it: O's passkey assertion is a recovery-form statement by a key the persona does not
     * commit, and its endorsement of C counts for nothing. The control is a passkey on another key,
     * committed in the same inception, whose endorsement of A counts.
     */
    @Test
    fun aPasskeyRevealOfTheFirstKeyOpensNoRecoveryMethod() = runTest {
        val ownPasskey = FakePasskey(1, "a.example")
        val otherPasskey = FakePasskey(60, "a.example")
        val inception = incept(1, recovery = listOf(ownPasskey.committed, otherPasskey.committed))
        val p = inception.persona
        val byOwn = Endorsement.signed(p, CausalFields.Recovery(ownPasskey.key, listOf(entryOf(inception))), c.id, Graphs.sealing(4), DeviceRank.Trusted, listOf(ownPasskey))
        val byOther = Endorsement.signed(p, CausalFields.Recovery(otherPasskey.key, listOf(entryOf(inception))), a.id, Graphs.sealing(2), DeviceRank.Trusted, listOf(otherPasskey))
        val graph = graphOf(inception).with(byOwn, byOther)
        val stored = graph.statements.single { it.hash == byOwn.hash }.signatures.single()
        assertAll(
            { assertEquals(o.id, ownPasskey.key, "the rig: the passkey's point is the first key") },
            { assertEquals(SignatureKind.WebAuthn to "a.example", stored.kind to stored.committedKey().rpId, "the rig: the stored entry is the committed passkey's assertion") },
            { assertEquals(setOf(byOwn.hash, byOther.hash), graph.judged - inception.hash, "the rig: both statements are judged") },
            { assertFalse(graph.isValid(c.id), "a reveal of the first key opens no recovery method") },
            { assertTrue(graph.isValid(a.id), "control: another key's committed passkey still reveals") },
            { assertTrue(graph.isValid(o.id), "the first key is still a device, and valid") },
        )
    }

    /**
     * The writer's side of #4025: [GraphTranslation.keyFor] never reads the first key as the
     * recovery method its passkey assertion would open. A revokes O; O signs once more, having seen
     * that, so O has no authority in its own context as a device. Read as a recovery method, O would
     * have authority whatever the devices did. This asks [PersonaGraph.hasAuthority] because it is
     * the writer's question keyFor answers; [PersonaGraph.isValid] never reads keyFor.
     */
    @Suppress("DEPRECATION") // The role-blind reading is what this pins, for as long as it ships.
    @Test
    fun theFirstKeyStaysADeviceToTheWriterAfterItsPasskeyAssertion() = runTest {
        val ownPasskey = FakePasskey(1, "a.example")
        val otherPasskey = FakePasskey(60, "a.example")
        val inception = incept(1, recovery = listOf(ownPasskey.committed, otherPasskey.committed))
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val aRevokesO = revoke(p, a, device(a, null, listOf(oa)), o.id, keep = listOf(a.id))
        val oAfter = endorse(p, o, device(o, oa, listOf(aRevokesO)), b.id)
        val byOwn = Endorsement.signed(p, CausalFields.Recovery(ownPasskey.key, listOf(entryOf(inception))), c.id, Graphs.sealing(4), DeviceRank.Trusted, listOf(ownPasskey))
        val byOther = Endorsement.signed(p, CausalFields.Recovery(otherPasskey.key, listOf(entryOf(inception))), c.id, Graphs.sealing(4), DeviceRank.Trusted, listOf(otherPasskey))
        val graph = graphOf(inception).with(oa, aRevokesO, oAfter, byOwn)
        val control = graph.with(byOther)
        assertAll(
            { assertEquals(setOf(oa.hash, aRevokesO.hash, oAfter.hash, byOwn.hash), graph.judged - inception.hash, "the rig: every statement is judged") },
            { assertFalse(graph.isValid(o.id), "the rig: A's revocation of O stands") },
            { assertFalse(graph.hasAuthority(o.id), "O is a device with no authority in its own context, not a recovery method") },
            { assertTrue(control.hasAuthority(otherPasskey.key), "control: another key's passkey reveal is a recovery method to the writer") },
        )
    }

    /** The recovery writer refuses to sign with the first key's passkey (#4025); another key's passkey signs. */
    @Test
    fun theRecoveryWriterRefusesThePasskeyOfTheFirstKey() = runTest {
        val ownPasskey = FakePasskey(1, "a.example")
        val otherPasskey = FakePasskey(60, "a.example")
        val graph = graphOf(incept(1, recovery = listOf(ownPasskey.committed, otherPasskey.committed)))
        val own = graph.endorseAsRecovery(ownPasskey, c.id, Graphs.sealing(4), DeviceRank.Trusted, recoveryIndex = emptyList())
        val other = graph.endorseAsRecovery(otherPasskey, c.id, Graphs.sealing(4), DeviceRank.Trusted, recoveryIndex = emptyList())
        val otherCounts = (other as? PersonaWrite.Written)?.let { graph.with(it.statement).isValid(c.id) }
        assertAll(
            { assertTrue("first key" in assertIs<PersonaWrite.Refused>(own).reason, own.toString()) },
            { assertEquals(true, otherCounts, "control: another key's passkey writes, and it counts: $other") },
        )
    }

    /**
     * The cost of #4025, as the spec states it: a persona whose only commitment is its first key's
     * passkey commits a recovery method nothing can open, so neither O's device retirement nor O's
     * passkey retirement stands, and the recovery writer will not sign the second. The control is a
     * persona committing another key's passkey, which that passkey retires.
     */
    @Test
    fun aPersonaCommittingOnlyItsFirstKeysPasskeyIsRetiredByNoMergedRetirement() = runTest {
        val ownPasskey = FakePasskey(1, "a.example")
        val inception = incept(1, recovery = listOf(ownPasskey.committed))
        val p = inception.persona
        val byPasskey = Retirement.signed(p, CausalFields.Recovery(ownPasskey.key, listOf(entryOf(inception))), listOf(ownPasskey))
        val byDevice = retire(p, o, device(o, inception))
        val graph = graphOf(inception).with(byPasskey, byDevice)
        val written = graphOf(inception).retireAsRecovery(ownPasskey)
        val otherPasskey = FakePasskey(60, "a.example")
        val controlInception = incept(1, recovery = listOf(otherPasskey.committed))
        val control = graphOf(controlInception).with(
            Retirement.signed(controlInception.persona, CausalFields.Recovery(otherPasskey.key, listOf(entryOf(controlInception))), listOf(otherPasskey)),
        )
        assertAll(
            { assertEquals(setOf(byPasskey.hash, byDevice.hash), graph.judged - inception.hash, "the rig: both retirements are judged") },
            { assertFalse(graph.isRetired, "neither retirement stands") },
            { assertEquals(setOf(o.id), graph.validKeys.keys) },
            { assertIs<PersonaWrite.Refused>(written) },
            { assertTrue(control.isRetired, "control: another key's committed passkey retires the persona") },
        )
    }

    /**
     * Rule 1: nothing that arrives later changes whether a statement counts. A committed P-256
     * recovery key signs a device-form endorsement; then a stranger's revocation, which itself
     * counts for nothing, names that key. The endorsement's standing must be the same either side
     * of the stranger's statement (review finding 2 on #4019).
     */
    @Test
    fun aLaterStatementNamingARecoveryKeyDoesNotChangeWhatItsDeviceFormStatementCounts() = runTest {
        val recoveryKey = key(70)
        val inception = incept(1, recovery = listOf(CommittedKey(recoveryKey.id, SignatureKind.P256, "")))
        val p = inception.persona
        val byRecoveryAsDevice = endorse(p, recoveryKey, device(recoveryKey, null, listOf(inception)), a.id)
        val strangersJunk = revoke(p, c, device(c, null, listOf(inception)), recoveryKey.id)
        val before = graphOf(inception).with(byRecoveryAsDevice)
        val after = before.with(strangersJunk)
        assertAll(
            { assertTrue(byRecoveryAsDevice.hash in before.judged, "the rig: the device-form statement is judged, not held") },
            { assertTrue(strangersJunk.hash in after.judged, "the rig: the stranger's statement is judged too") },
            { assertFalse(strangersJunk.hash in after.counted, "the stranger's statement counts for nothing") },
            { assertEquals(byRecoveryAsDevice.hash in before.counted, byRecoveryAsDevice.hash in after.counted, "standing is settled once") },
            { assertEquals(before.isValid(a.id), after.isValid(a.id)) },
        )
    }

    /**
     * [PersonaGraph.hasAuthorityAsDevice] says whether a statement signed from [PersonaGraph.authorityContextAsDevice]
     * stands, which the context's size cannot: it always names the inception. Each "no" arm signs
     * from its context and shows the statement does not count; each "yes" arm shows it does.
     */
    @Test
    fun hasAuthorityIsWhetherAStatementSignedFromTheAuthorityContextCounts() = runTest {
        val recoveryKey = key(70)
        val inception = incept(1, recovery = listOf(CommittedKey(recoveryKey.id, SignatureKind.P256, "")))
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val ob = endorse(p, o, device(o, oa), b.id, DeviceRank.Ordinary)
        val graph = graphOf(inception).with(oa, ob)
        val d = key(5)
        suspend fun signsAndCounts(by: DeviceKey): Boolean {
            val context = graph.authorityContextAsDevice(by.id)
            val previous = graph.lastOf(by.id)
            val seq = ((previous?.causal as? CausalFields.Device)?.dot?.seq ?: 0L) + 1
            val next = endorse(p, by, CausalFields.Device(Dot(by.id.replica, seq), previous?.hash, context), d.id)
            return graph.with(next).isValid(d.id)
        }
        val byRecovery = endorse(p, recoveryKey, CausalFields.Recovery(recoveryKey.id, graph.authorityContextAsRecovery(RecordedRecovery.P256(recoveryKey.id))), d.id)
        val counts = listOf(o, a, b, c).associate { it.id to signsAndCounts(it) }
        val recoveryCounts = graph.with(byRecovery).isValid(d.id)
        assertAll(
            { assertTrue(graph.hasAuthorityAsDevice(o.id), "the first key") },
            { assertEquals(true, counts[o.id]) },
            { assertTrue(graph.hasAuthorityAsDevice(a.id), "a trusted device") },
            { assertEquals(true, counts[a.id]) },
            { assertFalse(graph.hasAuthorityAsDevice(b.id), "an ordinary device") },
            { assertEquals(false, counts[b.id]) },
            { assertTrue(graph.authorityContextAsDevice(b.id).isNotEmpty(), "its context is not empty all the same") },
            { assertFalse(graph.hasAuthorityAsDevice(c.id), "a stranger") },
            { assertEquals(false, counts[c.id]) },
            { assertTrue(graph.hasAuthorityAsRecovery(RecordedRecovery.P256(recoveryKey.id)), "a recovery method that has signed nothing yet") },
            { assertTrue(recoveryCounts) },
        )
    }

    @Test
    fun aRevokedDeviceStillHasAuthorityInItsOwnContextAndARetiredOneHasNone() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val revokesA = revoke(p, o, device(o, oa), a.id)
        val revoked = graphOf(inception).with(oa, revokesA)
        val retiredBy = retire(p, o, device(o, oa))
        val retired = graphOf(inception).with(oa, retiredBy)
        assertAll(
            { assertFalse(revoked.isValid(a.id), "the rig: a is revoked") },
            { assertTrue(revoked.hasAuthorityAsDevice(a.id), "and still revokes its revoker from what made it a key") },
            { assertTrue(retired.isRetired, "the rig: the persona is retired") },
            { assertFalse(retired.hasAuthorityAsDevice(o.id), "its retirement is in everything o signs from") },
        )
    }

    @Test
    fun lastOfAndAuthorityContextFollowTheHonestWrite() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val graph = graphOf(inception).with(oa)
        val context = graph.authorityContextAsDevice(o.id)
        val next = endorse(p, o, CausalFields.Device(Dot(o.id.replica, 3), oa.hash, context), b.id)
        val nextCounts = graph.with(next).isValid(b.id)
        assertAll(
            { assertEquals(oa.hash, graph.lastOf(o.id)?.hash) },
            { assertNull(graph.lastOf(b.id)) },
            { assertEquals(listOf(entryOf(oa)), context) },
            { assertTrue(nextCounts, "a statement signed from the authority context is judged at once") },
        )
    }

    /**
     * A device-form statement's layout fixes its proposer's kind as P-256 (its dot is a device
     * key's), so a passkey assertion by the same point is never checked, and a copy carrying only
     * that is refused and not stored.
     */
    @Test
    fun aDeviceFormStatementTakesNoPasskeyAssertionFromItsProposer() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val plain = endorse(p, o, device(o, inception), a.id)
        val passkey = FakePasskey(1, "a.example")
        val asPasskey = relisted(plain, listOf(passkey.sign(plain.layout)))
        val merge = graphOf(inception).merge(listOf(asPasskey), scheme)
        val control = graphOf(inception).merge(listOf(plain), scheme)
        assertAll(
            { assertEquals(o.id, passkey.key, "the rig: the passkey is the proposer's own point") },
            { assertEquals(plain.hash, asPasskey.hash) },
            { assertEquals(SignatureKind.WebAuthn, asPasskey.signatures.single().kind) },
            { assertEquals(listOf(asPasskey.hash), merge.refused.map { it.hash }, "no good P-256 signature by its proposer: refused") },
            { assertEquals(listOf(inception.hash), merge.graph.statements.map { it.hash }, "and not stored") },
            { assertFalse(merge.graph.isValid(a.id)) },
            { assertTrue(control.refused.isEmpty(), "the control: the P-256 original is taken in") },
            { assertTrue(control.graph.isValid(a.id)) },
        )
    }

    /** A fork stays in [PersonaGraph.forks] after the next merge, and only the merge that found it reports it as new. */
    @Test
    fun aForkIsNewOnlyInTheMergeThatFoundIt() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val ab = endorse(p, a, device(a, null, listOf(oa)), b.id)
        val ac = endorse(p, a, device(a, null, listOf(oa)), c.id)
        val found = graphOf(inception).with(oa, ab).merge(listOf(ac), scheme)
        val later = found.graph.merge(listOf(endorse(p, o, device(o, oa), key(5).id)), scheme)
        assertAll(
            { assertEquals(1, found.newForks.size, "the rig: the merge that brought the fork reports it") },
            { assertEquals(found.newForks, later.graph.forks, "the fork is still there after the next merge") },
            { assertEquals(1, later.added.size, "the rig: the next merge added a statement") },
            { assertTrue(later.newForks.isEmpty(), "and does not report the fork again") },
        )
    }

    /**
     * Ready is decided before the rules see anything (the class KDoc): a statement whose context
     * entry names a hash at the wrong seq, or names a statement that is itself held, is held and
     * never handed to the rules. The engine would hold each too, so [PersonaGraph.held] alone
     * cannot tell; [PersonaGraph.judged] can. A `prev` needs no arm of its own: a device-form
     * statement's context must name its `prev` at `seq - 1`, or it does not encode.
     */
    @Test
    fun theRulesAreHandedNoStatementWhoseContextIsIncomplete() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val wrongSeq = endorse(p, a, CausalFields.Device(Dot(a.id.replica, 1), null, listOf(ContextEntry(o.id.replica, 5, oa.hash))), b.id)
        val junk = StatementHash(ByteArray(StatementHash.SIZE) { 0x77 })
        val heldBelow = endorse(p, c, CausalFields.Device(Dot(c.id.replica, 1), null, listOf(entryOf(oa), ContextEntry(b.id.replica, 1, junk))), key(5).id)
        val onHeld = endorse(p, a, device(a, null, listOf(oa, heldBelow)), key(6).id)
        val graph = graphOf(inception).with(oa, wrongSeq, heldBelow, onHeld)
        val control = graphOf(inception).with(oa, endorse(p, a, device(a, null, listOf(oa)), b.id))
        assertAll(
            { assertEquals(setOf(wrongSeq.hash, heldBelow.hash, onHeld.hash), graph.held.map { it.hash }.toSet()) },
            { assertEquals(setOf(inception.hash, oa.hash), graph.judged, "the rules saw none of the held") },
            { assertTrue(control.isValid(b.id), "the control: the same entry at the right seq is judged and counts") },
        )
    }
}
