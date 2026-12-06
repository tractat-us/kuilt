@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.PersonaDeviceKey
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StatementSignature
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.revoke
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.session.admit.ReturnKind
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * A persona hosts (personas Task 5.5). A host acting as a persona issues its passes in the
 * persona's name, so any device of the persona that is valid for it now honours them; a member
 * admitted as a persona is issued a pass to its persona, and its departure is remembered under the
 * persona, so any device of it comes back on it. A host acting as its device keeps its passes, as
 * before, to itself.
 *
 * The hosts here are real rooms driven one admit frame at a time ([rawHost]); every joiner is a
 * hand-built one, so the test chooses each pass it presents.
 */
class PersonaHostTablesTest {
    private val bob = PeerId("bob")
    private val dave = PeerId("dave")

    /**
     * Bob is admitted by the persona's laptop and handed a pass in the persona's name. Later the
     * persona's phone hosts the same room under a policy that admits nobody: Bob comes back on the
     * laptop's pass, unvetted. The control, Bob without the pass, is refused by that policy.
     */
    @Test
    fun passIssuedByLaptopAdmitsThroughPhone() = runTest {
        val p = hostPersona()
        val laptopHost = rawHost(joiners = setOf(bob), store = p.laptopStore, actAs = p.laptopActs(), admission = admitting())
        laptopHost.admit(bob, TEST_DEVICE_A, nonce = 1)
        val pass = laptopHost.passesTo(bob).last()
        laptopHost.room.leave()

        val onPass = phoneHostSees(p, grants = listOf(pass))
        val without = phoneHostSees(p, grants = emptyList())
        assertAll(
            { assertEquals(GrantAuthority.Persona(p.id, p.laptop.id), pass.issuer, "the laptop issued it in the persona's name") },
            { assertEquals(GrantSubject.Key(TEST_DEVICE_A.id), pass.subject, "to Bob's key, since Bob acts as his device") },
            { assertEquals(emptyList(), onPass.asked, "the phone let Bob back in without asking its policy") },
            { assertNotNull(onPass.seated, "on the laptop's pass") },
            { assertEquals(listOf("bob"), without.asked, "control: without the pass Bob is a newcomer") },
            { assertNull(without.seated, "and its policy refuses him") },
        )
    }

    /**
     * The phone revokes the laptop. Every pass the laptop issued in the persona's name is void from
     * then on, at whichever device of the persona hosts. Bob, holding the laptop's later pass and the
     * phone's earlier one side by side (one per signing device, the ruling of 2026-12-03), comes back
     * on the phone's. The laptop's pass alone lets him in nowhere.
     */
    @Test
    fun revokingTheHostingDeviceVoidsItsPasses() = runTest {
        val p = hostPersona()
        val phonePass = passFrom(p.phoneStore, p.phoneActs())
        testScheduler.advanceTimeBy(1_000)
        val laptopPass = passFrom(p.laptopStore, p.laptopActs())
        val trustedBefore = phoneHostSees(p, grants = listOf(laptopPass))
        p.revokeLaptop()

        val laptopOnly = phoneHostSees(p, grants = listOf(laptopPass))
        val both = phoneHostSees(p, grants = listOf(laptopPass, phonePass))
        assertAll(
            { assertTrue(laptopPass.issuedAt > phonePass.issuedAt, "rig: the laptop's pass is the later one") },
            { assertNotNull(trustedBefore.seated, "control: before the revocation the laptop's pass admits Bob") },
            { assertEquals(listOf("bob"), laptopOnly.asked, "the revoked laptop's pass is not trusted, so Bob is vetted") },
            { assertNull(laptopOnly.seated, "and refused") },
            { assertEquals(emptyList(), both.asked, "beside it, the phone's pass lets Bob back in unvetted") },
            { assertNotNull(both.seated, "on the phone's pass") },
        )
    }

