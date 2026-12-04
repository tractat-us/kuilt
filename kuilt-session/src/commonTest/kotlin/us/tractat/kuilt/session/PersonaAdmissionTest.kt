@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
    ExperimentalStdlibApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DeviceRank
import us.tractat.kuilt.identity.EchoedTarget
import us.tractat.kuilt.identity.PersonaDeviceKey
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.PersonaWrite
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.endorse
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmissionRequest
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.session.partition.RoomId
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * A joiner admitted as a persona (personas Task 5.2): it signs the persona into its version-2 proof,
 * shows beside it the statements that make its key one of the persona's keys now, and every member
 * of the room then sees the persona on its roster entry.
 *
 * The host trusts only statements that verify and link by hash back to the persona the signed proof
 * names (spec Decided 32), and refuses a list over 256 KiB unread. The joiner answers only a
 * challenge signed for the room its own Hello named (ProVerif finding F4).
 */
class PersonaAdmissionTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())
    private val bob = PeerId("bob")

    // ── The joiner's checks on the challenge ──────────────────────────────────

    /**
     * F4: a joiner whose Hello named room A answers a version-2 challenge only when its signed target
     * is A. The same challenge signed for room B draws no proof; the control, signed for A, draws one.
     */
    @Test
    fun joinerRefusesAChallengeForAnotherRoom() = runTest {
        val j = challengedJoiner(ActAs.Device, roomKey = "room-A")
        j.challenge(version = 2, target = "room-B", nonce = 1)
        val forB = j.proofs()
        j.challenge(version = 2, target = "room-A", nonce = 2)
        val forA = j.proofs()
        assertAll(
            { assertEquals(0, forB, "the challenge signed for another room drew no proof") },
            { assertEquals(1, forA, "control: the challenge signed for the joiner's own room drew one") },
        )
        j.room.leave()
    }

    /** A device joiner still answers a version-1 host, which signs no target (Decided 30): F4 is not enforced against it. */
    @Test
    fun deviceJoinerAnswersAVersionOneChallenge() = runTest {
        val j = challengedJoiner(ActAs.Device, roomKey = "room-A")
        j.challenge(version = 1, target = null, nonce = 1)
        val proof = j.lastProof()
        assertAll(
            { assertEquals(1, j.proofs(), "the version-1 challenge drew a proof") },
            { assertEquals(1, AdmissionProof.decode(proof.statement)?.version, "a version-1 proof, the one an old host reads") },
            { assertTrue(proof.personaStatements.isEmpty(), "and no persona statements") },
        )
        j.room.leave()
    }

    /**
     * A persona joiner never answers a version-1 challenge, which cannot carry its persona: the old
     * host would admit its key alone. The control, a version-2 challenge, is answered as the persona.
     */
    @Test
    fun personaJoinerRefusesAVersionOneChallenge() = runTest {
        val (personas, stored) = mint(fakeKeyStore(41))
        val j = challengedJoiner(ActAs.Persona(stored, personas), roomKey = null, store = null)
        j.challenge(version = 1, target = null, nonce = 1)
        val toV1 = j.proofs()
        j.challenge(version = 2, target = null, nonce = 2)
        val proof = AdmissionProof.decode(j.lastProof().statement)
        assertAll(
            { assertEquals(0, toV1, "the version-1 challenge drew no proof") },
            { assertEquals(1, j.proofs(), "control: the version-2 challenge drew one") },
            { assertEquals(stored.id, proof?.joinerPersona, "control: signed as the persona") },
        )
        j.room.leave()
    }

    // ── Rosters ───────────────────────────────────────────────────────────────

    /** The host admits a persona joiner under the persona's key, with the persona on its roster entry. */
    @Test
    fun joinerAsPersonaAppearsWithItsPersonaOnTheRoster() = runTest {
        val loom = InMemoryLoom()
        val host = hosting(loom, 30).host(Pattern("p"), admission = open)
        val (personas, stored) = mint(fakeKeyStore(33))
        val joined = joining(loom, fakeKeyStore(33), ActAs.Persona(stored, personas)).join(InMemoryTag("p"), memberName = "Bob")
        val admitted = host.roster.first { it.size == 1 }.single()
        assertAll(
            { assertEquals(stored.key.id, admitted.key, "admitted under the persona's key") },
            { assertEquals(stored.id, admitted.persona, "and as the persona") },
        )
        joined.leave()
        host.leave()
    }

    /**
     * Every member sees the persona, not only the host: C, already in the room, hears B's roster copy,
     * and D, joining after, hears B in its admission burst. Both carry B's persona.
     */
    @Test
    fun aThirdMemberSeesTheJoinersPersona() = runTest {
        val loom = InMemoryLoom()
        val host = hosting(loom, 30).host(Pattern("p"), admission = open)
        val c = joining(loom, fakeKeyStore(31), ActAs.Device).join(InMemoryTag("p"), memberName = "C")
        host.roster.first { it.size == 1 }
        val (personas, stored) = mint(fakeKeyStore(33))
        val b = joining(loom, fakeKeyStore(33), ActAs.Persona(stored, personas)).join(InMemoryTag("p"), memberName = "B")
        host.roster.first { it.size == 2 }
        val d = joining(loom, fakeKeyStore(34), ActAs.Device).join(InMemoryTag("p"), memberName = "D")
        host.roster.first { it.size == 3 }
        val cSeesB = c.roster.first { r -> r.any { it.id == b.selfId } }.single { it.id == b.selfId }
        val dSeesB = d.roster.first { r -> r.any { it.id == b.selfId } }.single { it.id == b.selfId }
        val dSeesC = d.roster.value.single { it.id == c.selfId }
        assertAll(
            { assertEquals(stored.id, cSeesB.persona, "C, there first, sees B's persona on B's roster copy") },
            { assertEquals(stored.id, dSeesB.persona, "D, joining after, sees it on B's bootstrap Welcome") },
            { assertNull(dSeesC.persona, "control: C joined as its device, and D sees no persona for it") },
        )
        listOf(d, b, c, host).forEach { it.leave() }
    }

    /** The host's policy is asked about the persona; a device joiner's request names none. */
    @Test
    fun policySeesThePersona() = runTest {
        val loom = InMemoryLoom()
        val asked = mutableListOf<AdmissionRequest>()
        val policy = AdmissionPolicy { asked += it; AdmissionDecision.Admit(GrantTerms(1.hours)) }
        val host = hosting(loom, 30).host(Pattern("p"), admission = HostAdmission(policy, RevocationList.inMemory(), fakePersonaCache()))
        val (personas, stored) = mint(fakeKeyStore(33))
        val b = joining(loom, fakeKeyStore(33), ActAs.Persona(stored, personas)).join(InMemoryTag("p"), memberName = "B")
        host.roster.first { it.size == 1 }
        val c = joining(loom, fakeKeyStore(34), ActAs.Device).join(InMemoryTag("p"), memberName = "C")
        host.roster.first { it.size == 2 }
        assertAll(
            { assertEquals(2, asked.size, "rig: the policy was asked about both joiners") },
            { assertEquals(stored.id, asked[0].persona, "the persona joiner's request names its persona") },
            { assertEquals(stored.key.id, asked[0].key, "and its key, the persona's") },
            { assertNull(asked[1].persona, "the device joiner's names none") },
        )
        listOf(c, b, host).forEach { it.leave() }
    }

    /** A device joiner is admitted as before: no persona on any roster, and no statements beside its proof. */
    @Test
    fun joinerAsDeviceIsUnchanged() = runTest {
        val board = Switchboard(setOf(KEY_SEAT_HOST, bob))
        val joinerStore = fakeKeyStore(41)
        val host = boardRoom(board, KEY_SEAT_HOST, fakeKeyStore(HOST_DEVICE), SessionRole.Host)
        val joined = boardRoom(board, bob, joinerStore, SessionRole.Joiner)
        testScheduler.runCurrent()
        val proof = board.sent(from = bob, to = KEY_SEAT_HOST).filterIsInstance<AdmitMessage.Proof>().single()
        val deviceKey = joinerStore.deviceKey().id
        val admitted = assertNotNull(host.roster.value.singleOrNull(), "rig: the host admitted the joiner")
        val welcome = board.sent(from = KEY_SEAT_HOST, to = bob).filterIsInstance<AdmitMessage.Welcome>().first { it.assignedPeerId == bob.value }
        assertAll(
            { assertEquals(deviceKey, admitted.key, "admitted under the device's key") },
            { assertNull(admitted.persona, "with no persona") },
            { assertNull(welcome.persona, "and its Welcome names none") },
            { assertTrue(proof.personaStatements.isEmpty(), "its proof shows no persona statements") },
            { assertNull(AdmissionProof.decode(proof.statement)?.joinerPersona, "and signs no persona") },
        )
        joined.leave()
        host.leave()
    }

    /**
     * [samplePeopleInRoom] on the host: a persona's phone and laptop, two keys, are one person, and a
     * member admitted as its device is another. The control groups the same roster by key, which
     * counts the phone and laptop as two.
     */
    @Test
    fun twoDevicesOfOnePersonaAreOnePerson() = runTest {
        val fixture = laptopEndorsed()
        val laptopPersonas = PersonaStore.open(InMemoryDurableStore(), fixture.laptopStore, fixture.laptopStore.keyScheme)
        val onLaptop = assertNotNull(laptopPersonas.adopt(fixture.laptop, checkNotNull(fixture.personas.graph(fixture.persona.id))), "rig: the laptop holds the persona")
        val loom = InMemoryLoom()
        val host = hosting(loom, 30).host(Pattern("p"), admission = open)
        val phone = joining(loom, fakeKeyStore(41), ActAs.Persona(fixture.persona, fixture.personas)).join(InMemoryTag("p"), memberName = "Phone")
        val laptop = joining(loom, fixture.laptopStore, ActAs.Persona(onLaptop, laptopPersonas)).join(InMemoryTag("p"), memberName = "Laptop")
        val other = joining(loom, fakeKeyStore(43), ActAs.Device).join(InMemoryTag("p"), memberName = "Other")
        val roster = host.roster.first { it.size == 3 }
        val people = samplePeopleInRoom(host)
        assertAll(
            { assertEquals(3, roster.map { it.key }.toSet().size, "rig: three keys, the phone's and the laptop's among them") },
            { assertEquals(listOf(1, 2), people.map { it.size }.sorted(), "two people: the persona's two devices, and the other") },
            { assertEquals(setOf(phone.selfId, laptop.selfId), people.single { it.size == 2 }.map { it.id }.toSet(), "the pair is the phone and the laptop") },
            { assertEquals(3, roster.groupBy { it.key }.size, "control: by key, three") },
        )
        listOf(other, laptop, phone, host).forEach { it.leave() }
    }

    // ── The host's judgement of what a persona joiner shows ───────────────────

    /**
     * A key valid only in persona B, presented as persona A's with both personas' statements beside
     * it, is refused: only A's statements are read, and they never name the key. The control claims B.
     */
    @Test
    fun keyValidOnlyInAnotherPersonaIsRefused() = runTest {
        val store = fakeKeyStore(41)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val a = personas.mint(Random(1))
        val b = personas.mint(Random(2))
        val both = proofOf(personas, a) + proofOf(personas, b)
        val host = rawHost(joiners = setOf(bob, CAROL))

        host.knockAsPersona(bob, b.key, claimed = a.id, statements = both, nonce = 1)
        host.knockAsPersona(CAROL, b.key, claimed = b.id, statements = both, nonce = 2)
        assertAll(
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(bob).map { it.code }, "B's key claimed as A is refused") },
            { assertNull(host.member(bob), "and seated nowhere") },
            { assertEquals(b.id, host.member(CAROL)?.persona, "control: the same key claimed as B is admitted as B") },
        )
        host.room.leave()
    }

    /**
     * A laptop key endorsed into the persona, presented with only the inception, is refused: the
     * left-out endorsement leaves the key unproven. The control presents the whole minimal proof.
     */
    @Test
    fun proofNotShowingTheKeyValidIsRejected() = runTest {
        val fixture = laptopEndorsed()
        val host = rawHost(joiners = setOf(bob, CAROL))
        val whole = proofOf(fixture.personas, fixture.persona, key = fixture.laptop)
        val inceptionOnly = whole.filter { PersonaStatement.decode(it) is us.tractat.kuilt.identity.Inception }

        host.knockAsPersona(bob, fixture.laptop, claimed = fixture.persona.id, statements = inceptionOnly, nonce = 1)
        host.knockAsPersona(CAROL, fixture.laptop, claimed = fixture.persona.id, statements = whole, nonce = 2)
        assertAll(
            { assertEquals(1, inceptionOnly.size, "rig: the inception alone") },
            { assertTrue(whole.size > 1, "rig: the whole proof carries the endorsement too") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(bob).map { it.code }, "refused without the endorsement") },
            { assertEquals(fixture.persona.id, host.member(CAROL)?.persona, "control: admitted with it") },
        )
        host.room.leave()
    }

    /**
     * Over 256 KiB of statements is refused unread with the typed reject; exactly 256 KiB, the same
     * honest proof padded with bytes no statement decodes from, is read and admitted.
     */
    @Test
    fun oversizedProofIsRejected() = runTest {
        val store = fakeKeyStore(41)
        val (personas, stored) = mint(store)
        val honest = proofOf(personas, stored)
        val cap = 256 * 1024
        fun padded(total: Int) = honest + ByteArray(total - honest.sumOf { it.size })
        val host = rawHost(joiners = setOf(bob, CAROL))

        host.knockAsPersona(bob, stored.key, claimed = stored.id, statements = padded(cap + 1), nonce = 1)
        host.knockAsPersona(CAROL, stored.key, claimed = stored.id, statements = padded(cap), nonce = 2)
        assertAll(
            { assertEquals(listOf<RejectCode>(RejectCode.ProofTooLarge), host.rejectsTo(bob).map { it.code }, "one byte over the cap is refused, typed") },
            { assertEquals(false, RejectCode.ProofTooLarge.retryable, "and terminally: the same proof is the same size next time") },
            { assertEquals(stored.id, host.member(CAROL)?.persona, "control: at the cap it is read, and admitted") },
        )
        host.room.leave()
    }

    /**
     * A valid statement of another persona beside an honest proof proves nothing and refuses nothing:
     * the joiner is admitted as its own persona. The stray statement alone does not prove the key.
     */
    @Test
    fun aStatementFromAnotherPersonaIsIgnored() = runTest {
        val store = fakeKeyStore(41)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val mine = personas.mint(Random(1))
        val other = personas.mint(Random(2))
        val stray = proofOf(personas, other)
        val host = rawHost(joiners = setOf(bob, CAROL))

        // The stray alone first, while the host's persona cache holds nothing of the persona: once the
        // honest proof is admitted, the cache proves the key whatever is shown beside it.
        host.knockAsPersona(CAROL, mine.key, claimed = mine.id, statements = stray, nonce = 1)
        // The stray comes first: read without the persona filter, its inception would build the graph,
        // and the honest proof beside it would be judged against another persona.
        host.knockAsPersona(bob, mine.key, claimed = mine.id, statements = stray + proofOf(personas, mine), nonce = 2)
        assertAll(
            { assertEquals(mine.id, host.member(bob)?.persona, "the honest proof with a stray beside it is admitted, as its own persona") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(CAROL).map { it.code }, "the stray alone proves nothing") },
        )
        host.room.leave()
    }

    /**
     * An endorsement whose signature does not verify proves nothing, so a list whose only path to the
     * key runs through it is refused. The control is the same list with the honest signature.
     */
    @Test
    fun aForgedSignatureIsIgnored() = runTest {
        val fixture = laptopEndorsed()
        val whole = proofOf(fixture.personas, fixture.persona, key = fixture.laptop)
        val endorsement = whole.indexOfFirst { PersonaStatement.decode(it) is us.tractat.kuilt.identity.Endorsement }
        val forged = whole.toMutableList().also { list ->
            list[endorsement] = list[endorsement].copyOf().also { it[it.lastIndex] = (it[it.lastIndex] + 1).toByte() }
        }
        val host = rawHost(joiners = setOf(bob, CAROL))

        host.knockAsPersona(bob, fixture.laptop, claimed = fixture.persona.id, statements = forged, nonce = 1)
        host.knockAsPersona(CAROL, fixture.laptop, claimed = fixture.persona.id, statements = whole, nonce = 2)
        assertAll(
            { assertTrue(endorsement >= 0, "rig: the proof carries the laptop's endorsement") },
            { assertNotNull(PersonaStatement.decode(forged[endorsement]), "rig: the forged copy still decodes; only its signature is wrong") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(bob).map { it.code }, "a path through a forged signature is refused") },
            { assertEquals(fixture.persona.id, host.member(CAROL)?.persona, "control: the honest signature admits") },
        )
        host.room.leave()
    }

    /**
     * A v11 Hello's target is echoed inside the signed challenge, so the host refuses one it cannot
     * echo: 65 535 bytes of UTF-8 is refused `RoomMismatch`, and 65 534, the most an echo holds, is
     * challenged with the target signed in.
     *
     * Two hosts, because each arm needs a different one. Bob's host has no room key, so the room
     * gate passes his Hello and the echo gate is the only thing that can refuse it. Carol's host
     * serves the longest room, since a host signs only a target it has checked against its own room
     * (#4086); at Bob's host the room gate would refuse him by itself, with the same code.
     */
    @Test
    fun aTargetTooLongToEchoIsRefused() = runTest {
        val longest = "a".repeat(65_534)
        val keyless = rawHost(joiners = setOf(bob))
        val serving = rawHost(joiners = setOf(CAROL), roomKey = longest)
        keyless.say(bob, keyless.hello("bob", TEST_KEY_A, nonce = 1).copy(targetRoom = longest + "a"))
        serving.say(CAROL, serving.hello("carol", TEST_KEY_B, nonce = 2).copy(targetRoom = longest))
        assertAll(
            { assertEquals(listOf<RejectCode>(RejectCode.RoomMismatch), keyless.rejectsTo(bob).map { it.code }, "one byte past the echo is refused") },
            { assertTrue(keyless.challengesTo(bob).isEmpty(), "unchallenged") },
            { assertEquals(listOf(longest), serving.challengesTo(CAROL).map { it.targetRoom }, "control: the longest echo is challenged, and signed in") },
            { assertNotNull(EchoedTarget.ofOrNull(longest), "rig: the identity module agrees the control is echoable") },
        )
        keyless.room.leave()
        serving.room.leave()
    }

    /**
     * A seat admitted as a persona is restored only to a proof of that persona. Bob holds a seat as P
     * and drops; his key comes back under his own id, and then under a new one, with version-2 proofs
     * that claim no persona. Each is judged as a device, and each is refused, since a restore keeps the
     * seat's persona and P never vouched for a device. The control is the same key under Bob's id
     * claiming P, which is restored as P.
     */
    @Test
    fun aPersonaSeatIsNotRestoredToAProofClaimingNoPersona() = runTest {
        val (personas, stored) = mint(fakeKeyStore(41))
        val statements = proofOf(personas, stored)
        val host = rawHost(joiners = setOf(bob, CAROL, BOB_AGAIN))
        host.knockAsPersona(bob, stored.key, claimed = stored.id, statements = statements, nonce = 1)
        host.admit(CAROL, fakeDeviceKey(43), nonce = 2)
        assertEquals(stored.id, host.member(bob)?.persona, "rig: Bob's seat was admitted as the persona")
        host.partition(bob, alive = setOf(CAROL))

        host.knockAsPersona(bob, stored.key, claimed = null, statements = emptyList(), nonce = 3)
        host.knockAsPersona(BOB_AGAIN, stored.key, claimed = null, statements = emptyList(), nonce = 4)
        val refusedUnderItsId = host.rejectsTo(bob).map { it.code }
        val stillHeld = host.member(bob)
        host.knockAsPersona(bob, stored.key, claimed = stored.id, statements = statements, nonce = 5)
        assertAll(
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), refusedUnderItsId, "under its own id, a proof of no persona is refused") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), host.rejectsTo(BOB_AGAIN).map { it.code }, "and under a new id") },
            { assertIs<Liveness.Partitioned>(stillHeld?.liveness, "the seat stayed held, not restored") },
            { assertNull(host.member(BOB_AGAIN), "nor taken over") },
            { assertEquals(Liveness.Connected, host.member(bob)?.liveness, "control: a proof of the persona restores the seat") },
            { assertEquals(stored.id, host.member(bob)?.persona, "control: as the persona") },
        )
        host.room.leave()
    }

    // ── An older joiner, replayed ─────────────────────────────────────────────

    /**
     * A device joiner of protocol 10, and of protocol 9, is
     * admitted by this host: its Hello is replayed byte for byte from a recording of that build, the
     * host challenges it with version 1, the only one it reads, and the proof it answers with is the
     * version-1 proof that build signs, matched byte for byte against the same recording.
     *
     * The recording is [RECORDED_HELLO] and [RECORDED_PROOF]: the joiner's two frames of
     * `ActAsDeviceWireTest`'s capture as it stood before this change (a `..` is a byte drawn from the
     * random source). The proof's nonce is the host's, fresh each run, so it cannot be replayed as
     * bytes; it is signed the way that build signed it and then held to the recording.
     */
    @Test
    fun v9DeviceJoinerIsAdmittedByThisHost() = runTest {
        for (version in listOf("09", "0a")) {
            val loom = InMemoryLoom()
            val host = SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(40), actAs = { ActAs.Device })
                .host(Pattern("wire"), memberName = "Alice", roomId = RoomId("room-wire"), admission = open)
            val raw = loom.join(InMemoryTag("wire"))
            val hello = RECORDED_HELLO.replace("56657273696f6e0a", "56657273696f6e$version").replace("..", "00")
            raw.broadcast(hello.hexToByteArray())
            val swatch = raw.incoming.first { AdmitMessage.decode(it.toByteArray()) is AdmitMessage.Challenge }
            val challenge = assertNotNull(Challenge.decode((AdmitMessage.decode(swatch.toByteArray()) as AdmitMessage.Challenge).statement))
            val proof = AdmissionProof.sign(fakeDeviceKey(41), challenge.roomId, challenge.hostKey, "peer-1", "peer-2", "phone-41", challenge.hostNonce)
            val proofFrame = AdmitMessage.encode(AdmitMessage.Proof(proof.wire)).toHexString()
            raw.sendTo(PeerId("peer-1"), proofFrame.hexToByteArray())
            val admitted = host.roster.first { it.size == 1 }.single()
            assertAll(
                { assertEquals(1, challenge.version, "v$version: challenged with version 1") },
                { assertTrue(proofFrame.matches(RECORDED_PROOF), "v$version: the proof is the recorded build's, byte for byte:\n$RECORDED_PROOF\n$proofFrame") },
                { assertEquals(fakeDeviceKey(41).id, admitted.key, "v$version: admitted under its device key") },
                { assertNull(admitted.persona, "v$version: with no persona") },
                { assertEquals("phone-41", admitted.identity.deviceId, "v$version: and the device id it signed") },
            )
            raw.close()
            host.leave()
        }
    }

    // ── Rigs ──────────────────────────────────────────────────────────────────

    private fun TestScope.hosting(loom: InMemoryLoom, device: Int) =
        SeamHostRoomFactory(loom, backgroundScope, clock, fakeKeyStore(device), actAs = { ActAs.Device })

    private fun TestScope.joining(loom: InMemoryLoom, store: DeviceKeyStore, actAs: ActAs) =
        SeamRoomFactory(loom, backgroundScope, clock, store, actAs = { actAs }, deviceId = { "phone" })

    /** A persona minted on [store], and the store holding it. */
    /**
     * A copy carrying more than one signature is refused before any is checked: a graph stores one,
     * so no honest joiner's proof carries two, and each extra one is a check the host would pay for.
     * Bob's honest proof with its inception listing its one signature twice proves nothing; the same
     * proof as sent is admitted.
     */
    @Test
    fun aCopyCarryingTwoSignaturesProvesNothing() = runTest {
        val (personas, stored) = mint(fakeKeyStore(41))
        val honest = proofOf(personas, stored)
        val twice = listOf(twiceSigned(honest.first())) + honest.drop(1)
        val host = rawHost(joiners = setOf(bob, CAROL))

        host.knockAsPersona(bob, stored.key, claimed = stored.id, statements = twice, nonce = 1)
        val refused = host.rejectsTo(bob).map { it.code }
        host.knockAsPersona(bob, stored.key, claimed = stored.id, statements = honest, nonce = 2)
        assertAll(
            { assertEquals(2, PersonaStatement.decode(twice.first())?.signatures?.size, "rig: the copy decodes, with two signatures") },
            { assertEquals(listOf<RejectCode>(RejectCode.PersonaUnproven), refused, "a copy with two signatures proves nothing") },
            { assertEquals(stored.id, host.member(bob)?.persona, "control: the same proof as sent is admitted as the persona") },
        )
        host.room.leave()
    }

    /** [wire], a statement with one signature, with that signature listed twice. */
    private fun twiceSigned(wire: ByteArray): ByteArray {
        assertEquals(1, PersonaStatement.decode(wire)?.signatures?.size, "rig: the statement carries one signature")
        for (at in wire.size - 2 downTo 0) {
            if (wire[at] != 0.toByte() || wire[at + 1] != 1.toByte()) continue
            val signature = wire.copyOfRange(at + 2, wire.size)
            val candidate = wire.copyOfRange(0, at) + byteArrayOf(0, 2) + signature + signature
            if (PersonaStatement.decode(candidate)?.signatures?.size == 2) return candidate
        }
        fail("rig: no signer count of one found in the wire")
    }

    private suspend fun mint(store: DeviceKeyStore, seed: Int = 1): Pair<PersonaStore, StoredPersona> {
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        return personas to personas.mint(Random(seed))
    }

    /** What a room acting as [stored] shows a host for [key] (its own key by default), as statement wires. */
    private fun proofOf(personas: PersonaStore, stored: StoredPersona, key: DeviceKey = stored.key): List<ByteArray> =
        checkNotNull(personas.graph(stored.id)).proofFor(key.id, hostHasSeen = emptySet(), budgetBytes = 16 * 1024).statements.map { it.wire }

    /** A persona minted on a phone, which endorsed a laptop key into it; the phone's store holds both statements. */
    private class LaptopEndorsed(val personas: PersonaStore, val persona: StoredPersona, val laptop: PersonaDeviceKey, val laptopStore: DeviceKeyStore)

    private suspend fun laptopEndorsed(): LaptopEndorsed {
        val (personas, phone) = mint(fakeKeyStore(41))
        val laptopStore = fakeKeyStore(42)
        val laptop = laptopStore.newPersonaKey()
        val graph = checkNotNull(personas.graph(phone.id))
        val written = assertIs<PersonaWrite.Written<*>>(graph.endorse(phone.key, laptop.id, laptop.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList()))
        personas.merge(phone.id, listOf(written.statement))
        return LaptopEndorsed(personas, phone, laptop, laptopStore)
    }

    /**
     * A hand-built persona joiner at [from]: says Hello under [device]'s key, then answers the challenge
     * with a version-2 proof signed by [device] that claims [claimed], showing [statements] beside it.
     */
    private suspend fun RawHost.knockAsPersona(from: PeerId, device: DeviceKey, claimed: PersonaId?, statements: List<ByteArray>, nonce: Byte) {
        say(from, hello(from.value, device.id, nonce))
        val challenge = assertNotNull(challengesTo(from).lastOrNull(), "rig: ${from.value}'s Hello drew a challenge")
        assertEquals(2, challenge.version, "rig: a v11 Hello is challenged with version 2")
        val proof = AdmissionProof.signV2(
            device, claimed, challenge.roomId, challenge.hostKey, challenge.hostPersona, KEY_SEAT_HOST.value, from.value, null, challenge.hostNonce,
        )
        say(from, AdmitMessage.Proof(proof.wire, personaStatements = statements))
    }

    /** A joiner room at [bob] on a [Switchboard], whose host is the test: it injects challenges and counts proofs. */
    private class ChallengedJoiner(val test: TestScope, val board: Switchboard, val room: Room, val bob: PeerId) {
        private val hello get() = board.sent(from = bob).filterIsInstance<AdmitMessage.Hello>().last()

        suspend fun challenge(version: Int, target: String?, nonce: Byte) {
            val joinerNonce = checkNotNull(hello.joinerNonce)
            val hostNonce = ByteArray(Challenge.NONCE_SIZE) { nonce }
            val statement = if (version == 1) {
                Challenge.sign(TEST_DEVICE_B, "", KEY_SEAT_HOST.value, bob.value, joinerNonce, hostNonce)
            } else {
                Challenge.signV2(TEST_DEVICE_B, null, "", target?.let { checkNotNull(EchoedTarget.ofOrNull(it)) }, KEY_SEAT_HOST.value, bob.value, joinerNonce, hostNonce)
            }
            board.inject(KEY_SEAT_HOST, bob, AdmitMessage.Challenge(statement.wire))
            test.testScheduler.runCurrent()
        }

        fun proofs(): Int = board.sent(from = bob, to = KEY_SEAT_HOST).filterIsInstance<AdmitMessage.Proof>().size

        fun lastProof(): AdmitMessage.Proof = board.sent(from = bob, to = KEY_SEAT_HOST).filterIsInstance<AdmitMessage.Proof>().last()
    }

    private suspend fun TestScope.challengedJoiner(actAs: ActAs, roomKey: String?, store: DeviceKeyStore? = fakeKeyStore(41)): ChallengedJoiner {
        val board = Switchboard(setOf(KEY_SEAT_HOST, bob))
        val joinerStore = store ?: (actAs as ActAs.Persona).let { fakeKeyStore(41) }
        val room = SeamRoomFactory(
            loom = InMemoryLoom(),
            scope = backgroundScope,
            clock = virtualClock(),
            deviceKeyStore = joinerStore,
            actAs = { actAs },
            deviceId = { "test-device" },
            heartbeatConfig = KEY_SEAT_HEARTBEAT,
            admitTimeout = KEY_SEAT_ADMIT_TIMEOUT,
        ).adopt(board.plug(bob), AdoptRole.Joiner, memberName = "Bob", roomKey = roomKey)
        testScheduler.runCurrent()
        return ChallengedJoiner(this, board, room, bob)
    }

    private companion object {
        val CAROL = PeerId("carol")
        val BOB_AGAIN = PeerId("bob-again")

        /** The Hello a device joiner of the build before this one sent: `ActAsDeviceWireTest`'s capture, protocol 10. */
        const val RECORDED_HELLO: String =
            "619f6568656c6c6fbf6b646973706c61794e616d6563426f626973657373696f6e496466706565722d32686465766963" +
                "6549646870686f6e652d34316f70726f746f636f6c56657273696f6e0a636b657978396469643a6b65793a7a446e6165" +
                "5478666e44345646594c4d634359695a413338784452316b4859336d457474376b6f6b3946525568433937586b6a6f69" +
                "6e65724e6f6e636550................................ffff"

        /** The proof that build answered the challenge with, a version-1 `kuilt/admit-proof`. */
        const val RECORDED_PROOF: String =
            "619f6570726f6f66bf6973746174656d656e7458b000116b75696c742f61646d69742d70726f6f66010009726f6f6d2d" +
                "77697265002102f50d04496125a058f536333a4afebdc461a766e617d3e11b133bb7a12e1977ec0006706565722d3100" +
                "06706565722d32000870686f6e652d34310010................................0000......................" +
                "................................................................................................" +
                "..........ffff"

        /** Whether this hex matches [mask] wherever the mask is not `.`. */
        fun String.matches(mask: String): Boolean = length == mask.length && indices.all { mask[it] == '.' || mask[it] == this[it] }
    }
}
