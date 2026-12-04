@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaDeviceKey
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.Retirement
import us.tractat.kuilt.identity.Revocation
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.endorse
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.retire
import us.tractat.kuilt.identity.revoke
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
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

/**
 * A host keeps a persona cache (personas Task 5.4): what joiners showed it about their personas is
 * merged into [HostAdmission.personas] once judged, and every later joiner of that persona is judged
 * against it. So a revocation or retirement that one device carried refuses another device whose own
 * statements leave it out, and it is read when the host decides, never at the Hello (ProVerif finding
 * F5).
 *
 * The persona here is minted on a phone, which endorsed a laptop. The laptop's proof is taken before
 * the phone revokes it, which is all a stolen laptop would ever show.
 */
class PersonaCacheRoomTest {
    private val bob = PeerId("bob")
    private val carol = PeerId("carol")
    private val dave = PeerId("dave")
    private val erin = PeerId("erin")
    private val frank = PeerId("frank")

    // ── A revocation, from whoever carried it ─────────────────────────────────

    /**
     * Carol shows the phone's proof with its revocation of the laptop as news, and the host's policy
     * refuses Carol. The revocation stands, so it is merged all the same, and the laptop, which got in
     * as Erin before it, is refused as Dave after it on the same statements.
     */
    @Test
    fun revocationFromARefusedJoinerIsStillMerged() = runTest {
        val f = phoneAndLaptop()
        val personas = cache()
        val notCarol = AdmissionPolicy { if (it.displayName == "carol") AdmissionDecision.Reject(RejectCode.Unspecified) else AdmissionDecision.Admit(GrantTerms(1.hours)) }
        val host = rawHost(joiners = setOf(bob, carol, dave, erin), admission = HostAdmission(notCarol, RevocationList.inMemory(), personas))
        val laptopShows = f.proof(f.laptop)

        host.knock(bob, f.phone.key, f.phone.id, f.proof(f.phone.key), nonce = 1)
        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 2)
        val laptopBefore = host.member(erin)?.persona
        val carolShows = f.revokeLaptop().let { f.proof(f.phone.key) }
        host.knock(carol, f.phone.key, f.phone.id, carolShows, nonce = 3)
        host.knock(dave, f.laptop, f.phone.id, laptopShows, nonce = 4)
        assertAll(
            { assertEquals(f.phone.id, host.member(bob)?.persona, "rig: the phone was admitted, so the persona is cached") },
            { assertEquals(f.phone.id, laptopBefore, "control: the laptop's statements admit it before the revocation is heard") },
            { assertTrue(carolShows.any { PersonaStatement.decode(it) is Revocation }, "rig: Carol showed the revocation") },
            { assertEquals(listOf<RejectCode>(RejectCode.Unspecified), host.rejectsTo(carol).map { it.code }, "rig: the policy refused Carol") },
            { assertEquals(false, personas.graph(f.phone.id)?.isValid(f.laptop.id), "the refused joiner's revocation is in the cache") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(dave).map { it.code }, "and the laptop is refused after it") },
            { assertNull(host.member(dave), "and seated nowhere") },
        )
        host.room.leave()
    }

    /**
     * The phone comes back after revoking the laptop and is admitted; its proof carried the revocation.
     * The laptop, admitted before as Erin, is refused as Dave on the statements it showed then.
     */
    @Test
    fun revokedPersonaKeyIsRefusedOnceTheHostHeardTheRevocation() = runTest {
        val f = phoneAndLaptop()
        val personas = cache()
        val host = rawHost(joiners = setOf(bob, dave, erin), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas))
        val laptopShows = f.proof(f.laptop)

        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 1)
        val laptopBefore = host.member(erin)?.persona
        f.revokeLaptop()
        host.knock(bob, f.phone.key, f.phone.id, f.proof(f.phone.key), nonce = 2)
        host.knock(dave, f.laptop, f.phone.id, laptopShows, nonce = 3)
        assertAll(
            { assertEquals(f.phone.id, laptopBefore, "control: the laptop's statements admitted it before the revocation") },
            { assertEquals(f.phone.id, host.member(bob)?.persona, "rig: the phone, carrying the revocation, was admitted") },
            { assertEquals(false, personas.graph(f.phone.id)?.isValid(f.laptop.id), "rig: the admitted phone's revocation is in the cache") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(dave).map { it.code }, "the laptop is refused") },
            { assertNull(host.member(dave), "and seated nowhere") },
        )
        host.room.leave()
    }

    /**
     * F5: the laptop says Hello and is challenged; then the phone, carrying the revocation, is admitted
     * and the revocation reaches the cache; then the laptop's proof, answering the challenge it got
     * before, arrives and is refused. What the host knew at the Hello does not decide.
     */
    @Test
    fun revocationArrivingMidHandshakeIsRefused() = runTest {
        val f = phoneAndLaptop()
        val personas = cache()
        val host = rawHost(joiners = setOf(bob, dave), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas))
        val laptopShows = f.proof(f.laptop)

        val challenge = host.helloAndChallenge(dave, f.laptop, nonce = 1)
        val cachedAtHello = personas.graph(f.phone.id)
        f.revokeLaptop()
        host.knock(bob, f.phone.key, f.phone.id, f.proof(f.phone.key), nonce = 2)
        val revokedBeforeProof = personas.graph(f.phone.id)?.isValid(f.laptop.id)
        val proofsTaken = host.sentTo(dave).size
        host.prove(dave, f.laptop, f.phone.id, laptopShows, challenge)
        assertAll(
            { assertNull(cachedAtHello, "rig: the host knew nothing of the persona at the laptop's Hello") },
            { assertEquals(false, revokedBeforeProof, "rig: the revocation was in the cache before the laptop's proof") },
            { assertEquals(1, proofsTaken, "rig: the laptop had been sent its challenge and nothing else") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(dave).map { it.code }, "the proof is refused") },
            { assertNull(host.member(dave), "and seated nowhere") },
        )
        host.room.leave()
    }

    /**
     * The revocation reaches the cache while the policy decides the laptop: after the host judged its
     * statements and before it seats it. The policy admits, and the laptop is refused all the same,
     * since the host decides on the cache as it is when it seats. The control is Erin, the same laptop
     * decided with nothing merged meanwhile, who is admitted.
     */
    @Test
    fun revocationMergedWhileThePolicyDecidesIsRefused() = runTest {
        val f = phoneAndLaptop()
        val personas = cache()
        val laptopShows = f.proof(f.laptop)
        var mergedDuringPolicy = 0
        val policy = AdmissionPolicy { request ->
            if (request.displayName == "dave") {
                val revocation = f.revokeLaptop()
                personas.merge(f.phone.id, listOf(revocation), presenterAdmitted = false)
                mergedDuringPolicy++
            }
            AdmissionDecision.Admit(GrantTerms(1.hours))
        }
        val host = rawHost(joiners = setOf(bob, dave, erin), admission = HostAdmission(policy, RevocationList.inMemory(), personas))

        host.knock(bob, f.phone.key, f.phone.id, f.proof(f.phone.key), nonce = 1)
        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 2)
        host.knock(dave, f.laptop, f.phone.id, laptopShows, nonce = 3)
        assertAll(
            { assertEquals(f.phone.id, host.member(erin)?.persona, "control: the laptop decided with nothing merged meanwhile is admitted") },
            { assertEquals(1, mergedDuringPolicy, "rig: the revocation was merged while the policy decided Dave") },
            { assertEquals(false, personas.graph(f.phone.id)?.isValid(f.laptop.id), "rig: and it is in the cache") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(dave).map { it.code }, "Dave is refused though the policy admitted it") },
            { assertNull(host.member(dave), "and seated nowhere") },
        )
        host.room.leave()
    }

    // ── A retirement ──────────────────────────────────────────────────────────

    /**
     * The phone retires the persona and shows the retirement: it is refused, since no key speaks for a
     * retired persona, and the cache keeps the persona's tombstone. The laptop, admitted before as
     * Erin, is then refused as Dave on the statements it showed then.
     */
    @Test
    fun retiredPersonaIsRefusedAtAdmission() = runTest {
        val f = phoneAndLaptop()
        val personas = cache()
        val host = rawHost(joiners = setOf(bob, dave, erin), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas))
        val laptopShows = f.proof(f.laptop)

        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 1)
        val laptopBefore = host.member(erin)?.persona
        f.retire()
        val phoneShows = f.proof(f.phone.key)
        host.knock(bob, f.phone.key, f.phone.id, phoneShows, nonce = 2)
        host.knock(dave, f.laptop, f.phone.id, laptopShows, nonce = 3)
        assertAll(
            { assertEquals(f.phone.id, laptopBefore, "control: the laptop was admitted before the retirement") },
            { assertTrue(phoneShows.any { PersonaStatement.decode(it) is Retirement }, "rig: the phone showed the retirement") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(bob).map { it.code }, "rig: the retired phone was refused") },
            { assertTrue(personas.isRetired(f.phone.id), "the cache keeps the tombstone") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(dave).map { it.code }, "the laptop is refused at admission") },
            { assertNull(host.member(dave), "and seated nowhere") },
        )
        host.room.leave()
    }

    // ── Nothing is cached before it is judged ─────────────────────────────────

    /**
     * A refused joiner claiming the persona shows two things that must not reach the cache: the
     * phone's revocation of the laptop with its signature broken, and a revocation that stands in
     * another cached persona. Neither persona's entry changes. The control is the same revocation,
     * honestly signed, from another refused joiner, which is merged.
     */
    @Test
    fun nothingIsCachedBeforeItIsJudged() = runTest {
        val f = phoneAndLaptop()
        val other = phoneAndLaptop(device = 51, seed = 2)
        val personas = cache()
        val host = rawHost(joiners = setOf(bob, carol, dave, erin, frank), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas))
        host.knock(bob, f.phone.key, f.phone.id, f.proof(f.phone.key), nonce = 1)
        host.knock(erin, other.phone.key, other.phone.id, other.proof(other.phone.key), nonce = 2)
        val otherRevocation = other.revokeLaptop()
        val revocation = f.revokeLaptop()
        val forged = revocation.wire.copyOf().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }
        fun hashes(persona: PersonaId) = personas.graph(persona)?.let { g -> (g.statements + g.held).map { it.hash }.toSet() }
        val mineBefore = hashes(f.phone.id)
        val otherBefore = hashes(other.phone.id)

        // A stranger's key: nothing it shows proves it, so it is refused whatever it shows.
        host.knock(carol, fakeDeviceKey(77), f.phone.id, listOf(forged, otherRevocation.wire), nonce = 3)
        val mineAfterRefusal = hashes(f.phone.id)
        val otherAfterRefusal = hashes(other.phone.id)
        host.knock(dave, fakeDeviceKey(78), f.phone.id, listOf(revocation.wire), nonce = 4)
        assertAll(
            { assertNotNull(mineBefore, "rig: the persona is cached") },
            { assertNotNull(otherBefore, "rig: the other persona is cached") },
            { assertNotNull(PersonaStatement.decode(forged), "rig: the forged copy still decodes; only its signature is wrong") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(carol).map { it.code }, "rig: Carol was refused") },
            { assertEquals(mineBefore, mineAfterRefusal, "the forged revocation is not cached") },
            { assertEquals(otherBefore, otherAfterRefusal, "nor the other persona's revocation, which Carol's proof does not name") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(dave).map { it.code }, "rig: Dave was refused") },
            { assertTrue(revocation.hash in hashes(f.phone.id).orEmpty(), "control: the honest revocation from a refused joiner is cached") },
        )
        host.room.leave()
    }

    // ── Rigs ──────────────────────────────────────────────────────────────────

    /** A cache that checks signatures in the fake scheme every key here signs in. */
    private fun cache(): PersonaCache = PersonaCache.inMemory(64, fakeKeyStore(HOST_DEVICE).keyScheme)

    /** A persona minted on a phone, which endorsed a laptop key into it. The phone's store holds both statements. */
    private class PhoneAndLaptop(val personas: PersonaStore, val phone: StoredPersona, val laptop: PersonaDeviceKey) {
        private val graph get() = checkNotNull(personas.graph(phone.id))

        /** What a room acting as the persona on [key]'s device shows a host, as the phone's graph holds it now. */
        fun proof(key: DeviceKey): List<ByteArray> =
            graph.proofFor(key.id, hostHasSeen = emptySet(), budgetBytes = 16 * 1024).statements.map { it.wire }

        /** The phone revokes the laptop. */
        suspend fun revokeLaptop(): Revocation {
            val written = assertIs<PersonaWrite.Written<Revocation>>(graph.revoke(phone.key, laptop.id))
            personas.merge(phone.id, listOf(written.statement))
            return written.statement
        }

        /** The phone retires the persona. */
        suspend fun retire(): Retirement {
            val written = assertIs<PersonaWrite.Written<Retirement>>(graph.retire(phone.key))
            personas.merge(phone.id, listOf(written.statement))
            return written.statement
        }
    }

    private suspend fun phoneAndLaptop(device: Int = 41, seed: Int = 1): PhoneAndLaptop {
        val phoneStore = fakeKeyStore(device)
        val personas = PersonaStore.open(InMemoryDurableStore(), phoneStore, phoneStore.keyScheme)
        val phone = personas.mint(Random(seed))
        val laptop = fakeKeyStore(device + 1).newPersonaKey()
        val graph = checkNotNull(personas.graph(phone.id))
        val written = assertIs<PersonaWrite.Written<*>>(graph.endorse(phone.key, laptop.id, laptop.sealingKey, DeviceRank.Trusted))
        personas.merge(phone.id, listOf(written.statement))
        return PhoneAndLaptop(personas, phone, laptop)
    }

    /** [from] says Hello under [device]'s key; the challenge it drew. */
    private suspend fun RawHost.helloAndChallenge(from: PeerId, device: DeviceKey, nonce: Byte): Challenge {
        val before = challengesTo(from).size
        say(from, hello(from.value, device.id, nonce))
        val challenges = challengesTo(from)
        assertEquals(before + 1, challenges.size, "rig: ${from.value}'s Hello drew a challenge")
        return challenges.last()
    }

    /** [from] answers [challenge] with a version-2 proof signed by [device] claiming [claimed], showing [statements]. */
    private suspend fun RawHost.prove(from: PeerId, device: DeviceKey, claimed: PersonaId, statements: List<ByteArray>, challenge: Challenge) {
        assertEquals(2, challenge.version, "rig: a current Hello is challenged with version 2")
        val proof = AdmissionProof.signV2(
            device, claimed, challenge.roomId, challenge.hostKey, challenge.hostPersona, KEY_SEAT_HOST.value, from.value, null, challenge.hostNonce,
        )
        say(from, AdmitMessage.Proof(proof.wire, personaStatements = statements))
    }

    /** One whole exchange: [helloAndChallenge], then [prove]. */
    private suspend fun RawHost.knock(from: PeerId, device: DeviceKey, claimed: PersonaId, statements: List<ByteArray>, nonce: Byte) =
        prove(from, device, claimed, statements, helloAndChallenge(from, device, nonce))
}
