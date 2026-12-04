@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.GrantTrust
import us.tractat.kuilt.identity.Inception
import us.tractat.kuilt.identity.PersonaSealingKey
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.asStatementSigner
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The host's bounded memory of departed members, and the last good pass it signed each (#3222, #3745, #3762). */
class DepartedMembersTest {
    private val key = fakeDidKey(1)

    private suspend fun pass(subject: DidKey, issuedAt: Long, notAfter: Long): Grant =
        Grant.issue(fakeDeviceKey(0), subject, GrantScope.Room("room"), issuedAt, notAfter)

    // A member admitted as its device is held by its key (personas Task 5.5).
    private fun DepartedMembers.record(key: DidKey, previousId: PeerId, pass: Grant, now: Long) = record(GrantSubject.Key(key), previousId, pass, now)
    private fun DepartedMembers.pass(key: DidKey, now: Long): Grant? = pass(GrantSubject.Key(key), now)
    private fun DepartedMembers.take(key: DidKey, now: Long): PeerId? = take(GrantSubject.Key(key), now)

    /**
     * Two tabs leave in either order: the pass issued earlier runs out later. The record keeps the one
     * issued last whichever reaches it first, and names the id that left last.
     */
    @Test
    fun severalTabsKeepTheLatestIdAndTheLastIssuedPass() = runTest {
        val earlier = pass(key, issuedAt = 0, notAfter = 900)
        val later = pass(key, issuedAt = 100, notAfter = 600)
        val earlierFirst = DepartedMembers(RevocationList.inMemory()).apply {
            record(key, PeerId("tab-1"), earlier, now = 200)
            record(key, PeerId("tab-2"), later, now = 300)
        }
        val laterFirst = DepartedMembers(RevocationList.inMemory()).apply {
            record(key, PeerId("tab-2"), later, now = 200)
            record(key, PeerId("tab-1"), earlier, now = 300)
        }
        assertAll(
            { assertEquals(later, earlierFirst.pass(key, now = 400), "the pass the host issued last, arriving last, displaces one that runs out later") },
            { assertEquals(later, laterFirst.pass(key, now = 400), "and arriving first, is not displaced by it") },
            { assertEquals(PeerId("tab-2"), earlierFirst.take(key, now = 400), "the record names the id that left last") },
            { assertEquals(PeerId("tab-1"), laterFirst.take(key, now = 400), "whichever that is") },
        )
    }

    /**
     * #3762's review: a pass issued last but dated more than the clock-skew allowance ahead when the
     * record is written, which the host would refuse as not yet valid, gives way to an earlier good
     * one. Dated exactly at the allowance, it is accepted, so it is still the one issued last.
     */
    @Test
    fun aPostDatedPassGivesWayToAnEarlierGoodOne() = runTest {
        val now = 1_000L
        val allowance = GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        val good = pass(key, issuedAt = 0, notAfter = Grant.NO_EXPIRY)
        val postDated = pass(key, issuedAt = now + allowance + 1, notAfter = now + allowance + 10_000)
        val atTheAllowance = pass(key, issuedAt = now + allowance, notAfter = now + allowance + 10_000)
        fun kept(second: Grant, goodFirst: Boolean): Grant? = DepartedMembers(RevocationList.inMemory()).run {
            if (goodFirst) record(key, PeerId("good-tab"), good, now) else record(key, PeerId("ahead-tab"), second, now)
            if (goodFirst) record(key, PeerId("ahead-tab"), second, now) else record(key, PeerId("good-tab"), good, now)
            pass(key, now)
        }
        assertAll(
            { assertEquals(good, kept(postDated, goodFirst = true), "a post-dated pass arriving last does not displace a good one") },
            { assertEquals(good, kept(postDated, goodFirst = false), "nor does one that was there first") },
            { assertEquals(atTheAllowance, kept(atTheAllowance, goodFirst = true), "control: one dated at the allowance is accepted, and issued last") },
        )
    }

