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
    fun aGateOnNoAudienceIsRefused() = runTest {
        val nonces = ProofNonces.create(TTL, ProofNonces.DEFAULT_CAPACITY, testScheduler.timeSource, VirtualWall(this))
        assertFailsWith<IllegalArgumentException> {
            DeviceProofGate(fakeKeyStore(SERVER), RevocationList.inMemory(), emptySet(), nonces, ROOM)
        }
    }

    private class Rig(
        val gate: DeviceProofGate,
        val nonces: ProofNonces,
        val server: DeviceKeyStore,
        val revocations: RevocationList,
        val wall: Clock,
        private val counter: IntArray,
    ) {
        /** How many times the gate has checked a proof's signature. */
        val proofChecks: Int get() = counter[0]

        fun now(): Long = wall.now().toEpochMilliseconds()

        /** A proof [signer] makes over [nonce], a fresh one by default, made out to [audience] at [resource]. */
        suspend fun proof(
            audience: String = AUDIENCE,
            resource: String = RESOURCE,
            nonce: ByteArray? = null,
            signer: DeviceKey = fakeDeviceKey(DEVICE),
        ): ByteArray = DeviceProof.sign(signer, audience, resource, nonce ?: nonces.issue()).wire

        suspend fun verify(proof: ByteArray, pass: Grant? = null): DeviceProofVerdict = gate.verify(proof, pass, RESOURCE, now())

        /** A pass for the device, issued by this server unless [issuer] says otherwise, an hour long. */
        suspend fun pass(
            scope: GrantScope = GrantScope.AnyRoomOfIssuer,
            issuer: DeviceKey? = null,
            subject: DidKey = DEVICE_KEY,
            issuedAt: Long = now(),
            notAfter: Long = issuedAt + 1.hours.inWholeMilliseconds,
        ): Grant = Grant.issue(issuer ?: server.deviceKey(), subject, scope, issuedAt, notAfter)

        /** What the gate answers for the device's good proof with a pass verdict of [pass]. */
        fun proven(pass: GrantVerdict?): DeviceProofVerdict = DeviceProofVerdict.Proven(DEVICE_KEY, pass)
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
        val gate = DeviceProofGate(server, revocations, setOf(AUDIENCE, "http://192.168.1.20:8080"), nonces, ROOM)
        return Rig(gate, nonces, server, revocations, wall, counter)
    }

    private companion object {
        const val SERVER = 0
        const val DEVICE = 1
        const val STRANGER = 2
        val DEVICE_KEY = fakeDidKey(DEVICE)
        const val AUDIENCE = "https://boards.example"
        const val OTHER_AUDIENCE = "https://relay.example"
        const val RESOURCE = "/board"
        const val ROOM = "board-1"
        const val SIGNATURE_SIZE = 64
        val TTL: Duration = 1.seconds

        /** The wall clock's reading at virtual time zero, in epoch milliseconds. */
        const val T = 1_700_000_000_000L
    }
}