    /**
     * A revoked sibling's passes do not use up the host's signature checks. Bob holds more passes from
     * the laptop, all newer, than the host checks per proof, and one older pass from the phone, which
     * he presents last. Once the laptop is revoked its passes are set aside before any signature is
     * checked, so the phone's is reached and lets him in unvetted. The control is the same pile before
     * the revocation, where the laptop's newest lets him in.
     */
    @Test
    fun aRevokedSiblingsNewerPassesDoNotCrowdOutAValidOne() = runTest {
        val p = hostPersona()
        val phonePass = passFrom(p.phoneStore, p.phoneActs())
        val laptopPasses = (1..checkedPerProof + 1).map {
            testScheduler.advanceTimeBy(1_000)
            passFrom(p.laptopStore, p.laptopActs())
        }.reversed()
        val pile = laptopPasses + phonePass
        val before = phoneHostSees(p, grants = pile)
        p.revokeLaptop()
        val after = phoneHostSees(p, grants = pile)
        assertAll(
            { assertTrue(laptopPasses.all { it.issuedAt > phonePass.issuedAt }, "rig: every laptop pass is newer than the phone's") },
            { assertEquals(checkedPerProof + 1, laptopPasses.size, "rig: more laptop passes than the host checks") },
            { assertNotNull(before.seated, "control: before the revocation the pile lets Bob in") },
            { assertEquals(emptyList(), after.asked, "after it, the phone's pass is still reached, and Bob is not vetted") },
            { assertNotNull(after.seated, "but let back in") },
        )
    }

    /**
     * The phone is already hosting, and its cache already holds the persona from an earlier joiner's
     * check, when it revokes the laptop. The next pass the laptop issued is void at once: the host
     * reads its own persona again before every check, so the cache it judges by gains the revocation
     * without a restart. The control is Dave, whom the laptop also passed, coming back before the
     * revocation, and let in unvetted.
     */
    @Test
    fun aRevocationMadeWhileHostingVoidsTheLaptopsPassAtOnce() = runTest {
        val p = hostPersona()
        val bobsPass = passFrom(p.laptopStore, p.laptopActs())
        val davesPass = passFrom(p.laptopStore, p.laptopActs(), device = davesDevice)
        val asked = mutableListOf<String>()
        val policy = AdmissionPolicy { request ->
            asked += request.displayName
            if (request.displayName == "carol") AdmissionDecision.Admit(GrantTerms(1.hours)) else AdmissionDecision.Reject(RejectCode.Unspecified)
        }
        val carol = PeerId("carol")
        val host = rawHost(joiners = setOf(bob, carol, dave), store = p.phoneStore, actAs = p.phoneActs(), admission = HostAdmission(policy, RevocationList.inMemory(), fakePersonaCache()))
        host.admit(carol, TEST_DEVICE_B, nonce = 1)
        host.admit(dave, davesDevice, nonce = 2, grants = listOf(davesPass))
        val daveBefore = host.member(dave)
        p.revokeLaptop()
        host.admit(bob, TEST_DEVICE_A, nonce = 3, grants = listOf(bobsPass))
        assertAll(
            { assertNotNull(host.member(carol), "rig: Carol was admitted, so the cache held the persona before the revocation") },
            { assertNotNull(daveBefore, "control: before it, Dave comes back on the laptop's pass") },
            { assertEquals(listOf("carol", "bob"), asked, "after it, Bob on the laptop's pass is vetted") },
            { assertNull(host.member(bob), "and refused") },
        )
        host.room.leave()
    }

    /**
     * A host acting as its device issues passes as itself, and only it honours them: another device's
     * host vets the bearer. Its passes name a persona joiner's persona.
     */
    @Test
    fun deviceHostKeepsPerDevicePasses() = runTest {
        val g = guestPersona()
        val host = rawHost(joiners = setOf(bob, dave), admission = admitting())
        host.admit(bob, TEST_DEVICE_A, nonce = 1)
        host.knockAs(dave, g.phone.key, g.id, g.proof(g.phone.key), nonce = 2)
        val toBob = host.passesTo(bob).last()
        val toDave = host.passesTo(dave).last()
        host.room.leave()

        val elsewhere = rawHost(joiners = setOf(bob), store = fakeKeyStore(HOST_DEVICE + 70), admission = refusingAll())
        elsewhere.admit(bob, TEST_DEVICE_A, nonce = 4, grants = listOf(toBob))
        val atAnotherDevice = elsewhere.member(bob)
        elsewhere.room.leave()
        assertAll(
            { assertEquals(GrantAuthority.Key(host.hostKey), toBob.issuer, "issued as the host's key") },
            { assertEquals(GrantSubject.Key(TEST_DEVICE_A.id), toBob.subject, "to Bob's key") },
            { assertEquals(GrantSubject.Persona(g.id), toDave.subject, "to the persona of a persona joiner") },
            { assertEquals(GrantAuthority.Key(host.hostKey), toDave.issuer, "still as the host's key") },
            { assertNull(atAnotherDevice, "another device's host does not honour it") },
        )
    }