    /**
     * #3762: a pass that never expires but was issued before the device's revocation cutoff, and a
     * good one for an hour issued after it. The good one is kept whichever tab leaves first, and so
     * whichever pass reaches the record last, and whether the revocation came before the departures
     * or after them.
     */
    @Test
    fun aRevokedPassNeverDisplacesAGoodOne() = runTest {
        val revocations = RevocationList.inMemory()
        revocations.revoke(key, notBefore = 100)
        val revoked = pass(key, issuedAt = 0, notAfter = Grant.NO_EXPIRY)
        val good = pass(key, issuedAt = 100, notAfter = 3_600)
        val voidLast = DepartedMembers(revocations).apply {
            record(key, PeerId("good-tab"), good, now = 200)
            record(key, PeerId("void-tab"), revoked, now = 300)
        }
        val goodLast = DepartedMembers(revocations).apply {
            record(key, PeerId("void-tab"), revoked, now = 200)
            record(key, PeerId("good-tab"), good, now = 300)
        }
        val voidAlone = DepartedMembers(revocations).apply { record(key, PeerId("void-tab"), revoked, now = 200) }
        val laterRevocations = RevocationList.inMemory()
        val revokedLater = DepartedMembers(laterRevocations).apply {
            record(key, PeerId("good-tab"), good, now = 200)
            record(key, PeerId("void-tab"), revoked, now = 300)
        }
        laterRevocations.revoke(key, notBefore = 100)
        assertAll(
            { assertEquals(good, voidLast.pass(key, now = 400), "a void pass arriving last does not displace the good one") },
            { assertEquals(good, goodLast.pass(key, now = 400), "nor does one that was there first") },
            { assertEquals(0, voidAlone.size(now = 400), "and a void pass alone is not recorded") },
            { assertEquals(good, revokedLater.pass(key, now = 400), "nor does a revocation made after both were recorded") },
        )
    }

    /** #3762: a revocation made after the record was written drops it, at the next read. */
    @Test
    fun aRecordIsDroppedWhenItsPassIsRevokedAfterItWasWritten() = runTest {
        val revocations = RevocationList.inMemory()
        val departed = DepartedMembers(revocations)
        val other = fakeDidKey(2)
        departed.record(key, PeerId("one"), pass(key, issuedAt = 0, notAfter = Grant.NO_EXPIRY), now = 100)
        departed.record(other, PeerId("two"), pass(other, issuedAt = 0, notAfter = Grant.NO_EXPIRY), now = 100)
        val before = departed.size(now = 200)
        revocations.revoke(key, notBefore = 1)
        assertAll(
            { assertEquals(2, before, "rig: both departures were recorded") },
            { assertNull(departed.pass(key, now = 200), "the revoked key's record is dropped") },
            { assertEquals(1, departed.size(now = 200), "and only it: another key's record stays") },
            { assertNull(departed.take(key, now = 200), "with the id it held") },
        )
    }

    /**
     * #3943, and personas Task 5.5: a member admitted as a persona is held by the persona, so its
     * record is kept until the pass runs out or the persona is revoked. Revoking the key of the device
     * that left does not drop it, since another device of the persona may come back on it; the key of
     * whichever device returns is checked when it presents the pass. A key pass the member was issued
     * at protocol 12 goes too when the persona is revoked, though its subject is a key.
     */
    @Test
    fun aPersonaHoldersRecordIsKeptUntilThePersonaIsRevoked() = runTest {
        val persona = Inception.create(fakeDeviceKey(5).asStatementSigner(), PersonaSealingKey(fakeDidKey(6).compressedPoint()), recoveryKeys = emptyList()).persona
        val holder = GrantSubject.Persona(persona)
        val toPersona = Grant.issue(
            fakeDeviceKey(0), GrantAuthority.Key(fakeDidKey(0)), GrantSubject.Persona(persona), GrantScope.Room("room"), issuedAt = 0, notAfter = Grant.NO_EXPIRY,
        )
        val toKey = pass(key, issuedAt = 0, notAfter = Grant.NO_EXPIRY)
        suspend fun keptAfter(kept: Grant, revoke: suspend RevocationList.() -> Unit): Grant? {
            val revocations = RevocationList.inMemory()
            val departed = DepartedMembers(revocations)
            departed.record(holder, PeerId("one"), kept, now = 100)
            check(departed.pass(holder, now = 200) == kept) { "rig: recorded like any good pass" }
            revocations.revoke()
            return departed.pass(holder, now = 200)
        }
        val untouched = keptAfter(toPersona) { }
        val ownKey = keptAfter(toPersona) { revoke(key, notBefore = 1) }
        val wholePersona = keptAfter(toPersona) { revoke(holder, notBefore = 1) }
        val keyPassPersonaRevoked = keptAfter(toKey) { revoke(holder, notBefore = 1) }
        val keyPassKeyRevoked = keptAfter(toKey) { revoke(key, notBefore = 1) }
        assertAll(
            { assertEquals(toPersona, untouched, "control: kept") },
            { assertEquals(toPersona, ownKey, "the departed device's own cutoff leaves it for the persona's other devices") },
            { assertNull(wholePersona, "dropped once its persona is revoked") },
            { assertNull(keyPassPersonaRevoked, "a key pass held by the persona goes with the persona") },
            { assertNull(keyPassKeyRevoked, "and with its own key") },
        )
    }

