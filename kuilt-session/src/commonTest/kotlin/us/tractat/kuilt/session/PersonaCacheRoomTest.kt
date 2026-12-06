@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.Endorsement
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.GrantTrust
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
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.retire
import us.tractat.kuilt.identity.revoke
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.ProtocolVersion
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.session.partition.ResumeResult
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
                personas.merge(f.phone.id, listOf(revocation), presenterAdmitted = false, now = 0)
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

    /**
     * F5 while a carrier waits on the policy: the phone brings the revocation and the policy holds its
     * decision. Meanwhile the laptop comes back on the pass it was given as Erin, which no policy
     * vets. The revocation went into the cache when the phone's proof was judged, before it was
     * decided, so the laptop is refused. The phone, decided afterwards, is admitted.
     *
     * Erin joined at protocol 12, so its pass names the laptop's key, not the persona: a pass to the
     * persona would let the phone back in on Erin's departed record unvetted (personas Task 5.5), and
     * there would be no carrier waiting on the policy. That key pass is also #4101's I3 case: issued to
     * a persona member, it pinned the persona, so the revocation is still cached when it comes back.
     */
    @Test
    fun revocationFromACarrierStillBeingDecidedRefusesTheReturningKey() = runTest {
        val f = phoneAndLaptop()
        val personas = cache()
        val decide = CompletableDeferred<Unit>()
        val asked = mutableListOf<String>()
        val policy = AdmissionPolicy { request ->
            asked += request.displayName
            if (request.displayName == "bob") decide.await()
            AdmissionDecision.Admit(GrantTerms(1.hours))
        }
        val host = rawHost(joiners = setOf(bob, dave, erin), admission = HostAdmission(policy, RevocationList.inMemory(), personas))
        val laptopShows = f.proof(f.laptop)

        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 1, version = 12)
        val pass = host.passesTo(erin).last()
        host.say(erin, AdmitMessage.Goodbye)
        f.revokeLaptop()
        host.knock(bob, f.phone.key, f.phone.id, f.proof(f.phone.key), nonce = 2)
        val phoneUndecided = host.member(bob) == null && !decide.isCompleted
        host.knock(dave, f.laptop, f.phone.id, laptopShows, nonce = 3, grants = listOf(pass))
        val laptopRefusal = host.rejectsTo(dave).map { it.code }
        val laptopSeated = host.member(dave)
        decide.complete(Unit)
        testScheduler.runCurrent()
        assertAll(
            { assertEquals(GrantSubject.Key(f.laptop.id), pass.subject, "rig: Erin's pass names the laptop's key") },
            { assertEquals(listOf("erin", "bob"), asked, "rig: the policy was asked about Erin and the phone, never the laptop on its pass") },
            { assertTrue(phoneUndecided, "rig: the phone was still being decided when the laptop proved") },
            { assertEquals(false, personas.graph(f.phone.id)?.isValid(f.laptop.id), "rig: the revocation is in the cache") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), laptopRefusal, "the laptop on its pass is refused") },
            { assertNull(laptopSeated, "and seated nowhere") },
            { assertEquals(f.phone.id, host.member(bob)?.persona, "control: the phone is admitted once decided") },
        )
        host.room.leave()
    }

    /**
     * The laptop's seat is partitioned and it comes back for it: the window controller spends its
     * window on this restore, and while it answers, a merge for the persona replaces the cache entry,
     * so the laptop is judged again before it is seated. Meanwhile it says Hello again, a second
     * exchange for the same seat. That one must wait for the first, which holds the spent window's
     * answer: asked itself, the controller would say the window is closed and the seat would be
     * released. The seat is restored once, and never released or readmitted.
     */
    @Test
    fun aSpentWindowSurvivesARejudge() = runTest {
        val f = phoneAndLaptop()
        val personas = cache()
        val host = rawHost(joiners = setOf(carol, erin), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas))
        val laptopShows = f.proof(f.laptop)
        host.admit(carol, fakeDeviceKey(9), nonce = 1)
        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 2)
        host.partition(erin, alive = setOf(carol))
        val desk = f.endorseDesk()
        var merged = 0
        host.hold.beforeAnswer = {
            if (merged++ == 0) personas.merge(f.phone.id, listOf(desk), presenterAdmitted = true, now = 0)
        }
        val rejudged = CompletableDeferred<Unit>()
        var parked = 0
        assertNotNull(host.room as? SeamRoom).seatSettledForTest = { outcome ->
            if (outcome == "Rejudge" && parked++ == 0) rejudged.await()
        }
        val mark = host.events.mark()
        val toCarol = host.sentTo(carol).size

        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 3)
        val verdictsAtPark = host.hold.verdicts.toList()
        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 4)
        rejudged.complete(Unit)
        testScheduler.runCurrent()
        val seen = host.events.since(mark)
        assertAll(
            { assertEquals(1, parked, "rig: the first exchange was judged again, and parked there") },
            { assertEquals(listOf<ResumeResult.HostVerdict>(ResumeResult.Success), verdictsAtPark, "rig: its window was spent before it was judged again") },
            { assertEquals(Liveness.Connected, host.member(erin)?.liveness, "the seat is restored") },
            { assertEquals(f.phone.id, host.member(erin)?.persona, "as the persona") },
            { assertEquals(emptyList(), seen.filter { it is MembershipEvent.Left || it is MembershipEvent.Joined }, "never released, nor readmitted: $seen") },
            { assertEquals(emptyList(), host.sentTo(carol).drop(toCarol).farewellsFor(erin), "and the bystander hears no farewell") },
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

    /**
     * A joiner the host refuses gives the cache news about personas it already holds, and nothing
     * else: a persona the cache has never held is not started for it, so it takes no one's place.
     * Carol proves the persona and the policy refuses her; Dave claims it under a stranger's key and
     * is refused for it. The cache's bound is one, held by another persona, which stays.
     */
    @Test
    fun aRefusedJoinerCachesNoPersonaTheHostDidNotHold() = runTest {
        val f = phoneAndLaptop()
        val other = phoneAndLaptop(device = 51, seed = 2)
        val personas = cache(bound = 1)
        val notCarol = AdmissionPolicy { if (it.displayName == "carol") AdmissionDecision.Reject(RejectCode.Unspecified) else AdmissionDecision.Admit(GrantTerms(1.hours)) }
        val host = rawHost(joiners = setOf(bob, carol, dave), admission = HostAdmission(notCarol, RevocationList.inMemory(), personas))
        host.knock(bob, other.phone.key, other.phone.id, other.proof(other.phone.key), nonce = 1)
        val heldBefore = personas.graph(other.phone.id)

        host.knock(carol, f.phone.key, f.phone.id, f.proof(f.phone.key), nonce = 2)
        host.knock(dave, fakeDeviceKey(79), f.phone.id, f.proof(f.phone.key), nonce = 3)
        assertAll(
            { assertNotNull(heldBefore, "rig: the other persona fills the cache's one place") },
            { assertEquals(listOf<RejectCode>(RejectCode.Unspecified), host.rejectsTo(carol).map { it.code }, "rig: the policy refused Carol") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(dave).map { it.code }, "rig: Dave was refused for the persona") },
            { assertNull(personas.graph(f.phone.id), "the persona the refused joiners showed is not cached") },
            { assertTrue(heldBefore === personas.graph(other.phone.id), "and the persona the cache held keeps its place") },
        )
        host.room.leave()
    }

    /**
     * Two statements the phone signed at one place in its chain are a fork: evidence the host keeps
     * and reports, and never a reason to refuse (Decided 28). The phone shows both, and is admitted
     * as the persona; the cache holds both, with the fork.
     */
    @Test
    fun aForkAmongTheStatementsShownIsKeptAndDoesNotRefuse() = runTest {
        val f = phoneAndLaptop()
        val twin = phoneAndLaptop()
        val personas = cache()
        val host = rawHost(joiners = setOf(bob), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas))
        val desk = f.endorseDesk(desk = 61)
        val elsewhere = twin.endorseDesk(desk = 62)

        host.knock(bob, f.phone.key, f.phone.id, f.proof(f.phone.key) + desk.wire + elsewhere.wire, nonce = 1)
        val cached = personas.graph(f.phone.id)
        assertAll(
            { assertEquals(f.phone.id, twin.phone.id, "rig: the twin is the same persona, on the same key") },
            { assertTrue(desk.hash != elsewhere.hash, "rig: the two statements differ") },
            { assertEquals(f.phone.id, host.member(bob)?.persona, "the phone is admitted as the persona") },
            { assertEquals(1, cached?.forks?.size, "the cache holds the fork") },
            { assertTrue(cached?.statements.orEmpty().map { it.hash }.containsAll(listOf(desk.hash, elsewhere.hash)), "and both statements") },
        )
        host.room.leave()
    }

    /**
     * #4109 in a room: under an open policy one member joins as many throwaway personas, each admitted
     * as itself, until the cache holds far more personas than its bound. The laptop, revoked by the
     * phone before the flood, comes back on the statements it showed before and is refused.
     *
     * The flood evicts nothing, and that is asserted: a room issues every member admitted as a persona
     * a pass, and the pass pins the persona's entry until it runs out, which no time here reaches. So
     * this arm was green before #4109's fix as well; the arm after it lets the passes lapse. The cache's own rule, which a
     * server's gate relies on, is pinned in `:kuilt-identity`'s `PersonaCacheOpenFloodTest`; this arm
     * keeps the room's composition from losing it.
     */
    @Test
    fun revokedKeyIsRefusedAfterAFloodOfThrowawayPersonas() = runTest {
        val f = phoneAndLaptop()
        val personas = cache(bound = 2)
        val throwawayPeers = (0 until 6).map { PeerId("throwaway-$it") }
        val host = rawHost(joiners = setOf(bob, dave, erin) + throwawayPeers, admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), personas))
        val laptopShows = f.proof(f.laptop)

        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 1)
        val laptopBefore = host.member(erin)?.persona
        f.revokeLaptop()
        host.knock(bob, f.phone.key, f.phone.id, f.proof(f.phone.key), nonce = 2)
        val throwaways = throwawayPeers.mapIndexed { i, peer ->
            phoneAndLaptop(device = 101 + 2 * i, seed = 10 + i).also { t -> host.knock(peer, t.phone.key, t.phone.id, t.proof(t.phone.key), nonce = (10 + i).toByte()) }
        }
        host.knock(dave, f.laptop, f.phone.id, laptopShows, nonce = 3)
        assertAll(
            { assertEquals(f.phone.id, laptopBefore, "control: the laptop's statements admitted it before the revocation") },
            { assertEquals(f.phone.id, host.member(bob)?.persona, "rig: the phone, carrying the revocation, was admitted") },
            { assertEquals(throwaways.map { it.phone.id }, throwawayPeers.map { host.member(it)?.persona }, "rig: every throwaway was admitted as its own persona") },
            { assertNotNull(personas.graph(f.phone.id), "the persona outlived the flood") },
            { assertTrue(throwaways.all { personas.graph(it.phone.id) != null }, "the flood evicted nothing: every throwaway holds a pass, past a bound of 2") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(dave).map { it.code }, "the laptop is refused") },
            { assertNull(host.member(dave), "and seated nowhere") },
        )
        host.room.leave()
    }

    /**
     * #4159: a room's passes pin each admitted persona only until the pass runs out. Under an open
     * policy with a one-hour term, one member admits a wave of throwaway personas, which go quiet and
     * leave, and comes back two hours later with a second wave. The first wave's passes have lapsed by then, so
     * the bound evicts them; the second wave's are live and pinned. P's revocation of the laptop, heard
     * before either wave, still refuses the laptop on its stale statements, and the cap counts it at
     * once, though P holds a pass too.
     */
    @Test
    fun throwawaysAreEvictedOnceTheirPassesLapseAndTheRevocationHolds() = runTest {
        val f = phoneAndLaptop()
        val personas = PersonaCache.inMemory(bound = 1, FakeKeyScheme(Random(0)), revocationCap = 1)
        val firstWave = (0 until 4).map { PeerId("first-$it") }
        val secondWave = (0 until 2).map { PeerId("second-$it") }
        val policy = AdmissionPolicy.open(readmitFor = 1.hours)
        val host = rawHost(joiners = setOf(bob, dave, erin) + firstWave + secondWave, admission = HostAdmission(policy, RevocationList.inMemory(), personas))
        val laptopShows = f.proof(f.laptop)

        host.knock(erin, f.laptop, f.phone.id, laptopShows, nonce = 1)
        f.revokeLaptop()
        host.knock(bob, f.phone.key, f.phone.id, f.proof(f.phone.key), nonce = 2)
        val phoneAdmittedAs = host.member(bob)?.persona
        val alertsOnceRevoked = personas.revocationCapAlerts
        val first = firstWave.mapIndexed { i, peer ->
            phoneAndLaptop(device = 101 + 2 * i, seed = 10 + i).also { t -> host.knock(peer, t.phone.key, t.phone.id, t.proof(t.phone.key), nonce = (10 + i).toByte()) }
        }
        val firstAdmittedAs = firstWave.map { host.member(it)?.persona }
        val firstHeldAtOnce = first.count { personas.graph(it.phone.id) != null }
        val firstPass = host.passesTo(firstWave[0]).single()
        testScheduler.advanceTimeBy(2.hours)
        testScheduler.runCurrent()
        val second = secondWave.mapIndexed { i, peer ->
            phoneAndLaptop(device = 201 + 2 * i, seed = 30 + i).also { t -> host.knock(peer, t.phone.key, t.phone.id, t.proof(t.phone.key), nonce = (30 + i).toByte()) }
        }
        host.knock(dave, f.laptop, f.phone.id, laptopShows, nonce = 3)
        assertAll(
            { assertEquals(f.phone.id, phoneAdmittedAs, "rig: the phone, carrying the revocation, was admitted") },
            { assertEquals(first.map { it.phone.id }, firstAdmittedAs, "rig: every first-wave throwaway was admitted as its own persona") },
            { assertEquals(second.map { it.phone.id }, secondWave.map { host.member(it)?.persona }, "rig: and every second-wave one") },
            { assertEquals(first.size, firstHeldAtOnce, "rig: while their passes live, the first wave is held past a bound of 1") },
            { assertTrue(firstPass.notAfter + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS <= 2.hours.inWholeMilliseconds, "rig: the first wave's pass ran out, by the allowance, before the second wave: ${firstPass.notAfter}") },
            { assertEquals(first.size - 1, first.count { personas.graph(it.phone.id) == null }, "once their passes lapsed, the bound evicts the first wave down to 1") },
            { assertTrue(second.all { personas.graph(it.phone.id) != null }, "the second wave's live passes still pin it") },
            { assertNotNull(personas.graph(f.phone.id), "P's revocation pins its entry") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(dave).map { it.code }, "the laptop is refused") },
            { assertEquals(1, alertsOnceRevoked, "the cap counts P's revocation though P holds a pass, so a cap of 1 warns in a room") },
        )
        host.room.leave()
    }

    // ── Rigs ──────────────────────────────────────────────────────────────────

    /** A cache that checks signatures in the fake scheme every key here signs in. */
    private fun cache(bound: Int = 64): PersonaCache = fakePersonaCache(bound)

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

        /** The phone endorses another device, numbered [desk], into the persona. */
        suspend fun endorseDesk(desk: Int = 43): Endorsement {
            val key = fakeKeyStore(desk).newPersonaKey()
            return assertIs<PersonaWrite.Written<Endorsement>>(personas.endorse(phone.id, phone.key, key.id, key.sealingKey, DeviceRank.Trusted)).statement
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
        assertIs<PersonaWrite.Written<*>>(personas.endorse(phone.id, phone.key, laptop.id, laptop.sealingKey, DeviceRank.Trusted))
        return PhoneAndLaptop(personas, phone, laptop)
    }

    /** [from] says Hello under [device]'s key; the challenge it drew. */
    private suspend fun RawHost.helloAndChallenge(from: PeerId, device: DeviceKey, nonce: Byte, version: Int = ProtocolVersion.CURRENT): Challenge {
        val before = challengesTo(from).size
        say(from, hello(from.value, device.id, nonce).copy(protocolVersion = version))
        val challenges = challengesTo(from)
        assertEquals(before + 1, challenges.size, "rig: ${from.value}'s Hello drew a challenge")
        return challenges.last()
    }

    /** [from] answers [challenge] with a version-2 proof signed by [device] claiming [claimed], showing [statements]. */
    private suspend fun RawHost.prove(from: PeerId, device: DeviceKey, claimed: PersonaId, statements: List<ByteArray>, challenge: Challenge, grants: List<Grant> = emptyList()) {
        assertEquals(2, challenge.version, "rig: a current Hello is challenged with version 2")
        val proof = AdmissionProof.signV2(
            device, claimed, challenge.roomId, challenge.hostKey, challenge.hostPersona, KEY_SEAT_HOST.value, from.value, null, challenge.hostNonce,
        )
        say(from, AdmitMessage.Proof(proof.wire, grants.map { it.wire }, statements))
    }

    /** One whole exchange: [helloAndChallenge], then [prove]. */
    private suspend fun RawHost.knock(
        from: PeerId,
        device: DeviceKey,
        claimed: PersonaId,
        statements: List<ByteArray>,
        nonce: Byte,
        grants: List<Grant> = emptyList(),
        version: Int = ProtocolVersion.CURRENT,
    ) = prove(from, device, claimed, statements, helloAndChallenge(from, device, nonce, version), grants)
}