    /**
     * Bob's laptop, admitted as his persona, leaves. His phone, another device of the persona, comes
     * back under a new peer id, presenting nothing, to a host whose policy admits nobody: the host's
     * record of the departure is the persona's, so the phone takes it back, unvetted, announced as
     * returning under the laptop's old id. The control, a device of another persona, is refused.
     */
    @Test
    fun heldSeatReturnsToAnotherDeviceOfThePersona() = runTest {
        val g = guestPersona()
        val other = guestPersona(device = 61, seed = 7)
        var asked = 0
        val policy = AdmissionPolicy { if (asked++ == 0) AdmissionDecision.Admit(GrantTerms(1.hours)) else AdmissionDecision.Reject(RejectCode.Unspecified) }
        val erin = PeerId("erin")
        val carol = PeerId("carol")
        val host = rawHost(joiners = setOf(erin, dave, carol), admission = HostAdmission(policy, RevocationList.inMemory(), fakePersonaCache()))
        host.knockAs(erin, g.laptop, g.id, g.proof(g.laptop), nonce = 1)
        val laptopSeated = host.member(erin)
        host.say(erin, AdmitMessage.Goodbye)
        host.knockAs(dave, g.phone.key, g.id, g.proof(g.phone.key), nonce = 2)
        host.knockAs(carol, other.phone.key, other.id, other.proof(other.phone.key), nonce = 3)
        val direct = host.sentTo(dave).filterIsInstance<AdmitMessage.Welcome>().lastOrNull { it.assignedPeerId == dave.value }
        assertAll(
            { assertNotNull(laptopSeated, "rig: the laptop was admitted as the persona") },
            { assertEquals(2, asked, "the policy was asked about the laptop and the stranger, not the phone") },
            { assertEquals(g.id, host.member(dave)?.persona, "the phone is seated as the persona") },
            { assertEquals(ReturnKind.Returning, direct?.returnKind, "as a return") },
            { assertEquals(erin.value, direct?.previousPeerId, "under the laptop's old id") },
            { assertNull(host.member(carol), "control: another persona's device is refused") },
        )
        host.room.leave()
    }