    /**
     * A persona holder's record keeps a pass naming the persona over a newer one naming a key: a v12
     * device of the persona leaving after a v13 one leaves a pass only its own key can use, and every
     * other device of the persona would lose the way back. Either order of departure keeps it. The
     * control is a key holder, which keeps the newer pass as always.
     */
    @Test
    fun aPersonaHoldersRecordPrefersAPassToThePersonaOverANewerKeyPass() = runTest {
        val persona = Inception.create(fakeDeviceKey(5).asStatementSigner(), PersonaSealingKey(fakeDidKey(6).compressedPoint()), recoveryKeys = emptyList()).persona
        val holder = GrantSubject.Persona(persona)
        val toPersona = Grant.issue(
            fakeDeviceKey(0), GrantAuthority.Key(fakeDidKey(0)), GrantSubject.Persona(persona), GrantScope.Room("room"), issuedAt = 10, notAfter = Grant.NO_EXPIRY,
        )
        val newerToKey = pass(key, issuedAt = 20, notAfter = Grant.NO_EXPIRY)
        fun keptAfter(holderOf: GrantSubject, vararg departures: Grant): Grant? = DepartedMembers(RevocationList.inMemory()).run {
            departures.forEachIndexed { i, departed -> record(holderOf, PeerId("tab-$i"), departed, now = 100) }
            pass(holderOf, now = 100)
        }
        val personaFirst = keptAfter(holder, toPersona, newerToKey)
        val keyFirst = keptAfter(holder, newerToKey, toPersona)
        val olderKeyPass = pass(key, issuedAt = 5, notAfter = Grant.NO_EXPIRY)
        val asKey = keptAfter(GrantSubject.Key(key), olderKeyPass, newerToKey)
        assertAll(
            { assertEquals(toPersona, personaFirst, "the persona's pass stays when a newer key pass follows it") },
            { assertEquals(toPersona, keyFirst, "and displaces a newer key pass recorded first") },
            { assertEquals(newerToKey, asKey, "control: a key holder keeps the newer of its passes") },
        )
    }

    @Test
    fun readingThePassForgetsNothingButTakingDoes() = runTest {
        val departed = DepartedMembers(RevocationList.inMemory())
        val good = pass(key, issuedAt = 0, notAfter = 900)
        departed.record(key, PeerId("one"), good, now = 100)
        val first = departed.pass(key, now = 200)
        val second = departed.pass(key, now = 200)
        val taken = departed.take(key, now = 200)
        assertAll(
            { assertEquals(good, first) },
            { assertEquals(good, second, "a read leaves the record for the return that takes it") },
            { assertEquals(PeerId("one"), taken) },
            { assertNull(departed.pass(key, now = 200), "taken on return") },
        )
    }

    @Test
    fun aRecordIsForgottenWhenItsPassRunsOutOrALaterDeparturePushesItOut() = runTest {
        val departed = DepartedMembers(RevocationList.inMemory(), capacity = 2)
        val other = fakeDidKey(2)
        val third = fakeDidKey(3)
        departed.record(key, PeerId("one"), pass(key, issuedAt = 0, notAfter = 500), now = 100)
        val beforeExpiry = departed.pass(key, now = 499)
        val atExpiry = departed.pass(key, now = 500)
        departed.record(key, PeerId("one"), pass(key, issuedAt = 600, notAfter = 2_000), now = 700)
        departed.record(other, PeerId("two"), pass(other, issuedAt = 600, notAfter = 2_000), now = 800)
        departed.record(third, PeerId("three"), pass(third, issuedAt = 600, notAfter = 2_000), now = 900)
        assertAll(
            { assertEquals(500, beforeExpiry?.notAfter, "rig: kept until its pass runs out") },
            { assertNull(atExpiry, "and forgotten when it does") },
            { assertNull(departed.pass(key, now = 1_000), "the oldest departure is pushed out past the capacity") },
            { assertEquals(2, departed.size(now = 1_000)) },
        )
    }
}
