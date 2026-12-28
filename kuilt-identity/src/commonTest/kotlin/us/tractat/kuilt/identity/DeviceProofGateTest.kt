@file:OptIn(TestOnlyKeyScheme::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The gate's ordered check, one verdict per row. The server's store is [fakeKeyStore], so every
 * signature, the proof's and the pass's, is checked in the fake scheme and never waits on a
 * WebCrypto promise. The nonces run on the test scheduler's own time source and a wall clock read
 * off its virtual time, so `delay` moves both together and every row runs on virtual time on every
 * target, wasmJs included. Only the nonces' HMAC still goes through the platform provider, which
 * [ProofNonces] has no seam for.
 *
 * [Rig.proofChecks] counts the times the gate checked the proof's signature, which it does only once
 * the nonce has checked fresh. So a row whose count is 0 was refused before the signature, and one
 * whose count is 1 got past the nonce check: that is how a row shows which check refused it.
 */
class DeviceProofGateTest {
    @Test
    fun aGoodProofIsProvenOnceAndThenReplayed() = runTest {
        val rig = rig()
        val proof = rig.proof()
        val first = rig.verify(proof)
        val second = rig.verify(proof)
        assertAll(
            { assertEquals(rig.proven(pass = null), first, "the first presentation") },
            { assertEquals(DeviceProofVerdict.Replayed, second, "the same proof again") },
            { assertEquals(2, rig.proofChecks, "the rig: both reached the signature, so the replay is the spend's") },
        )
    }

    @Test
    fun bytesThatAreNotADeviceProofAreMalformed() = runTest {
        val rig = rig()
        val good = rig.proof()
        val rows = listOf(
            "no bytes" to byteArrayOf(),
            "one byte short" to good.copyOf(good.size - 1),
            "a grant's wire" to rig.pass().wire,
        )
        val preconditions = rows.map { (what, bytes) -> what to DeviceProof.decode(bytes) }
        val verdicts = rows.map { (what, bytes) -> what to rig.verify(bytes) }
        val checksBefore = rig.proofChecks
        val control = rig.verify(good)
        assertAll(
            *preconditions.map { (what, decoded) -> { assertNull(decoded, "the rig: $what does not decode") } }.toTypedArray(),
            *verdicts.map { (what, verdict) -> { assertEquals(DeviceProofVerdict.Malformed, verdict, what) } }.toTypedArray(),
            { assertEquals(0, checksBefore, "no signature was checked") },
            { assertEquals(rig.proven(pass = null), control, "the control: the proof whole") },
        )
    }

    @Test
    fun aProofForAnotherOriginOrPathIsWrongAudience() = runTest {
        val rig = rig()
        val rows = listOf(
            "another origin" to rig.proof(audience = "https://elsewhere.example"),
            "the ws form of this origin, never mapped to https" to rig.proof(audience = "wss://boards.example"),
            "another path" to rig.proof(resource = "/other"),
            "this path with a query" to rig.proof(resource = "$RESOURCE?x=1"),
        ).map { (what, proof) -> what to rig.verify(proof) }
        val checksBefore = rig.proofChecks
        val control = rig.verify(rig.proof())
        assertAll(
            *rows.map { (what, verdict) -> { assertEquals(DeviceProofVerdict.WrongAudience, verdict, what) } }.toTypedArray(),
            { assertEquals(0, checksBefore, "no signature was checked") },
            { assertEquals(rig.proven(pass = null), control, "the control: this origin and path") },
        )
    }

    @Test
    fun aWrongAudienceIsRefusedBeforeTheNonceIsTouched() = runTest {
        val rig = rig()
        // A nonce this gate cannot read: had the gate checked the nonce first, the answer would be UnknownNonce.
        val foreign = ProofNonces.create(TTL, ProofNonces.DEFAULT_CAPACITY, testScheduler.timeSource, rig.wall).issue()
        val unknownHere = rig.verify(rig.proof(nonce = foreign))
        val wrongOverForeign = rig.verify(rig.proof(audience = OTHER_AUDIENCE, nonce = foreign))
        // A nonce this gate can spend: had the gate spent it first, its holder's proof would be Replayed.
        val good = rig.nonces.issue()
        val wrongOverGood = rig.verify(rig.proof(audience = OTHER_AUDIENCE, nonce = good))
        val checksBefore = rig.proofChecks
        val holder = rig.verify(rig.proof(nonce = good))
        assertAll(
            { assertEquals(DeviceProofVerdict.UnknownNonce, unknownHere, "the rig: the foreign nonce is unknown here") },
            { assertEquals(DeviceProofVerdict.WrongAudience, wrongOverForeign, "a wrong audience over a nonce unknown here") },
            { assertEquals(DeviceProofVerdict.WrongAudience, wrongOverGood, "a wrong audience over a good nonce") },
            { assertEquals(0, checksBefore, "no signature was checked") },
            { assertEquals(rig.proven(pass = null), holder, "the nonce's holder, after: still unspent") },
        )
    }

    @Test
    fun anotherInstancesNonceIsUnknownNonce() = runTest {
        val rig = rig()
        val other = ProofNonces.create(TTL, ProofNonces.DEFAULT_CAPACITY, testScheduler.timeSource, rig.wall)
        val foreign = other.issue()
        val issuerAccepts = other.check(foreign)
        val verdict = rig.verify(rig.proof(nonce = foreign))
        val checksBefore = rig.proofChecks
        val control = rig.verify(rig.proof())
        assertAll(
            { assertIs<NonceCheck.Fresh>(issuerAccepts, "the rig: its own instance accepts it") },
            { assertEquals(DeviceProofVerdict.UnknownNonce, verdict, "another instance's nonce") },
            { assertEquals(0, checksBefore, "no signature was checked") },
            { assertEquals(rig.proven(pass = null), control, "the control: this gate's own nonce") },
        )
    }

    @Test
    fun aNonceThatRanOutBeforeItsCheckIsExpiredNonceOnVirtualTime() = runTest {
        val rig = rig()
        val lastMoment = rig.proof()
        val late = rig.proof()
        delay(TTL - 1.milliseconds)
        val justInTime = rig.verify(lastMoment)
        delay(1.milliseconds)
        val atTtl = rig.verify(late)
        assertAll(
            { assertEquals(TTL.inWholeMilliseconds, testScheduler.currentTime, "the rig: virtual time moved by the ttl") },
            { assertEquals(rig.proven(pass = null), justInTime, "one millisecond before the ttl") },
            { assertEquals(DeviceProofVerdict.ExpiredNonce, atTtl, "at the ttl") },
            { assertEquals(1, rig.proofChecks, "the expired one never reached the signature: its check refused it") },
        )
    }

    @Test
    fun aNonceThatRunsOutBetweenItsCheckAndItsSpendIsExpiredNonce() = runTest {
        // The signature check takes a millisecond of virtual time, which carries the nonce past its ttl
        // after it checked fresh: NonceSpend.Expired, not NonceCheck.Expired.
        val rig = rig(duringProofCheck = { delay(1.milliseconds) })
        val proof = rig.proof()
        delay(TTL - 1.milliseconds)
        val verdict = rig.verify(proof)
        val checks = rig.proofChecks
        val endedAt = testScheduler.currentTime
        val control = rig.verify(rig.proof())
        assertAll(
            { assertEquals(1, checks, "the rig: it reached the signature, so its check found it fresh") },
            { assertEquals(TTL.inWholeMilliseconds, endedAt, "the rig: the spend came at the ttl") },
            { assertEquals(DeviceProofVerdict.ExpiredNonce, verdict, "expired at its spend") },
            { assertEquals(rig.proven(pass = null), control, "the control: a fresh nonce, the same slow check") },
        )
    }

    @Test
    fun aBadSignatureIsRefusedAndLeavesTheNonceSpendableByItsHolder() = runTest {
        val rig = rig()
        val nonce = rig.nonces.issue()
        val good = rig.proof(nonce = nonce)
        // Someone who saw the nonce in flight signs their own proof over it, and grafts its signature on.
        val theirs = rig.proof(nonce = nonce, signer = fakeDeviceKey(STRANGER))
        val rows = listOf(
            "the last byte of the signature changed" to good.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() },
            "another key's signature over its own proof" to good.copyOf(good.size - SIGNATURE_SIZE) + theirs.copyOfRange(theirs.size - SIGNATURE_SIZE, theirs.size),
        )
        val decoded = rows.map { (what, bytes) -> what to DeviceProof.decode(bytes) }
        val verdicts = rows.map { (what, bytes) -> what to rig.verify(bytes) }
        val checksBefore = rig.proofChecks
        val holder = rig.verify(good)
        assertAll(
            *decoded.map { (what, proof) -> { assertEquals(DEVICE_KEY, assertNotNull(proof, "the rig: $what decodes").subject, "the rig: $what names the holder") } }.toTypedArray(),
            *verdicts.map { (what, verdict) -> { assertEquals(DeviceProofVerdict.BadSignature, verdict, what) } }.toTypedArray(),
            { assertEquals(rows.size, checksBefore, "the rig: each reached the signature") },
            { assertEquals(rig.proven(pass = null), holder, "the holder's own proof, after: the nonce was not spent") },
        )
    }

    @Test
    fun aFullSpentSetIsOverloadedUntilItsEntriesRunOut() = runTest {
        val rig = rig(capacity = 1)
        val first = rig.verify(rig.proof())
        val second = rig.verify(rig.proof())
        val checks = rig.proofChecks
        delay(TTL)
        val afterTtl = rig.verify(rig.proof())
        assertAll(
            { assertEquals(rig.proven(pass = null), first, "the rig: one spent nonce fills a set of one") },
            { assertEquals(DeviceProofVerdict.Overloaded, second, "a second good proof while the first is live") },
            { assertEquals(2, checks, "the rig: both reached the spend") },
            { assertEquals(rig.proven(pass = null), afterTtl, "once the first has run out") },
        )
    }

    @Test
    fun everyPassVerdictComesBackOnAProvenKey() = runTest {
        val rig = rig()
        val now = rig.now()
        val rows = listOf(
            "no pass" to (null to null),
            "a pass to any room of this server" to (rig.pass() to GrantVerdict.Valid),
            "a pass to this room" to (rig.pass(scope = GrantScope.Room(ROOM)) to GrantVerdict.Valid),
            "a pass to another room" to (rig.pass(scope = GrantScope.Room("another-room")) to GrantVerdict.WrongScope),
            "a pass from another server" to (rig.pass(issuer = fakeDeviceKey(STRANGER)) to GrantVerdict.UntrustedIssuer),
            "a pass for another device" to (rig.pass(subject = fakeDidKey(STRANGER)) to GrantVerdict.WrongSubject),
            "an expired pass" to (rig.pass(issuedAt = now - 2.hours.inWholeMilliseconds, notAfter = now - 1.hours.inWholeMilliseconds) to GrantVerdict.Expired),
        ).map { (what, row) -> Triple(what, row.second, rig.verify(rig.proof(), row.first)) }
        // Last, since it revokes the device for every row after it.
        val revokedPass = rig.pass()
        val beforeRevoking = rig.verify(rig.proof(), revokedPass)
        rig.revocations.revoke(DEVICE_KEY, notBefore = now + 1)
        val revoked = rig.verify(rig.proof(), revokedPass)
        assertAll(
            *rows.map { (what, pass, verdict) -> { assertEquals(rig.proven(pass), verdict, what) } }.toTypedArray(),
            { assertEquals(rig.proven(GrantVerdict.Valid), beforeRevoking, "the rig: the pass is good before the revocation") },
            { assertEquals(rig.proven(GrantVerdict.Revoked), revoked, "a pass issued before the device was revoked") },
        )
    }

    @Test
    fun theGatesNowIsReadOnlyForThePass() = runTest {
        // A year on the wall clock passed to verify, and none on the nonces' own time: the nonce is still
        // good, and only the pass sees the year.
        val rig = rig()
        val pass = rig.pass(notAfter = rig.now() + 1.hours.inWholeMilliseconds)
        val yearOn = rig.now() + 365.days.inWholeMilliseconds
        val onTime = rig.verify(rig.proof(), pass)
        val later = rig.gate.verify(rig.proof(), pass, RESOURCE, yearOn)
        assertAll(
            { assertEquals(rig.proven(GrantVerdict.Valid), onTime, "the rig: the pass is good now") },
            { assertEquals(rig.proven(GrantVerdict.Expired), later, "a year on: the proof is still proven, the pass expired") },
        )
    }

    @Test
    fun changedPersonaIdIsBadSignature() = runTest {
        // F6 (#3990): a v2 proof signs the persona, so the network cannot move it into another. The
        // proof's persona changed, its signature kept, against a graph that shows the key valid in
        // both personas: only the signature can refuse it.
        val rig = rig()
        val world = rig.personaWorld()
        rig.admit(world.g)
        rig.admit(world.b)
        val good = rig.proof(persona = world.g.persona)
        val moved = good.withProofField(PERSONA_FIELD, world.b.persona.hashBytes())
        val checksBefore = rig.proofChecks
        val verdict = rig.verify(moved)
        val checks = rig.proofChecks - checksBefore
        val control = rig.verify(good)
        assertAll(
            { assertEquals(world.b.persona, DeviceProof.decode(moved)?.persona, "the rig: the proof now names B") },
            { assertTrue(rig.graphOf(world.b.persona).isValid(DEVICE_KEY), "the rig: the device is valid in B too") },
            { assertEquals(DeviceProofVerdict.BadSignature, verdict, "the persona changed") },
            { assertEquals(1, checks, "the rig: it reached the signature") },
            { assertEquals(rig.proven(pass = null, claimed = world.g.persona), control, "the control: the proof as signed, its nonce unspent") },
        )
    }

    @Test
    fun everyFieldF6CoversIsBadSignatureWhenChanged() = runTest {
        // F6 (#3990): the signature covers the subject, the persona, the audience, the path and the
        // nonce. Each row changes one, to a value the gate would otherwise accept, and keeps the
        // device's signature, so the signature check is what refuses it.
        val rig = rig()
        val world = rig.personaWorld()
        rig.admit(world.g)
        rig.admit(world.b)
        val rows = listOf(
            Row("the subject", RESOURCE) { it.withProofField(SUBJECT_FIELD, fakeDidKey(STRANGER).compressedPoint()) },
            Row("the persona, to another the key is valid in", RESOURCE) { it.withProofField(PERSONA_FIELD, world.b.persona.hashBytes()) },
            Row("the persona, to none", RESOURCE) { it.withProofField(PERSONA_FIELD, byteArrayOf()) },
            Row("the audience, to another this gate answers on", RESOURCE) { it.withProofField(AUDIENCE_FIELD, LAN_AUDIENCE.encodeToByteArray()) },
            Row("the path, presented on that path", OTHER_RESOURCE) { it.withProofField(RESOURCE_FIELD, OTHER_RESOURCE.encodeToByteArray()) },
            Row("the nonce, to another fresh one", RESOURCE) { it.withProofField(NONCE_FIELD, rig.nonces.issue()) },
        ).map { row ->
            val changed = row.change(rig.proof(persona = world.g.persona))
            val before = rig.proofChecks
            val verdict = rig.gate.verify(changed, null, row.resource, rig.now())
            Triple(row.what, verdict, rig.proofChecks - before)
        }
        val control = rig.verify(rig.proof(persona = world.g.persona))
        assertAll(
            *rows.flatMap<_, () -> Unit> { (what, verdict, checks) ->
                listOf(
                    { assertEquals(1, checks, "the rig: $what changed reached the signature") },
                    { assertEquals(DeviceProofVerdict.BadSignature, verdict, "$what changed") },
                )
            }.toTypedArray(),
            { assertEquals(rig.proven(pass = null, claimed = world.g.persona), control, "the control: a proof as signed") },
        )
    }

    @Test
    fun verifyRecordsTheClaimUnjudged() = runTest {
        // At the upgrade no graph has arrived: verify proves the key and records the persona the proof
        // signs, whether or not the key speaks for it, and spends the nonce.
        val rig = rig()
        val world = rig.personaWorld()
        rig.admit(world.a)
        val asA = rig.verify(rig.proof(persona = world.a.persona))
        val asItself = rig.verify(rig.proof())
        assertAll(
            { assertEquals(false, rig.graphOf(world.a.persona).isValid(DEVICE_KEY), "the rig: A never listed the device") },
            { assertEquals(rig.proven(pass = null, claimed = world.a.persona), asA, "the claim, unjudged") },
            { assertEquals(rig.proven(pass = null), asItself, "a device dialling as itself claims none") },
        )
    }

    @Test
    fun gateProvesAPersonaWhenTheGraphShowsTheKeyValid() = runTest {
        // The server holds nothing about G: the device presents G's graph in the first frame.
        val rig = rig()
        val world = rig.personaWorld()
        val proven = rig.judge(rig.proof(persona = world.g.persona), world.g.all)
        val noGraph = rig.judge(rig.proof(persona = world.g.persona), emptyList())
        val stranger = rig.judge(rig.proof(persona = world.g.persona, signer = fakeDeviceKey(STRANGER)), world.g.all)
        assertAll(
            { assertEquals(PersonaVerdict.Proven(DEVICE_KEY, world.g.persona, null), proven, "the device presenting G's graph") },
            { assertEquals(PersonaVerdict.Unproven(DEVICE_KEY, world.g.persona), noGraph, "with no graph and none cached, refused") },
            { assertEquals(PersonaVerdict.Unproven(fakeDidKey(STRANGER), world.g.persona), stranger, "a key G's graph does not hold is refused") },
            { assertNull(rig.personas.graph(world.g.persona), "and the gate cached nothing it was shown") },
        )
    }

    @Test
    fun gateUsesTheCacheWhenNoGraphFrameArrives() = runTest {
        val rig = rig()
        val world = rig.personaWorld()
        val beforeCaching = rig.judge(rig.proof(persona = world.g.persona), emptyList())
        rig.admit(world.g)
        val fromCache = rig.judge(rig.proof(persona = world.g.persona), emptyList())
        assertAll(
            { assertEquals(PersonaVerdict.Unproven(DEVICE_KEY, world.g.persona), beforeCaching, "the control: nothing cached, nothing presented") },
            { assertEquals(PersonaVerdict.Proven(DEVICE_KEY, world.g.persona, null), fromCache, "G cached, nothing presented") },
        )
    }

    @Test
    fun gateRefusesARevokedPersonaKey() = runTest {
        // G's first key revoked the device, and the server heard it. The device presents G's graph
        // without the revocation: the cache's revocation still counts, and the claim is refused.
        val rig = rig()
        val world = rig.personaWorld()
        rig.admit(world.g)
        val before = rig.judge(rig.proof(persona = world.g.persona), world.g.all)
        rig.personas.merge(world.g.persona, listOf(world.revokesDevice), presenterAdmitted = true, now = 0)
        val graph = rig.graphOf(world.g.persona)
        val after = rig.judge(rig.proof(persona = world.g.persona), world.g.all)
        val sibling = rig.judge(rig.proof(persona = world.g.persona, signer = world.first), world.g.all)
        assertAll(
            { assertEquals(PersonaVerdict.Proven(DEVICE_KEY, world.g.persona, null), before, "the rig: proven before the revocation") },
            { assertTrue(graph.hasAuthorityAsDevice(DEVICE_KEY), "the rig: the device keeps authority in its own context, so only isValid can refuse it") },
            { assertEquals(false, graph.isValid(DEVICE_KEY), "the rig: the revocation counts") },
            { assertEquals(PersonaVerdict.Unproven(DEVICE_KEY, world.g.persona), after, "the revoked key's claim is refused") },
            { assertEquals(PersonaVerdict.Proven(world.first.id, world.g.persona, null), sibling, "the control: G's first key still proves G") },
        )
    }

    @Test
    fun aRevocationTheDeviceWithholdsIsStillRefused() = runTest {
        // The server heard G's revocation of the device as news from someone else. The revoked phone
        // presents everything but that revocation. The cache is what refuses it: a gate on an empty
        // cache, judging the same frame, proves the phone.
        val rig = rig()
        val world = rig.personaWorld()
        rig.admit(world.g)
        rig.personas.merge(world.g.persona, listOf(world.revokesDevice), presenterAdmitted = false, now = 0)
        val heard = rig.graphOf(world.g.persona).isValid(DEVICE_KEY)
        val refused = rig.judge(rig.proof(persona = world.g.persona), world.g.all)
        val emptyCache = PersonaCache.inMemory(bound = 8, rig.server.keyScheme)
        val forgetful = DeviceProofGate(rig.server, RevocationList.inMemory(), emptyCache, setOf(AUDIENCE), rig.nonces, ROOM)
        val proven = assertIs<DeviceProofVerdict.Proven>(forgetful.verify(rig.proof(persona = world.g.persona), null, RESOURCE, rig.now()))
        val withoutTheCache = forgetful.judgePersona(proven, world.g.all, rig.now())
        assertAll(
            { assertEquals(false, heard, "the rig: the cache holds the revocation") },
            { assertTrue(world.g.all.none { it is Revocation }, "the rig: the phone withholds it") },
            { assertEquals(PersonaVerdict.Unproven(DEVICE_KEY, world.g.persona), refused, "the cached revocation refuses the claim") },
            { assertEquals(PersonaVerdict.Proven(DEVICE_KEY, world.g.persona, null), withoutTheCache, "the control: without it, the same frame proves the phone") },
        )
    }

    @Test
    fun aKeyValidOnlyInAnotherPersonaIsRefused() = runTest {
        // D2 (#3990): the device is valid in B, and signs a proof naming A, whose graph never listed it.
        val rig = rig()
        val world = rig.personaWorld()
        rig.admit(world.a)
        rig.admit(world.b)
        val asA = rig.judge(rig.proof(persona = world.a.persona), world.b.all)
        val asB = rig.judge(rig.proof(persona = world.b.persona), emptyList())
        assertAll(
            { assertEquals(false, rig.graphOf(world.a.persona).isValid(DEVICE_KEY), "the rig: A never listed the device") },
            { assertEquals(PersonaVerdict.Unproven(DEVICE_KEY, world.a.persona), asA, "naming A, with B's graph beside it") },
            { assertEquals(PersonaVerdict.Proven(DEVICE_KEY, world.b.persona, null), asB, "the control: naming B") },
        )
    }

    @Test
    fun presentedStatementsPastTheCeilingAreTooLargeAndUnread() = runTest {
        // Copies of G's inception pad the frame to the ceiling and one copy past it.
        val rig = rig()
        val world = rig.personaWorld()
        val inception = world.g.inception
        val copies = (DeviceProofGate.MAX_PRESENTED_BYTES - world.g.endorsement.wire.size) / inception.wire.size
        val atCeiling = List(copies) { inception } + world.g.endorsement
        val pastIt = atCeiling + inception
        val under = rig.judge(rig.proof(persona = world.g.persona), atCeiling)
        val checksBefore = rig.proofChecks
        val proven = assertIs<DeviceProofVerdict.Proven>(rig.verify(rig.proof(persona = world.g.persona)))
        val over = rig.gate.judgePersona(proven, pastIt, rig.now())
        val read = rig.proofChecks - checksBefore
        assertAll(
            { assertTrue(atCeiling.sumOf { it.wire.size } <= DeviceProofGate.MAX_PRESENTED_BYTES, "the rig: at or under the ceiling") },
            { assertTrue(pastIt.sumOf { it.wire.size } > DeviceProofGate.MAX_PRESENTED_BYTES, "the rig: past it") },
            { assertEquals(PersonaVerdict.Proven(DEVICE_KEY, world.g.persona, null), under, "the control: at the ceiling, judged") },
            { assertEquals(PersonaVerdict.TooLarge, over, "past the ceiling") },
            { assertEquals(1, read, "past the ceiling, only the proof's own signature was checked: no statement was read") },
        )
    }

    /**
     * A graph stores one signature a copy, and a proof sends what a graph stores, so a copy carrying more
     * is no honest device's: each extra one its proposer lists is one more signature the merge checks (#4149).
     */
    @Test
    fun aCopyCarryingMoreThanOneSignatureIsUnprovenWithNoneChecked() = runTest {
        val rig = rig()
        val world = rig.personaWorld()
        fun padded(statement: PersonaStatement): PersonaStatement {
            val genuine = statement.signatures.single()
            // A merge drops repeats and tries the smallest value first, so each is its own and sorts before the good one.
            val broken = List(EXTRA_SIGNATURES) { i ->
                StatementSignature(genuine.signer, genuine.kind, genuine.value.copyOf().also { it[0] = 0; it[1] = i.toByte() })
            }
            return Graphs.relisted(statement, broken + genuine)
        }
        val before = rig.proofChecks
        rig.personas.merge(world.b.persona, listOf(world.b.inception, padded(world.b.endorsement)), presenterAdmitted = true, now = 0)
        val mergeChecks = rig.proofChecks - before

        suspend fun judged(presented: List<PersonaStatement>): Pair<PersonaVerdict, Int> {
            val proven = assertIs<DeviceProofVerdict.Proven>(rig.verify(rig.proof(persona = world.g.persona)), "the rig: the key is proven")
            val start = rig.proofChecks
            return rig.gate.judgePersona(proven, presented, rig.now()) to rig.proofChecks - start
        }
        val unproven = PersonaVerdict.Unproven(DEVICE_KEY, world.g.persona)
        val endorsement = judged(listOf(world.g.inception, padded(world.g.endorsement)))
        val inception = judged(listOf(padded(world.g.inception), world.g.endorsement))
        val besideAGoodCopy = judged(world.g.all + padded(world.g.endorsement))
        val ofAnotherPersona = judged(world.g.all + padded(world.b.endorsement))
        val single = judged(world.g.all)
        rig.admit(world.g)
        val whenHeld = judged(listOf(padded(world.g.endorsement)))
        assertAll(
            { assertTrue(mergeChecks > EXTRA_SIGNATURES, "the rig: a merge checks each extra signature, $mergeChecks in all") },
            { assertEquals(PersonaVerdict.Proven(DEVICE_KEY, world.g.persona, null), single.first, "the control: one signature a copy") },
            { assertTrue(single.second > 0, "the control: its signatures were checked") },
            { assertEquals(unproven to 0, endorsement, "the endorsement") },
            { assertEquals(unproven to 0, inception, "the inception") },
            { assertEquals(unproven to 0, besideAGoodCopy, "beside a good copy of the same statement") },
            { assertEquals(unproven to 0, ofAnotherPersona, "a statement about another persona") },
            { assertEquals(unproven to 0, whenHeld, "for a persona the server holds") },
        )
    }

    /** The graph is built from the first inception that verifies, so merging the rest would check each one twice. */
    @Test
    fun eachInceptionPresentedIsCheckedOnce() = runTest {
        val rig = rig()
        val world = rig.personaWorld()
        val genuine = world.g.inception.signatures.single()
        val broken = List(EXTRA_SIGNATURES) { i ->
            val value = genuine.value.copyOf().also { it[0] = 0; it[1] = i.toByte() }
            Graphs.relisted(world.g.inception, listOf(StatementSignature(genuine.signer, genuine.kind, value)))
        }
        suspend fun judged(presented: List<PersonaStatement>): Pair<PersonaVerdict, Int> {
            val proven = assertIs<DeviceProofVerdict.Proven>(rig.verify(rig.proof(persona = world.g.persona)), "the rig: the key is proven")
            val start = rig.proofChecks
            return rig.gate.judgePersona(proven, presented, rig.now()) to rig.proofChecks - start
        }
        val alone = judged(world.g.all)
        val behindBroken = judged(broken + world.g.all)
        assertAll(
            { assertEquals(PersonaVerdict.Proven(DEVICE_KEY, world.g.persona, null), behindBroken.first, "the good inception still counts") },
            { assertEquals(EXTRA_SIGNATURES, behindBroken.second - alone.second, "one check for each broken inception") },
        )
    }

    @Test
    fun v1DeviceProofIsRefused() = runTest {
        // A version 1 proof as builds before protocol 17 wrote it, encoded here by hand: this build
        // writes version 2 alone and reads nothing else (personas Task 10.1). The device is valid in
        // G and the server holds G, so the version is the only thing that can refuse it.
        val rig = rig()
        val world = rig.personaWorld()
        rig.admit(world.g)
        val fields = listOf(DEVICE_KEY.compressedPoint(), AUDIENCE.encodeToByteArray(), RESOURCE.encodeToByteArray(), rig.nonces.issue(), byteArrayOf())
        val v1 = StatementCodec.signed(fakeDeviceKey(DEVICE), Layout.encode(TAG, 1, fields))
        val verdict = rig.verify(v1, rig.pass())
        // The control: the same device, nonce served the same way, signing as this build does.
        val v2 = DeviceProof.sign(fakeDeviceKey(DEVICE), AUDIENCE, RESOURCE, rig.nonces.issue()).wire
        val control = rig.verify(v2, rig.pass())
        assertAll(
            { assertEquals(1, v1[VERSION_OFFSET].toInt(), "the rig: a version 1 layout") },
            { assertEquals(DeviceProofVerdict.Malformed, verdict, "a version 1 proof does not decode") },
            { assertEquals(rig.proven(GrantVerdict.Valid), control, "the control: version 2 is proven, with its pass, as itself") },
        )
    }

    @Test
    fun aPassToThePersonaIsGoodForItsProvenDevice() = runTest {
        val rig = rig()
        val world = rig.personaWorld()
        rig.admit(world.g)
        val pass = Grant.issue(
            rig.server.deviceKey(),
            GrantAuthority.Key(rig.server.deviceKey().id),
            GrantSubject.Persona(world.g.persona),
            GrantScope.AnyRoomOfIssuer,
            rig.now(),
            rig.now() + 1.hours.inWholeMilliseconds,
        )
        val atUpgrade = rig.verify(rig.proof(persona = world.g.persona), pass)
        val judged = rig.gate.judgePersona(assertIs<DeviceProofVerdict.Proven>(atUpgrade), emptyList(), rig.now())
        val asItself = rig.verify(rig.proof(), pass)
        assertAll(
            { assertEquals(rig.proven(GrantVerdict.WrongSubject, claimed = world.g.persona), atUpgrade, "at the upgrade, judged for the key alone") },
            { assertEquals(PersonaVerdict.Proven(DEVICE_KEY, world.g.persona, GrantVerdict.Valid), judged, "once G is proven") },
            { assertEquals(rig.proven(GrantVerdict.WrongSubject), asItself, "the control: the same device dialling as itself") },
        )
    }

    @Test
    fun aGateOnNoAudienceIsRefused() = runTest {
        val nonces = ProofNonces.create(TTL, ProofNonces.DEFAULT_CAPACITY, testScheduler.timeSource, VirtualWall(this))
        val server = fakeKeyStore(SERVER)
        assertFailsWith<IllegalArgumentException> {
            DeviceProofGate(server, RevocationList.inMemory(), PersonaCache.inMemory(bound = 1, server.keyScheme), emptySet(), nonces, ROOM)
        }
    }

    /** One field of a proof changed, presented on [resource]. */
    private class Row(val what: String, val resource: String, val change: suspend (ByteArray) -> ByteArray)

    /** A persona with the device in it, endorsed by its first key. */
    private class Persona(val inception: Inception, val endorsement: Endorsement) {
        val persona: PersonaId get() = inception.persona
        val all: List<PersonaStatement> get() = listOf(inception, endorsement)
    }

    /**
     * Three personas: G and B, each with the device endorsed by its own first key, and A, whose first
     * key endorsed only a stranger. [revokesDevice] is G's first key revoking the device.
     */
    private class PersonaWorld(val g: Persona, val b: Persona, val a: Persona, val first: DeviceKey, val revokesDevice: Revocation)

    private class Rig(
        val gate: DeviceProofGate,
        val nonces: ProofNonces,
        val server: DeviceKeyStore,
        val revocations: RevocationList,
        val personas: PersonaCache,
        val wall: Clock,
        private val counter: IntArray,
    ) {
        /** How many signatures have been checked, the server's own passes aside: the proofs', and those of any statement merged. */
        val proofChecks: Int get() = counter[0]

        fun now(): Long = wall.now().toEpochMilliseconds()

        /** A proof [signer] makes over [nonce], a fresh one by default, made out to [audience] at [resource]. */
        suspend fun proof(
            audience: String = AUDIENCE,
            resource: String = RESOURCE,
            nonce: ByteArray? = null,
            signer: DeviceKey = fakeDeviceKey(DEVICE),
            persona: PersonaId? = null,
        ): ByteArray {
            val fresh = nonce ?: nonces.issue()
            val proof = if (persona == null) DeviceProof.sign(signer, audience, resource, fresh) else DeviceProof.sign(signer, audience, resource, fresh, persona)
            return proof.wire
        }

        suspend fun verify(proof: ByteArray, pass: Grant? = null): DeviceProofVerdict = gate.verify(proof, pass, RESOURCE, now())

        /** [proof] verified, which must prove its key, then its persona judged on [presented]. */
        suspend fun judge(proof: ByteArray, presented: Collection<PersonaStatement>): PersonaVerdict =
            gate.judgePersona(assertIs<DeviceProofVerdict.Proven>(verify(proof), "the rig: the key is proven"), presented, now())

        /** Caches [persona] as a server does once it admitted one of its devices. */
        suspend fun admit(persona: Persona) {
            assertNotNull(personas.merge(persona.persona, persona.all, presenterAdmitted = true, now = 0), "the rig: ${persona.persona} is cached")
        }

        fun graphOf(persona: PersonaId): PersonaGraph = assertNotNull(personas.graph(persona), "the rig: $persona is cached")

        suspend fun personaWorld(): PersonaWorld {
            suspend fun persona(first: Int, endorsed: DidKey): Persona {
                val inception = Graphs.incept(first)
                val by = Graphs.key(first)
                return Persona(inception, Graphs.endorse(inception.persona, by, Graphs.device(by, inception), endorsed))
            }
            val g = persona(G_FIRST, DEVICE_KEY)
            val first = Graphs.key(G_FIRST)
            val revokes = Graphs.revoke(g.persona, first, Graphs.device(first, g.endorsement), DEVICE_KEY)
            return PersonaWorld(g, persona(B_FIRST, DEVICE_KEY), persona(A_FIRST, fakeDidKey(STRANGER)), first, revokes)
        }

        /** A pass for the device, issued by this server unless [issuer] says otherwise, an hour long. */
        suspend fun pass(
            scope: GrantScope = GrantScope.AnyRoomOfIssuer,
            issuer: DeviceKey? = null,
            subject: DidKey = DEVICE_KEY,
            issuedAt: Long = now(),
            notAfter: Long = issuedAt + 1.hours.inWholeMilliseconds,
        ): Grant = Grant.issue(issuer ?: server.deviceKey(), subject, scope, issuedAt, notAfter)

        /** What the gate answers for the device's good proof with a pass verdict of [pass], claiming [claimed]. */
        fun proven(pass: GrantVerdict?, claimed: PersonaId? = null): DeviceProofVerdict = DeviceProofVerdict.Proven(DEVICE_KEY, pass, claimed, null)
    }

    /** The wall clock, read off the test scheduler's virtual time, so it moves with the nonces' time source. */
    private class VirtualWall(private val scope: TestScope) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(T + scope.testScheduler.currentTime)
    }

    /**
     * A gate on the server's fake store and nonces on virtual time. [duringProofCheck] runs each time
     * the gate checks a proof's signature, after it is counted.
     */
    private suspend fun TestScope.rig(
        capacity: Int = ProofNonces.DEFAULT_CAPACITY,
        duringProofCheck: suspend () -> Unit = {},
    ): Rig {
        val counter = IntArray(1)
        val scheme = FakeKeyScheme(Random(SERVER)) { operation ->
            if (operation is FakeKeyOperation.Verify && operation.key != fakeDidKey(SERVER)) {
                counter[0]++
                duringProofCheck()
            }
        }
        val server = fakeKeyStore(SERVER, scheme)
        val wall = VirtualWall(this)
        val nonces = ProofNonces.create(TTL, capacity, testScheduler.timeSource, wall)
        val revocations = RevocationList.inMemory()
        val personas = PersonaCache.inMemory(bound = 8, scheme)
        val gate = DeviceProofGate(server, revocations, personas, setOf(AUDIENCE, LAN_AUDIENCE), nonces, ROOM)
        return Rig(gate, nonces, server, revocations, personas, wall, counter)
    }

    /** This proof with field [index] of its layout replaced by [field], its signature kept. */
    private fun ByteArray.withProofField(index: Int, field: ByteArray): ByteArray {
        val (layout, signature) = assertNotNull(Layout.split(this), "the rig: the proof splits")
        val version = layout[VERSION_OFFSET].toInt()
        val fields = assertNotNull(Layout.decode(layout, TAG, version, if (version == 2) 6 else 5), "the rig: the proof's layout decodes")
        return Layout.encode(TAG, version, fields.withField(index, field)) + signature
    }

    private companion object {
        const val SERVER = 0
        const val DEVICE = 1
        const val STRANGER = 2
        val DEVICE_KEY = fakeDidKey(DEVICE)
        const val AUDIENCE = "https://boards.example"
        const val OTHER_AUDIENCE = "https://relay.example"

        /** The second origin the rig's gate answers on. */
        const val LAN_AUDIENCE = "http://192.168.1.20:8080"
        const val RESOURCE = "/board"
        const val OTHER_RESOURCE = "/board/2"
        const val TAG = "kuilt/device-proof"

        /** `u16` tag length, then the 18 bytes of "kuilt/device-proof": the version byte follows. */
        const val VERSION_OFFSET = 2 + 18
        const val SUBJECT_FIELD = 0
        const val AUDIENCE_FIELD = 1
        const val RESOURCE_FIELD = 2
        const val NONCE_FIELD = 3
        const val PERSONA_FIELD = 5

        /** The first keys of the rig's personas G, B and A. */
        const val G_FIRST = 21
        const val B_FIRST = 31
        const val A_FIRST = 41
        const val ROOM = "board-1"
        const val SIGNATURE_SIZE = 64

        /** How many signatures that fail a padded copy lists ahead of the good one. */
        const val EXTRA_SIGNATURES = 40
        val TTL: Duration = 1.seconds

        /** The wall clock's reading at virtual time zero, in epoch milliseconds. */
        const val T = 1_700_000_000_000L
    }
}