    /**
     * #4101's I3: a pass issued to a member admitted as a persona pins that persona in the host's
     * cache, so its entry, and any revocation in it, is never evicted while the pass may come back.
     * The cache here holds one entry; a second persona's member, admitted after, would otherwise push
     * the first out.
     */
    @Test
    fun aPassToAPersonaMemberPinsItsPersona() = runTest {
        val g = guestPersona()
        val other = guestPersona(device = 61, seed = 7)
        val personas = fakePersonaCache(bound = 1)
        val carol = PeerId("carol")
        val host = rawHost(joiners = setOf(erin, carol), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas))
        host.knockAs(erin, g.laptop, g.id, g.proof(g.laptop), nonce = 1)
        host.knockAs(carol, other.phone.key, other.id, other.proof(other.phone.key), nonce = 2)
        assertAll(
            { assertEquals(GrantSubject.Persona(g.id), host.passesTo(erin).last().subject, "rig: Erin's pass names its persona") },
            { assertNotNull(host.member(carol), "rig: the second persona's member was admitted") },
            { assertNotNull(personas.graph(g.id), "the persona Erin was passed as is still cached") },
        )
        host.room.leave()
    }

    /**
     * A member admitted as a persona is passed back in on a pass naming the persona, which any valid
     * device of it can present. The host revokes members by their persona (the ruling of 2026-12-01),
     * so revoking the persona voids that pass: the same laptop on the same pass is vetted, and
     * refused. The control is the pass presented before the revocation, let in unvetted.
     */
    @Test
    fun aPersonaMembersPassIsVoidOnceItsPersonaIsRevoked() = runTest {
        val g = guestPersona()
        val revocations = RevocationList.inMemory()
        val asked = mutableListOf<String>()
        val policy = AdmissionPolicy { request ->
            asked += request.displayName
            if (asked.size == 1) AdmissionDecision.Admit(GrantTerms(1.hours)) else AdmissionDecision.Reject(RejectCode.Unspecified)
        }
        val before = PeerId("erin-before")
        val after = PeerId("erin-after")
        val host = rawHost(joiners = setOf(erin, before, after), admission = HostAdmission(policy, revocations, fakePersonaCache()))
        host.knockAs(erin, g.laptop, g.id, g.proof(g.laptop), nonce = 1)
        val pass = host.passesTo(erin).last()
        val first = host.member(erin)
        host.say(erin, AdmitMessage.Goodbye)
        host.knockAs(before, g.laptop, g.id, g.proof(g.laptop), nonce = 2, grants = listOf(pass))
        val backBefore = host.member(before)
        host.say(before, AdmitMessage.Goodbye)
        testScheduler.advanceTimeBy(1_000)
        revocations.revoke(GrantSubject.Persona(g.id), notBefore = testScheduler.currentTime + 1)
        host.knockAs(after, g.laptop, g.id, g.proof(g.laptop), nonce = 3, grants = listOf(pass))
        assertAll(
            { assertEquals(GrantSubject.Persona(g.id), pass.subject, "rig: a persona member's pass names its persona") },
            { assertEquals(g.id, first?.persona, "rig: the laptop was admitted as the persona first") },
            { assertEquals(g.id, backBefore?.persona, "control: before the revocation the pass lets it back in") },
            { assertEquals(listOf("erin", "erin-after"), asked, "after it, the laptop on the same pass is vetted") },
            { assertNull(host.member(after), "and refused") },
        )
        host.room.leave()
    }

    /**
     * The seat half of the same ruling: a persona member still holding its seat says Hello again after
     * its persona is revoked, and does not get the seat back. Its own key was never revoked, so only the
     * persona's cutoff can release the seat: it goes, and the policy is asked about the member as a
     * newcomer. The control is the same Hello before the revocation, which restores the seat unasked.
     */
    @Test
    fun aPersonaMembersHeldSeatGoesToThePolicyOnceItsPersonaIsRevoked() = runTest {
        val g = guestPersona()
        val revocations = RevocationList.inMemory()
        val asked = mutableListOf<String>()
        val policy = AdmissionPolicy { request ->
            asked += request.displayName
            AdmissionDecision.Admit(GrantTerms(1.hours))
        }
        val host = rawHost(joiners = setOf(erin), admission = HostAdmission(policy, revocations, fakePersonaCache()))
        fun memberships() = host.sentTo(erin).filterIsInstance<AdmitMessage.Welcome>().filter { it.assignedPeerId == erin.value }.map { it.membership }
        host.knockAs(erin, g.laptop, g.id, g.proof(g.laptop), nonce = 1)
        val first = memberships().last()
        host.advanceKeeping(alive = setOf(erin), duration = 100.milliseconds)
        host.knockAs(erin, g.laptop, g.id, g.proof(g.laptop), nonce = 2)
        val restored = memberships().last()
        val askedBefore = asked.toList()
        host.advanceKeeping(alive = setOf(erin), duration = 100.milliseconds)
        revocations.revoke(GrantSubject.Persona(g.id), notBefore = testScheduler.currentTime)
        val mark = host.events.mark()
        host.knockAs(erin, g.laptop, g.id, g.proof(g.laptop), nonce = 3)
        val edges = host.events.edgesSince(mark)
        assertAll(
            { assertEquals(listOf("erin"), askedBefore, "control: before the revocation the Hello restored the seat unasked") },
            { assertEquals(first, restored, "control: under the same membership") },
            { assertNull(revocations.notBefore(g.laptop.id), "rig: the laptop's own key is not revoked") },
            { assertEquals(listOf("erin", "erin"), asked, "after it, the policy is asked about the member again") },
            { assertTrue(edges.any { it is MembershipEvent.Left && it.peerId == erin }, "the seat is released: $edges") },
            { assertTrue(edges.any { it is MembershipEvent.Joined && it.member.id == erin }, "and it joins as a new member: $edges") },
            { assertTrue(memberships().last() != first, "under a new membership, not the old one restored") },
        )
        host.room.leave()
    }

    /**
     * A1: a persona proof among whose statements is one this host cannot read for its algorithm is
     * refused with [RejectCode.UnsupportedAlgorithm], terminally, rather than as an unproven persona.
     * Here the endorsement of the laptop is signed by a kind this build does not know. The controls:
     * the same proof unaltered is admitted, and one with the endorsement truncated is
     * [RejectCode.PersonaUnproven], so the code follows the algorithm, not any defect.
     */
    @Test
    fun statementWithAnUnsupportedAlgorithmIsRejectedWithItsCode() = runTest {
        val g = guestPersona()
        val shows = g.proof(g.laptop)
        val endorsement = shows.indexOfLast { PersonaStatement.decode(it) !is us.tractat.kuilt.identity.Inception }
        val unknownKind = shows.toMutableList().also { it[endorsement] = withUnknownSignatureKind(it[endorsement]) }
        val truncated = shows.toMutableList().also { it[endorsement] = it[endorsement].copyOf(it[endorsement].size - 1) }
        suspend fun codeFor(statements: List<ByteArray>, nonce: Byte): Pair<List<RejectCode>, Member?> {
            val host = rawHost(joiners = setOf(erin), admission = admitting())
            host.knockAs(erin, g.laptop, g.id, statements, nonce)
            return (host.rejectsTo(erin).map { it.code } to host.member(erin)).also { host.room.leave() }
        }
        val (unsupported, _) = codeFor(unknownKind, 1)
        val (malformed, _) = codeFor(truncated, 2)
        val (_, honest) = codeFor(shows, 3)
        assertAll(
            { assertTrue(endorsement > 0, "rig: the proof holds an endorsement after the inception") },
            { assertEquals(listOf<RejectCode>(RejectCode.UnsupportedAlgorithm), unsupported, "an unknown signature kind is said so") },
            { assertEquals(false, RejectCode.UnsupportedAlgorithm.retryable, "terminally") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), malformed, "control: a malformed statement is an unproven persona") },
            { assertEquals(g.id, honest?.persona, "control: the proof unaltered admits") },
        )
    }

    // ── Rigs ──────────────────────────────────────────────────────────────────

    private val erin = PeerId("erin")

    // How many passes a host checks per proof: SeamRoom's MAX_PRESENTED_PASSES.
    private val checkedPerProof = 8

    // Dave's own device, distinct from every other key here.
    private val davesDevice: DeviceKey = fakeDeviceKey(102)

    private fun admitting(): HostAdmission =
        HostAdmission(AdmissionPolicy { AdmissionDecision.Admit(GrantTerms(1.hours)) }, RevocationList.inMemory(), fakePersonaCache())

    private fun refusingAll(): HostAdmission =
        HostAdmission(AdmissionPolicy { AdmissionDecision.Reject(RejectCode.Unspecified) }, RevocationList.inMemory(), fakePersonaCache())

    /** What a phone host whose policy admits nobody did with Bob presenting [grants]: who it asked, and his seat. */
    private class Seen(val asked: List<String>, val seated: Member?)

    private suspend fun TestScope.phoneHostSees(p: HostPersona, grants: List<Grant>): Seen {
        val asked = mutableListOf<String>()
        val policy = AdmissionPolicy { request ->
            asked += request.displayName
            AdmissionDecision.Reject(RejectCode.Unspecified)
        }
        val host = rawHost(joiners = setOf(bob), store = p.phoneStore, actAs = p.phoneActs(), admission = HostAdmission(policy, RevocationList.inMemory(), fakePersonaCache()))
        host.admit(bob, TEST_DEVICE_A, nonce = 9, grants = grants)
        return Seen(asked.toList(), host.member(bob)).also { host.room.leave() }
    }

    /** The pass a host on [store] acting as [actAs] issues Bob, as [device]. */
    private suspend fun TestScope.passFrom(store: DeviceKeyStore, actAs: ActAs, device: DeviceKey = TEST_DEVICE_A): Grant {
        val host = rawHost(joiners = setOf(bob), store = store, actAs = actAs, admission = admitting())
        host.admit(bob, device, nonce = 1)
        return host.passesTo(bob).last().also { host.room.leave() }
    }

    /**
     * The host's persona: minted on a phone, which endorsed a laptop into it. Each device holds the
     * persona in a store of its own, so each can host as it.
     */
    private class HostPersona(
        val phoneStore: DeviceKeyStore,
        val phonePersonas: PersonaStore,
        val phone: StoredPersona,
        val laptopStore: DeviceKeyStore,
        val laptopPersonas: PersonaStore,
        val laptop: PersonaDeviceKey,
    ) {
        val id: PersonaId get() = phone.id

        fun phoneActs(): ActAs = ActAs.Persona(phone, phonePersonas)

        fun laptopActs(): ActAs = ActAs.Persona(checkNotNull(laptopPersonas.personas().single { it.id == id }), laptopPersonas)

        /** The phone revokes the laptop, in its own store. */
        suspend fun revokeLaptop() {
            val graph = checkNotNull(phonePersonas.graph(id))
            val written = assertIs<PersonaWrite.Written<*>>(graph.revoke(phone.key, laptop.id))
            phonePersonas.merge(id, listOf(written.statement))
        }
    }

    private suspend fun hostPersona(): HostPersona {
        val phoneStore = fakeKeyStore(HOST_DEVICE)
        val phonePersonas = PersonaStore.open(InMemoryDurableStore(), phoneStore, phoneStore.keyScheme)
        val phone = phonePersonas.mint(Random(3))
        val laptopStore = fakeKeyStore(HOST_DEVICE + 1)
        val laptop = laptopStore.newPersonaKey()
        assertIs<PersonaWrite.Written<*>>(phonePersonas.endorse(phone.id, phone.key, laptop.id, laptop.sealingKey, DeviceRank.Trusted))
        val laptopPersonas = PersonaStore.open(InMemoryDurableStore(), laptopStore, laptopStore.keyScheme)
        assertNotNull(laptopPersonas.adopt(laptop, checkNotNull(phonePersonas.graph(phone.id))), "rig: the laptop adopts the persona")
        return HostPersona(phoneStore, phonePersonas, phone, laptopStore, laptopPersonas, laptop)
    }

    /** A guest's persona, minted on a phone that endorsed a laptop into it. */
    private class GuestPersona(val personas: PersonaStore, val phone: StoredPersona, val laptop: PersonaDeviceKey) {
        val id: PersonaId get() = phone.id

        /** What a room acting as the persona on [key]'s device shows a host. */
        fun proof(key: DeviceKey): List<ByteArray> =
            checkNotNull(personas.graph(id)).proofFor(key.id, hostHasSeen = emptySet(), budgetBytes = 16 * 1024).statements.map { it.wire }
    }

    private suspend fun guestPersona(device: Int = 51, seed: Int = 5): GuestPersona {
        val store = fakeKeyStore(device)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val phone = personas.mint(Random(seed))
        val laptop = fakeKeyStore(device + 1).newPersonaKey()
        assertIs<PersonaWrite.Written<*>>(personas.endorse(phone.id, phone.key, laptop.id, laptop.sealingKey, DeviceRank.Trusted))
        return GuestPersona(personas, phone, laptop)
    }

    /**
     * One exchange from [from] proving [device] as [claimed], showing [statements] and presenting
     * [grants].
     */
    private suspend fun RawHost.knockAs(
        from: PeerId,
        device: DeviceKey,
        claimed: PersonaId,
        statements: List<ByteArray>,
        nonce: Byte,
        grants: List<Grant> = emptyList(),
    ) {
        say(from, hello(from.value, device.id, nonce))
        val challenge = assertNotNull(challengesTo(from).lastOrNull(), "rig: ${from.value}'s Hello drew a challenge")
        val proof = AdmissionProof.signV2(device, claimed, challenge.roomId, challenge.hostKey, challenge.hostPersona, KEY_SEAT_HOST.value, from.value, null, challenge.hostNonce)
        say(from, AdmitMessage.Proof(proof.wire, grants.map { it.wire }, statements))
    }

    /**
     * [wire] with its last signature's kind byte set to one this build does not know: the signer
     * list ends with the kind, the value's `u16` length, and the value.
     */
    private fun withUnknownSignatureKind(wire: ByteArray): ByteArray {
        val last: StatementSignature = checkNotNull(PersonaStatement.decode(wire)).signatures.last()
        val kindAt = wire.size - last.value.size - 3
        return wire.copyOf().also { it[kindAt] = 0x7f }
    }
}
