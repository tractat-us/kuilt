package us.tractat.kuilt.conformance

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import us.tractat.kuilt.conformance.DeviceKeyStoreFixture.KeyWriteInterruption
import us.tractat.kuilt.conformance.DeviceKeyStoreFixture.UnreadableKey
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantAuthority
import us.tractat.kuilt.identity.GrantScope
import us.tractat.kuilt.identity.GrantSubject
import us.tractat.kuilt.identity.GrantTrust
import us.tractat.kuilt.identity.KeptPersona
import us.tractat.kuilt.identity.PersonaDeviceKey
import us.tractat.kuilt.identity.PersonaKeyHandle
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Reusable contract test suite for [DeviceKeyStore] implementations.
 *
 * A device is recognised when it comes back only if it comes back with the same key, so a store has
 * one job that matters: hand back the same key, made once, for as long as it promises to keep it —
 * and when what it kept is damaged, hand back a *new* key rather than a crash. Every [Test] here is a
 * required invariant of that contract.
 *
 * Subclass and implement [newFixture] and [newPersonaFixture]. Lives in `commonMain` of
 * `:kuilt-conformance`, beside [DurableStoreConformanceSuite], so every store — the in-memory one, each
 * platform store in `:kuilt-identity`, and a store a consumer writes against the public interface —
 * subclasses it from its own test source set on whichever targets it exists for.
 *
 * Every [DeviceKeyStore] is also a [us.tractat.kuilt.identity.PersonaKeyStore], so this suite extends
 * [PersonaKeyStoreConformanceSuite] and runs its properties too, over the fixture [newPersonaFixture]
 * returns: the persona keys need a medium a reopen shares even where the device key keeps nothing.
 *
 * ```kotlin
 * class SecureEnclaveDeviceKeyStoreConformanceTest : DeviceKeyStoreConformanceSuite() {
 *     override suspend fun newPersonaFixture(): PersonaKeyStoreFixture = TODO("the persona keys' hooks")
 *
 *     override suspend fun newFixture(): DeviceKeyStoreFixture {
 *         val place = freshKeychainService()
 *         return DeviceKeyStoreFixture.Durable(
 *             reopen = { clock, beforeKeyIsMade -> SecureEnclaveDeviceKeyStore(place, clock, beforeKeyIsMade) },
 *             corruptKey = { place.overwriteKeyItem(byteArrayOf(1, 2, 3)) },
 *             // …one hook per failure the store must survive
 *         )
 *     }
 * }
 * ```
 *
 * ## What the suite rests on, and checks
 *
 * - **[newFixture] hands back an unshared medium.** [distinctFixturesAreDistinctDevices] checks it.
 * - **A reopen crosses a handle boundary.** The [DeviceKeyStoreFixture.Durable] arm asserts the
 *   reopened store and the key it returns are different objects, and that the reopened store made no
 *   key ([KeyGate.made] is zero), so a reopen that returned a cached store, or quietly made a fresh
 *   key, is a red rather than a pass.
 * - **Every damage hook really damages.** Each damage property first runs a control reopen that keeps
 *   the key, so a "new key after damage" verdict cannot come from a store that never kept one.
 * - **Every rig says whether it fired.** A hook for a state the medium may not be able to reach
 *   returns a two-armed answer — [DeviceKeyStoreFixture.UnreadableKey] and
 *   [DeviceKeyStoreFixture.KeyWriteInterruption] — and the arm that claims the state was reached
 *   carries a probe the property checks, so a hook that does nothing reds instead of passing.
 *   [DeviceKeyStoreFixture.UnreadableGrants] has one arm, since every durable medium can fail a
 *   read, and its probe must throw for the property to pass.
 *
 * ## Replace damage, refuse a medium that cannot answer
 *
 * The suite pushes a store two ways at once, and they must not be confused. A key that *was read*
 * and is not a key — truncated, edited, two halves of different keys — is damage, and the store
 * replaces it: the device carries on as a new device. A key the medium *cannot read right now* — a
 * permission it lacks, a file system loop, a Keychain locked before the first unlock — is not damage,
 * and the store throws: replacing it would turn a passing condition into a new identity on every
 * launch it lasts for. [anUnreadableKeyIsRefusedNotReplaced] is the second half.
 *
 * Grants get the same split. A record that was read and does not decode is dropped
 * ([corruptGrantsAreDroppedNotFatal]); a record the medium cannot read right now is refused, and is
 * never rewritten while it is out of reach ([unreadableGrantsAreRefusedNotRewritten]). Reading that
 * failure as "no grants" would let the next [DeviceKeyStore.keepGrant] write a record holding only
 * the new grant over every grant the device had.
 *
 * ## What it deliberately does not require
 *
 * - **That a store drops grants when it replaces a key.** A kept grant names the old key, and kuilt
 *   presents only the passes naming the key its proof is signed by (a room's Proof and a dial's
 *   query alike), so a grant kept across a replacement is never presented beside the new key, where
 *   it would tell the host the two keys are one device. Keeping it is the store's choice (though
 *   while it is kept it can stand in for the new key's first pass under the same issuer and scope), and the suite does not check it; [DeviceKeyStore.forget] is the call that erases
 *   every grant.
 * - **That a replacement is reported.** A store should log it, and a platform store's own tests can
 *   assert its log line, but a log line is a platform backend's business and not reachable here.
 *
 * ## What it cannot detect
 *
 * That a durable store's bytes reached stable storage rather than the operating system's cache. A
 * reopen in one process reads through the same page cache, so dropping an `fsync` reds nothing here —
 * the residual [DurableStoreConformanceSuite] states for the same reason. And how well the key is
 * *kept* — file permissions, a Keychain accessibility class, a non-extractable browser key — is each
 * platform store's own test, since the contract cannot see where a key lives.
 */
public abstract class DeviceKeyStoreConformanceSuite : PersonaKeyStoreConformanceSuite() {

    /**
     * Returns a **fresh medium** for one test: a new temp directory, a new Keychain service name, a new
     * IndexedDB database — sharing nothing with any fixture an earlier call returned.
     *
     * The fixture's arm is a decision the subclass states once; see [DeviceKeyStoreFixture] for why it
     * is two-armed and not a nullable hook.
     */
    protected abstract suspend fun newFixture(): DeviceKeyStoreFixture

    /**
     * The clock every store the suite opens reads, held at [T]: no grant here has run out at [T], so no
     * property but [keepingAPassDropsTheHeldPassesThatHaveRunOut], which moves a clock of its own, sees
     * a pass dropped for its age.
     */
    private val clock: Clock = SuiteClock(T)

    // ── The key ──────────────────────────────────────────────────────────────

    /**
     * The first call makes a key and every call after returns it, and the key signs under its own name.
     *
     * The gate count is what makes "made once" observable at all: comparing ids would pass for a store
     * that made a key on every call and happened to keep the first.
     */
    @Test
    public fun aKeyIsMadeOnceAndSignsUnderItsOwnName(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val gate = KeyGate()
        val store = newFixture().open(clock, gate::pass)

        val first = store.deviceKey()
        val second = store.deviceKey()
        val signature = second.sign(MESSAGE)
        val verifies = first.id.verify(MESSAGE, signature)

        assertAll(
            { assertEquals(1, gate.made, "one key is made, on the first call, and none after") },
            { assertEquals(first.id, second.id, "every call names the same key") },
            { assertTrue(verifies, "the stored key signs under its own name") },
        )
    }

    /**
     * Concurrent first calls agree on one key, and a store makes it once.
     *
     * The interleaving is forced rather than hoped for: the gate yields while the first key is being
     * made, so every one of the [CALLERS] callers has entered [DeviceKeyStore.deviceKey] before the key
     * exists, and the test asserts that they had. An unguarded store makes [CALLERS] keys here, every
     * time. The knob: at one caller this property switches off entirely; any count above one switches
     * it on, and fifty keeps the miss loud.
     */
    @Test
    public fun concurrentFirstCallsAgreeOnOneKey(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        var callersInside = 0
        var callersInsideWhileMaking = -1
        val gate = KeyGate {
            yield() // let every other caller reach the store while this key is still being made
            callersInsideWhileMaking = callersInside
        }
        val store = fixture.open(clock, gate::pass)

        val ids = List(CALLERS) {
            async {
                callersInside++
                store.deviceKey().id
            }
        }.awaitAll()
        val later = store.deviceKey().id

        assertAll(
            { assertEquals(CALLERS, callersInsideWhileMaking, "precondition: all $CALLERS calls were in flight while the key was made") },
            { assertEquals(1, gate.made, "one key made for $CALLERS concurrent first calls") },
            { assertEquals(setOf(later), ids.toSet(), "every call, concurrent or later, names the same key") },
        )
        if (fixture is DeviceKeyStoreFixture.Durable) {
            assertEquals(later, fixture.open(clock) { }.deviceKey().id, "and the one key agreed on is the one kept")
        }
    }

    /**
     * The fixture precondition the rest of this file rests on: two fixtures are two devices.
     *
     * Against a subclass whose fixtures shared one medium, an earlier test's key would answer a later
     * test's first call, and every "a new key is made" assertion below would be reporting on leftovers.
     */
    @Test
    public fun distinctFixturesAreDistinctDevices(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val one = newFixture().open(clock) { }.deviceKey().id
        val other = newFixture().open(clock) { }.deviceKey().id
        assertNotEquals(one, other, "two fresh fixtures must not share a key")
    }

    // ── Restart ──────────────────────────────────────────────────────────────

    /**
     * What a restart does to the key: the [DeviceKeyStoreFixture.Durable] arm keeps it, the
     * [DeviceKeyStoreFixture.KeepsNothing] arm forgets it. The wrong arm is a red in both directions.
     *
     * On the durable arm the reopened key must also **sign** under the name. A store that kept the name
     * and lost the private half would answer [DeviceKey.id] correctly and fail every proof it was asked
     * for, and comparing ids alone cannot see that.
     */
    @Test
    public fun aRestartKeepsTheKeyOrForgetsIt(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> {
                val store = fixture.open(clock) { }
                val key = store.deviceKey()
                val gate = KeyGate()
                val reopened = fixture.open(clock, gate::pass)
                val reopenedKey = reopened.deviceKey()
                val verifies = key.id.verify(MESSAGE, reopenedKey.sign(MESSAGE))
                assertAll(
                    { assertNotSame(store, reopened, "precondition: a reopen is a new store, not the old one") },
                    { assertNotSame(key, reopenedKey, "precondition: the reopened key was read back, not shared") },
                    { assertEquals(0, gate.made, "a reopen reads the kept key; it makes none") },
                    { assertEquals(key.id, reopenedKey.id, "the same device after a restart") },
                    { assertTrue(verifies, "and the reopened key still signs under that name") },
                )
            }
        }
    }

    /** What a restart does to the grants: kept by the durable arm, forgotten by the other. */
    @Test
    public fun grantsSurviveARestartOrAreForgotten(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.open(clock) { }
        val me = store.deviceKey().id
        val host = DeviceKey.generate()
        val roomA = grant(host, me, T, GrantScope.Room("A"))
        val anyRoom = grant(host, me, T + 1_000, GrantScope.AnyRoomOfIssuer)
        store.keepGrant(roomA)
        store.keepGrant(anyRoom)
        val before = store.grants().toSet()

        val after = fixture.open(clock) { }.grants().toSet()

        assertAll(
            { assertEquals(setOf(roomA, anyRoom), before, "precondition: both grants are held before the restart") },
            {
                when (fixture) {
                    is DeviceKeyStoreFixture.Durable -> assertEquals(before, after, "a restart keeps every grant")
                    is DeviceKeyStoreFixture.KeepsNothing -> assertEquals(emptySet<Grant>(), after, "a restart forgets every grant")
                }
            },
        )
    }

    // ── Forgetting ───────────────────────────────────────────────────────────

    /**
     * [DeviceKeyStore.forget] makes the same store a stranger at once: its next [DeviceKeyStore.deviceKey]
     * makes one new key under a new name that signs, and it holds no grants — not from either issuer, in
     * either scope. On the durable arm the medium agrees after a restart, so a store that only dropped
     * its in-memory copy, or only filtered its grants, reds.
     *
     * The precondition is asserted, not assumed: a key was made and both grants were held before the
     * forget, so "a new key and no grants" cannot come from a store that never had either.
     */
    @Test
    public fun aForgottenStoreIsAStrangerAtOnce(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val gate = KeyGate()
        val store = fixture.open(clock, gate::pass)
        val before = store.deviceKey().id
        val held = keepTwoGrants(store, before)
        val heldBefore = store.grants().toSet()
        val madeBefore = gate.made

        store.forget()
        val after = store.deviceKey()
        val verifies = after.id.verify(MESSAGE, after.sign(MESSAGE))
        val grantsAfter = store.grants()
        val restarted = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.let { it.deviceKey().id to it.grants() }

        assertAll(
            { assertEquals(1, madeBefore, "precondition: a key was made before the forget") },
            { assertEquals(held, heldBefore, "precondition: both grants were held before the forget") },
            { assertNotEquals(before, after.id, "after a forget the same store answers a new key") },
            { assertEquals(2, gate.made, "made by the store, once, on the first call after the forget") },
            { assertTrue(verifies, "and the new key signs under its own name") },
            { assertEquals(emptyList<Grant>(), grantsAfter, "and the store holds no grants, from any issuer in any scope") },
            {
                if (restarted != null) {
                    assertEquals(after.id to emptyList<Grant>(), restarted, "the medium keeps the new key and no grants")
                }
            },
        )
    }

    /**
     * A forget reaches the medium, not just the store's memory: a store opened after the forget, by a
     * restart that never asks the forgotten store for a key again, makes a new key and finds no grants.
     *
     * On the durable arm a control reopen first proves the medium kept the key and the grants, so the
     * new key after the forget is the forget's doing. On the [DeviceKeyStoreFixture.KeepsNothing] arm a
     * restart forgets everything anyway, so this property holds there by construction and proves only
     * that the forget did not throw.
     */
    @Test
    public fun aForgottenStoreIsAStrangerAfterARestart(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.open(clock) { }
        val before = store.deviceKey().id
        val held = keepTwoGrants(store, before)
        val heldBefore = store.grants().toSet()
        val control = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.let { it.deviceKey().id to it.grants().toSet() }

        store.forget()
        val gate = KeyGate()
        val reopened = fixture.open(clock, gate::pass)
        val after = reopened.deviceKey().id
        val grantsAfter = reopened.grants()

        assertAll(
            { assertEquals(held, heldBefore, "precondition: both grants were held before the forget") },
            { if (control != null) assertEquals(before to held, control, "precondition: a restart before the forget keeps the key and grants") },
            { assertNotEquals(before, after, "a store opened after the forget answers a new key") },
            { assertEquals(1, gate.made, "which that store made") },
            { assertEquals(emptyList<Grant>(), grantsAfter, "and holds no grants") },
        )
    }

    /**
     * Forgetting twice is harmless, and so is forgetting a store that never made a key: a wipe resumed
     * after a kill runs the forget again, possibly in a new process over a medium the first run already
     * erased, possibly before the first run ever made a key.
     *
     * Three arms, one store each: two forgets in a row on a store that holds a key and a grant; a forget
     * on a store that has made nothing, twice; and, on the durable arm, a forget from a store reopened
     * over a medium another store already erased, which is the resumed wipe. Each ends asking for a key,
     * which must be made once and be new.
     */
    @Test
    public fun forgettingTwiceIsHarmless(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val gate = KeyGate()
        val store = fixture.open(clock, gate::pass)
        val before = store.deviceKey().id
        val held = keepTwoGrants(store, before)
        val heldBefore = store.grants().toSet()
        store.forget()
        val secondForget = failureOf { store.forget() }
        val afterTwice = store.deviceKey().id
        val grantsAfterTwice = store.grants()

        val neverGate = KeyGate()
        val neverMade = newFixture().open(clock, neverGate::pass)
        val forgetBeforeAnyKey = failureOf {
            neverMade.forget()
            neverMade.forget()
        }
        val madeBeforeAnyKey = neverGate.made
        val firstKeyAfterForgets = failureOf { neverMade.deviceKey() }
        val grantsNeverMade = neverMade.grants()

        val resumed = (fixture as? DeviceKeyStoreFixture.Durable)?.let { durable ->
            store.forget()
            val resumeGate = KeyGate()
            val resumedStore = durable.open(clock, resumeGate::pass)
            val resumeFailure = failureOf { resumedStore.forget() }
            Triple(resumeFailure, resumedStore.deviceKey().id, resumeGate.made)
        }

        assertAll(
            { assertEquals(held, heldBefore, "precondition: a key and both grants were held before the forgets") },
            { assertNull(secondForget, "a second forget does not throw") },
            { assertNotEquals(before, afterTwice, "and the store still answers a new key") },
            { assertEquals(2, gate.made, "made once after the two forgets") },
            { assertEquals(emptyList<Grant>(), grantsAfterTwice, "holding no grants") },
            { assertEquals(0, madeBeforeAnyKey, "precondition: forgetting a store that never made a key made none") },
            { assertNull(forgetBeforeAnyKey, "forgetting a store that never made a key does not throw") },
            { assertNull(firstKeyAfterForgets, "and that store still makes its first key") },
            { assertEquals(1, neverGate.made, "once") },
            { assertEquals(emptyList<Grant>(), grantsNeverMade, "holding no grants") },
            {
                if (resumed != null) {
                    val (resumeFailure, resumedKey, resumedMade) = resumed
                    assertNull(resumeFailure, "a forget resumed over an erased medium does not throw")
                    assertNotEquals(afterTwice, resumedKey, "and the key the first run left is gone too")
                    assertEquals(1, resumedMade, "the resumed store makes its own new key")
                }
            },
        )
    }

    /**
     * A forget that arrives while a first [DeviceKeyStore.deviceKey] is making the key waits for it and
     * then erases it: the key made during the race is not the key the store answers afterwards, and the
     * store and its medium agree on that later key.
     *
     * The interleaving is forced: the gate yields while the first key is being made, and the forget is
     * called from inside that window, which the test asserts. A forget that did not take the store's
     * lock would run inside the window, find nothing to erase, and then the first call would cache and
     * write the key the forget was meant to erase. A grant kept before the race must be gone after it.
     */
    @Test
    public fun aForgetRacingAFirstKeyLeavesTheStoreConsistent(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        var making = false
        var forgetCalledWhileMaking = false
        val makingStarted = CompletableDeferred<Unit>()
        val gate = KeyGate {
            making = true
            makingStarted.complete(Unit)
            yield() // let the forget arrive while this key is still being made
            making = false
        }
        val store = fixture.open(clock, gate::pass)
        val held = grant(DeviceKey.generate(), DeviceKey.generate().id, T)
        store.keepGrant(held)
        val heldBefore = store.grants()

        val racing = async { store.deviceKey().id }
        val forgetting = async {
            makingStarted.await()
            forgetCalledWhileMaking = making
            store.forget()
        }
        val raced = racing.await()
        forgetting.await()
        val after = store.deviceKey().id
        val grantsAfter = store.grants()
        val restarted = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.let { it.deviceKey().id to it.grants() }

        assertAll(
            { assertEquals(listOf(held), heldBefore, "precondition: a grant was held before the race") },
            { assertTrue(forgetCalledWhileMaking, "precondition: the forget was called while the first key was being made") },
            { assertNotEquals(raced, after, "the key made while the forget waited is erased by it") },
            { assertEquals(2, gate.made, "and one new key is made after the forget") },
            { assertEquals(emptyList<Grant>(), grantsAfter, "the store holds no grants") },
            {
                if (restarted != null) {
                    assertEquals(after to emptyList<Grant>(), restarted, "the medium keeps the key the store answers, and no grants")
                }
            },
        )
    }

    // ── Grants ───────────────────────────────────────────────────────────────

    /**
     * The one rule every store applies: the newest grant per issuer **and** scope, where a tie keeps
     * the held one. The one exception, a pass on a room's `Welcome` kept with
     * [DeviceKeyStore.keepFreshGrant], is [aFreshPassReplacesOneDatedBeyondTheAllowance]'s.
     *
     * The tie is its own knob: two grants issued at the same instant are the one case where "newer"
     * and "not older" disagree, so a store comparing with `>=` passes every other line here and fails
     * that one. On the durable arm the rule is read again after a restart, which is what catches a
     * store whose cache applies the rule while its medium appends every grant it was given.
     */
    @Test
    public fun keepsTheNewestGrantPerIssuerAndScope(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.open(clock) { }
        val me = store.deviceKey().id
        val host = DeviceKey.generate()
        val other = DeviceKey.generate()
        val middle = grant(host, me, T + 1_000)
        val older = grant(host, me, T)
        val sameInstant = grant(host, me, T + 1_000)
        val roomA = grant(host, me, T, GrantScope.Room("A")) // older, but another scope
        val fromOther = grant(other, me, T) // older, but another issuer
        val newer = grant(host, me, T + 2_000)

        store.keepGrant(middle)
        store.keepGrant(older)
        store.keepGrant(sameInstant)
        val afterIgnored = store.grants()
        store.keepGrant(roomA)
        store.keepGrant(fromOther)
        store.keepGrant(newer)
        val kept = store.grants()
        val expected = setOf(newer, roomA, fromOther)
        // Read as a list, not a set, on both sides: a medium that appended a duplicate would collapse
        // back into the expected set and pass.
        val keptAcrossRestart = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.grants()

        assertAll(
            { assertNotEquals(middle, sameInstant, "precondition: the tie is two different grants") },
            { assertEquals(listOf(middle), afterIgnored, "an older grant, and one issued at the same instant, are ignored") },
            { assertEquals(expected, kept.toSet(), "a newer grant replaces the held one; another scope or issuer sits beside it") },
            { assertEquals(expected.size, kept.size, "each exactly once") },
            {
                if (keptAcrossRestart != null) {
                    assertEquals(expected, keptAcrossRestart.toSet(), "and the kept medium holds what the rule kept")
                    assertEquals(expected.size, keptAcrossRestart.size, "each exactly once")
                }
            },
        )
    }

    /**
     * [DeviceKeyStore.keepGrant] never lets an older copy displace the grant held, however much older
     * (Decided 21): a renewal replayed or delivered late, more than [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS]
     * behind the pass held, is ignored like any other. A renewal names no Hello, so nothing tells a
     * replay from a fresh pass, and only [DeviceKeyStore.keepFreshGrant] may give a held pass up for an
     * older one. On the durable arm the rule is read again after a restart.
     */
    @Test
    public fun anOlderRenewalNeverDisplacesTheHeldPass(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.open(clock) { }
        val me = store.deviceKey().id
        val host = DeviceKey.generate()
        val held = grant(host, me, T + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS + HOUR)
        val replayed = grant(host, me, T)
        store.keepGrant(held)
        store.keepGrant(replayed)
        val kept = store.grants()
        val keptAcrossRestart = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.grants()

        assertAll(
            { assertEquals(listOf(held), kept, "an older renewal, however much older, is ignored") },
            { if (keptAcrossRestart != null) assertEquals(listOf(held), keptAcrossRestart, "and the kept medium holds the held pass") },
        )
    }

    /**
     * Keeping a pass drops every held pass that ran out more than
     * [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] ago by the store's clock, whoever issued it and whatever
     * slot it sat in, so a host that mints a room per connection does not grow the store by one dead
     * pass per connection (#4044). The allowance is the one a host gives a pass's date: a pass the
     * store's clock calls expired by less than that may still be good on the clock of the host that
     * will check it, so it is kept. A pass that never expires is never dropped.
     *
     * Every pass is kept while the clock reads [T], when none has run out, so the precondition shows the
     * store held each one; then the clock moves and one more pass is kept. The edge is a knob of its
     * own: a pass exactly the allowance past its [Grant.notAfter] goes, and one a millisecond short of
     * it stays, so a store that compared without the allowance, or with `>` for `>=`, reds on one line.
     * On the durable arm the drop is read again after a restart, so a store whose cache drops the
     * passes while its medium keeps them reds too.
     */
    @Test
    public fun keepingAPassDropsTheHeldPassesThatHaveRunOut(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val clock = SuiteClock(T)
        val fixture = newFixture()
        val store = fixture.open(clock) { }
        val me = store.deviceKey().id
        val host = DeviceKey.generate()
        val now = T + 10 * HOUR
        val allowance = GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        suspend fun pass(room: String, notAfter: Long) = Grant.issue(host, me, GrantScope.Room(room), T, notAfter)
        val longGone = pass("long-gone", T + HOUR)
        val atTheEdge = pass("at-the-edge", now - allowance)
        val withinAllowance = pass("within-allowance", now - allowance + 1)
        val live = pass("live", now + HOUR)
        val forever = pass("forever", Grant.NO_EXPIRY)
        val held = listOf(longGone, atTheEdge, withinAllowance, live, forever)
        held.forEach { store.keepGrant(it) }
        val heldBefore = store.grants()

        clock.at = now
        val next = Grant.issue(DeviceKey.generate(), me, GrantScope.AnyRoomOfIssuer, now, now + HOUR)
        store.keepGrant(next)
        val kept = store.grants()
        val keptAcrossRestart = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.grants()
        val expected = setOf(withinAllowance, live, forever, next)

        assertAll(
            { assertEquals(held.toSet(), heldBefore.toSet(), "precondition: every pass is held while none has run out") },
            { assertEquals(expected, kept.toSet(), "the passes run out by more than the allowance are gone; the rest stay beside the new one") },
            { assertEquals(expected.size, kept.size, "each exactly once") },
            {
                if (keptAcrossRestart != null) {
                    assertEquals(expected, keptAcrossRestart.toSet(), "and the kept medium no longer holds them")
                    assertEquals(expected.size, keptAcrossRestart.size, "each exactly once")
                }
            },
        )
    }

    /**
     * [DeviceKeyStore.keepFreshGrant] gives up a held grant dated more than
     * [GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS] after the one it keeps, although that one is older;
     * [DeviceKeyStore.keepGrant] never does (identity Task 2.5, Decided 21 and 24).
     *
     * A pass issued while the host's clock ran ahead is refused as `NotYetValid` once the clock is
     * set back, and the device goes through ordinary admission, whose `Welcome` hands it a fresh pass
     * dated by the corrected clock. That `Welcome` answers the device's own latest Hello, so the pass
     * on it is no replay, and the room keeps it with `keepFreshGrant`. A renewal names no Hello, so the
     * same older grant through `keepGrant` leaves the held one in place.
     *
     * One store per arm, so no arm reads another's grants, each read again after a restart on the
     * durable arm. The two paths, in both arrival orders:
     * - the fresh pass after a post-dated one: replaces it through `keepFreshGrant`, and not through
     *   `keepGrant`;
     * - the post-dated pass after the fresh one: newer, so it replaces the fresh one either way, as
     *   any newer grant does;
     * - the boundary: a held pass dated exactly the allowance ahead is one its issuer still accepts,
     *   so it is kept. A store comparing with `>=` fails there and nowhere else;
     * - the control: a newer held pass within the allowance is kept.
     */
    @Test
    public fun aFreshPassReplacesOneDatedBeyondTheAllowance(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val host = DeviceKey.generate()
        val postDatedAt = T + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS + 1

        /** The issue dates kept after [firstAt] then [secondAt], each kept freshly or not, and after a restart. */
        suspend fun kept(firstAt: Long, firstFresh: Boolean, secondAt: Long, secondFresh: Boolean): Pair<List<Long>, List<Long>?> {
            val fixture = newFixture()
            val store = fixture.open(clock) { }
            val me = store.deviceKey().id
            for ((at, fresh) in listOf(firstAt to firstFresh, secondAt to secondFresh)) {
                val grant = grant(host, me, at)
                if (fresh) store.keepFreshGrant(grant) else store.keepGrant(grant)
            }
            val restarted = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.grants()
            return store.grants().map { it.issuedAt } to restarted?.map { it.issuedAt }
        }

        val freshAfterPostDated = kept(postDatedAt, false, T, secondFresh = true)
        val renewalAfterPostDated = kept(postDatedAt, false, T, secondFresh = false)
        val postDatedAfterFresh = kept(T, true, postDatedAt, secondFresh = false)
        val postDatedFreshAfterFresh = kept(T, true, postDatedAt, secondFresh = true)
        val boundary = kept(T + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS, false, T, secondFresh = true)
        val newerWithin = kept(T + 1, false, T, secondFresh = true)

        fun Pair<List<Long>, List<Long>?>.assertKept(expected: Long, message: String) {
            assertEquals(listOf(expected), first, message)
            if (second != null) assertEquals(listOf(expected), second, "$message, after a restart")
        }
        assertAll(
            { freshAfterPostDated.assertKept(T, "a fresh pass replaces one dated beyond the allowance") },
            { renewalAfterPostDated.assertKept(postDatedAt, "the same pass kept as a renewal does not") },
            { postDatedAfterFresh.assertKept(postDatedAt, "a newer pass replaces the held one, kept as a renewal") },
            { postDatedFreshAfterFresh.assertKept(postDatedAt, "and kept freshly") },
            { boundary.assertKept(T + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS, "a pass dated exactly the allowance ahead is kept") },
            { newerWithin.assertKept(T + 1, "control: a newer pass within the allowance is kept") },
        )
    }

    /**
     * The newest pass is kept per issuer, scope **and subject** (personas Task 3.9): a host hands this
     * device's key and each of its personas a pass of its own, and none displaces another. Kept per
     * issuer and scope alone, a second persona's pass would replace the first's, and a persona's pass
     * the device's, so one of them would come back a stranger.
     *
     * The issuer a pass is kept under is the whole authority: the key, for a key's pass, and the
     * persona with the device that signed for it, for a persona's pass (personas Task 5.5, ruled on
     * #3949). So a pass sibling B signs sits beside the one sibling A signed rather than replacing it:
     * B may since have been revoked, or not yet know it was, and its later pass must not push A's good
     * one out. Within one signer's slot the newest still wins, and an older one is ignored. A key's
     * pass and a persona's pass signed by one key are two issuers.
     *
     * One scope throughout, so no line here can pass by the scope alone; on the durable arm the rule
     * is read again after a restart.
     */
    @Test
    public fun keepsTheNewestGrantPerIssuerScopeAndSubject(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.open(clock) { }
        val me = GrantSubject.Key(store.deviceKey().id)
        val work = GrantSubject.Persona(PERSONA_A)
        val home = GrantSubject.Persona(PERSONA_B)
        val host = DeviceKey.generate()
        val laptop = DeviceKey.generate()
        val phone = DeviceKey.generate()
        val asHost = GrantAuthority.Key(host.id)
        val laptopAsPersona = GrantAuthority.Persona(PERSONA_C, laptop.id)
        val phoneAsPersona = GrantAuthority.Persona(PERSONA_C, phone.id)

        val toMe = grant(host, asHost, me, T)
        val toWork = grant(host, asHost, work, T)
        val toHome = grant(host, asHost, home, T)
        val laptopsToWork = grant(laptop, laptopAsPersona, work, T)
        val laptopAsItselfToWork = grant(laptop, GrantAuthority.Key(laptop.id), work, T)
        val phonesToWork = grant(phone, phoneAsPersona, work, T + 1_000)
        val olderFromPhone = grant(phone, phoneAsPersona, work, T - 1_000)

        listOf(toMe, toWork, toHome, laptopsToWork, laptopAsItselfToWork).forEach { store.keepGrant(it) }
        val beforeRenewal = store.grants().toSet()
        store.keepGrant(phonesToWork)
        store.keepGrant(olderFromPhone)
        val kept = store.grants()
        val expected = setOf(toMe, toWork, toHome, laptopsToWork, phonesToWork, laptopAsItselfToWork)
        val keptAcrossRestart = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.grants()

        assertAll(
            {
                assertEquals(
                    setOf(toMe, toWork, toHome, laptopsToWork, laptopAsItselfToWork), beforeRenewal,
                    "one host's passes to the device and to two personas, a persona's pass and its signer's own, all side by side",
                )
            },
            { assertEquals(expected, kept.toSet(), "a sibling's newer pass for the persona sits beside the laptop's; an older one from the same sibling is ignored") },
            { assertEquals(expected.size, kept.size, "each exactly once") },
            {
                if (keptAcrossRestart != null) {
                    assertEquals(expected, keptAcrossRestart.toSet(), "and the kept medium holds what the rule kept")
                    assertEquals(expected.size, keptAcrossRestart.size, "each exactly once")
                }
            },
        )
    }

    /**
     * [DeviceKeyStore.keepFreshGrant]'s exception is kept per issuer, scope and subject too: a fresh pass
     * gives up a post-dated one only under its own subject. A fresh pass to one persona leaves another's
     * post-dated pass from the same host where it is; the control, a fresh pass under the same subject,
     * replaces it.
     */
    @Test
    public fun aFreshPassReplacesOnlyItsOwnSubjectsPostDatedPass(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val host = DeviceKey.generate()
        val asHost = GrantAuthority.Key(host.id)
        val postDatedAt = T + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS + 1

        /** The post-dated pass and the fresh one, and what the store holds after keeping both. */
        suspend fun kept(freshSubject: GrantSubject): Triple<Grant, Grant, Set<Grant>> {
            val store = newFixture().open(clock) { }
            val postDated = grant(host, asHost, GrantSubject.Persona(PERSONA_A), postDatedAt)
            val fresh = grant(host, asHost, freshSubject, T)
            store.keepGrant(postDated)
            store.keepFreshGrant(fresh)
            return Triple(postDated, fresh, store.grants().toSet())
        }

        val (postDated, toOther, keptOther) = kept(GrantSubject.Persona(PERSONA_B))
        val (_, toSame, keptSame) = kept(GrantSubject.Persona(PERSONA_A))
        assertAll(
            { assertEquals(setOf(postDated, toOther), keptOther, "a fresh pass to another persona sits beside the post-dated one") },
            { assertEquals(setOf(toSame), keptSame, "control: a fresh pass to the same persona replaces it") },
        )
    }

    /**
     * [DeviceKeyStore.forgetGrants] erases every pass naming one persona or one of its device keys, as the
     * subject it lets back in or as its issuer, and no other: a retired persona's passes are void
     * wherever they are held (spec Decided 23). That includes the pass a persona room keeps today, which
     * names the persona's key on this device and no persona at all. Another persona's passes, another
     * key's and the device's own stay. On the durable arm the medium agrees after a restart. Forgetting
     * again, or forgetting a persona and key no pass names, changes nothing and does not throw.
     */
    @Test
    public fun forgetGrantsErasesOnlyThePassesNamingThePersona(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.open(clock) { }
        val me = GrantSubject.Key(store.deviceKey().id)
        val host = DeviceKey.generate()
        val personasKey = DeviceKey.generate()
        val othersKey = DeviceKey.generate()
        val asHost = GrantAuthority.Key(host.id)
        val toRetired = grant(host, asHost, GrantSubject.Persona(PERSONA_A), T)
        val fromRetired = grant(host, GrantAuthority.Persona(PERSONA_A, host.id), me, T)
        val toRetiredsKey = grant(host, asHost, GrantSubject.Key(personasKey.id), T)
        val byRetiredsKey = grant(personasKey, GrantAuthority.Key(personasKey.id), me, T)
        val toOther = grant(host, asHost, GrantSubject.Persona(PERSONA_B), T)
        val toOthersKey = grant(host, asHost, GrantSubject.Key(othersKey.id), T)
        val toMe = grant(host, asHost, me, T)
        val held = setOf(toRetired, fromRetired, toRetiredsKey, byRetiredsKey, toOther, toOthersKey, toMe)
        val kept = setOf(toOther, toOthersKey, toMe)
        held.forEach { store.keepGrant(it) }
        val before = store.grants().toSet()

        store.forgetGrants(PERSONA_A, setOf(personasKey.id))
        val after = store.grants().toSet()
        val again = failureOf { store.forgetGrants(PERSONA_A, setOf(personasKey.id)) }
        val nothingNamed = failureOf { store.forgetGrants(PERSONA_C, setOf(DeviceKey.generate().id)) }
        val afterAgain = store.grants().toSet()
        val restarted = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.grants()?.toSet()

        assertAll(
            { assertEquals(held, before, "precondition: all seven passes were held") },
            { assertEquals(kept, after, "the passes to and from the persona and its key are gone, and only those") },
            { assertNull(again, "forgetting the persona's passes again does not throw") },
            { assertNull(nothingNamed, "nor does forgetting a persona and key no pass names") },
            { assertEquals(kept, afterAgain, "and neither changes what is held") },
            { if (restarted != null) assertEquals(kept, restarted, "the medium agrees after a restart") },
        )
    }

    /**
     * [DeviceKeyStore.forget] erases persona passes with the rest: passes to the device's personas and
     * passes issued in a persona's name, so after an account deletion nothing on the device names a
     * persona (spec § Forgetting). On the durable arm the medium agrees after a restart.
     */
    @Test
    public fun forgetErasesPersonaPasses(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newFixture()
        val store = fixture.open(clock) { }
        val me = GrantSubject.Key(store.deviceKey().id)
        val host = DeviceKey.generate()
        val held = setOf(
            grant(host, GrantAuthority.Key(host.id), GrantSubject.Persona(PERSONA_A), T),
            grant(host, GrantAuthority.Key(host.id), GrantSubject.Persona(PERSONA_B), T),
            grant(host, GrantAuthority.Persona(PERSONA_C, host.id), me, T),
        )
        held.forEach { store.keepGrant(it) }
        val before = store.grants().toSet()

        store.forget()
        val after = store.grants()
        val restarted = (fixture as? DeviceKeyStoreFixture.Durable)?.open(clock) { }?.grants()

        assertAll(
            { assertEquals(held, before, "precondition: two personas' passes and one issued in a persona's name were held") },
            { assertEquals(emptyList<Grant>(), after, "the forget erases every persona pass") },
            { if (restarted != null) assertEquals(emptyList<Grant>(), restarted, "and the medium holds none after a restart") },
        )
    }

    // ── Forgetting the device, keeping a persona (#4309) ──────────────────────

    /**
     * [DeviceKeyStore.forget] keeping a persona erases the device key and everything else, and leaves the
     * kept persona its keys, with their heads, and exactly the passes [DeviceKeyStore.forgetGrants] would
     * erase for it, but for one that also names the device key. A kept key signs its next statement
     * after the next [DeviceKeyStore.deviceKey] makes a new device key. A kept handle the store does not
     * hold is ignored, and so is a kept persona nothing names. Read through the store that forgot and
     * through a reopen over the same medium.
     *
     * Runs over [newPersonaFixture], whose reopen shares the medium on every arm, the in-memory store's
     * included, so the kept keys can be read back at all.
     */
    @Test
    public fun forgetKeepingAPersonaKeepsItsKeysAndPassesOnly(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val fixture = newPersonaFixture()
        val store = fixture.newStore()
        val world = keepWorld(store)
        val before = Pair(store.grants().toSet(), store.personaKeyHandles().toSet())

        store.forget(world.keep)
        val after = Pair(store.grants().toSet(), store.personaKeyHandles().toSet())
        val newDevice = store.deviceKey().id
        val reopened = fixture.reopen()
        val restarted = Triple(reopened.grants().toSet(), reopened.personaKeyHandles().toSet(), reopened.deviceKey().id)
        val calls = mutableListOf<Composed>()
        val signs = thrownBy { assertNotNull(reopened.personaKey(world.keptKeys.first().handle)).signNext(composer(calls), ::wireOf) }
        val otherSigns = thrownBy { world.otherKey.signNext(composer(), ::wireOf) }

        assertAll(
            { assertEquals(world.keptPasses + world.erasedPasses, before.first, "precondition: every pass was held") },
            { assertEquals(world.keptHandles + world.otherKey.handle, before.second, "precondition: every key was held") },
            { assertEquals(world.keptPasses, after.first, "only the kept persona's passes stay, and none naming the device key") },
            { assertEquals(world.keptHandles, after.second, "only the kept persona's keys stay") },
            { assertNotEquals(world.device, newDevice, "the next device key is new") },
            { assertEquals(Triple(world.keptPasses, world.keptHandles, newDevice), restarted, "the medium agrees after a restart") },
            { assertNull(signs, "a kept key signs after the new device key is made") },
            { assertEquals(listOf(2L), calls.map { it.seq }, "its next statement, after the one it signed before") },
            { assertIs<IllegalStateException>(otherSigns, "a key not kept signs no more") },
        )
    }

    /**
     * A [DeviceKeyStore.forget] keeping a persona that a kill cuts short, run again, ends where an uncut
     * one does. The documented order is grants, then persona keys, then the device key, so the arms are
     * the media that order can leave: the grants already rewritten; the persona keys not kept erased
     * too; and the whole forget done (a kill after it returned), each brought about through the store's
     * own members and then forgotten again by a store reopened over the medium.
     *
     * What it cannot reach: a kill inside a platform's own step, such as between the grants record's
     * temporary write and its rename. That is the durable store's atomic write, which
     * [DurableStoreConformanceSuite] checks.
     */
    @Test
    public fun aForgetKeepingAPersonaCutShortAndRunAgainEndsTheSame(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val arms = listOf("the grants rewritten", "the persona keys erased", "the whole forget done")
        val outcomes = arms.map { arm ->
            val fixture = newPersonaFixture()
            val store = fixture.newStore()
            // Cut after the grants step, the passes are already the kept ones; the last arm sorts them itself.
            val world = keepWorld(store, holdErased = arm == arms[2])
            when (arm) {
                arms[0] -> Unit
                arms[1] -> store.forgetPersonaKey(world.otherKey.handle)
                else -> store.forget(world.keep)
            }
            val cutAt = Pair(store.grants().toSet(), store.personaKeyHandles().toSet())
            val rerun = thrownBy { fixture.reopen().forget(world.keep) }
            val reopened = fixture.reopen()
            Outcome(arm, world, cutAt, rerun, reopened.grants().toSet(), reopened.personaKeyHandles().toSet(), reopened.deviceKey().id)
        }

        val expectedHandlesAtCut = listOf(true, false, false)
        assertAll(
            *outcomes.zip(expectedHandlesAtCut).flatMap { (o, otherHeld) ->
                listOf<() -> Unit>(
                    { assertEquals(o.world.keptPasses, o.cutAt.first, "precondition, ${o.arm}: the grants were already the kept ones") },
                    {
                        val atCut = if (otherHeld) o.world.keptHandles + o.world.otherKey.handle else o.world.keptHandles
                        assertEquals(atCut, o.cutAt.second, "precondition, ${o.arm}: the keys held at the cut")
                    },
                    { assertNull(o.rerun, "${o.arm}: the forget run again does not throw") },
                    { assertEquals(o.world.keptPasses, o.grants, "${o.arm}: the kept passes, and only those") },
                    { assertEquals(o.world.keptHandles, o.handles, "${o.arm}: the kept keys, and only those") },
                    { assertNotEquals(o.world.device, o.device, "${o.arm}: and a new device key") },
                )
            }.toTypedArray(),
        )
    }

    /**
     * A forget keeping a persona over a grants record that cannot be read back keeps no pass, the kept
     * persona's included, as [DeviceKeyStore.grants] then answers none, and still keeps its keys. Only
     * the durable arm can damage a record; the in-memory arm is [assertForgets].
     */
    @Test
    public fun aForgetKeepingAPersonaOverUnreadableGrantsKeepsNoPass(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> {
                val store = fixture.open(clock) { }
                val device = store.deviceKey().id
                val host = DeviceKey.generate()
                val key = store.newPersonaKey()
                val toKept = grant(host, GrantAuthority.Key(host.id), GrantSubject.Persona(PERSONA_A), T)
                store.keepGrant(toKept)
                val control = fixture.open(clock) { }.grants()

                fixture.corruptGrants()
                val reopened = fixture.open(clock) { }
                reopened.forget(setOf(KeptPersona(PERSONA_A, setOf(key.handle), setOf(key.id))))
                val restarted = fixture.open(clock) { }
                val grantsAfter = restarted.grants()
                val handlesAfter = restarted.personaKeyHandles()
                val deviceAfter = restarted.deviceKey().id

                assertAll(
                    { assertEquals(listOf(toKept), control, "precondition: the kept persona's pass was held before the damage") },
                    { assertEquals(emptyList<Grant>(), grantsAfter, "no pass is kept") },
                    { assertEquals(listOf(key.handle), handlesAfter, "but the kept key is") },
                    { assertNotEquals(device, deviceAfter, "and the device key is new") },
                )
            }
        }
    }

    /** One arm of [aForgetKeepingAPersonaCutShortAndRunAgainEndsTheSame], as read after it ran. */
    private class Outcome(
        val arm: String,
        val world: KeepWorld,
        val cutAt: Pair<Set<Grant>, Set<PersonaKeyHandle>>,
        val rerun: Throwable?,
        val grants: Set<Grant>,
        val handles: Set<PersonaKeyHandle>,
        val device: DidKey,
    )

    /**
     * A store holding a persona to keep ([PERSONA_A], two keys on this device and one elsewhere), another
     * persona ([PERSONA_B], one key), and passes: the kept persona's, and those a forget keeping it erases.
     */
    private class KeepWorld(
        val device: DidKey,
        val keep: Set<KeptPersona>,
        val keptKeys: List<PersonaDeviceKey>,
        val otherKey: PersonaDeviceKey,
        val keptPasses: Set<Grant>,
        val erasedPasses: Set<Grant>,
    ) {
        val keptHandles: Set<PersonaKeyHandle> get() = keptKeys.map { it.handle }.toSet()
    }

    /**
     * Builds a [KeepWorld] in [store]: each key signs once, and the passes are kept. The erased passes
     * are kept too when [holdErased], so the store holds what a forget keeping [PERSONA_A] must sort;
     * without it the store holds what such a forget leaves of its passes, as one cut short after its
     * first step does.
     */
    private suspend fun keepWorld(store: DeviceKeyStore, holdErased: Boolean = true): KeepWorld {
        val device = store.deviceKey()
        val host = DeviceKey.generate()
        val keptElsewhere = DeviceKey.generate()
        val keptKeys = List(2) { store.newPersonaKey() }
        val otherKey = store.newPersonaKey()
        (keptKeys + otherKey).forEach { it.signNext(composer(), ::wireOf) }
        val asHost = GrantAuthority.Key(host.id)
        suspend fun pass(signer: DeviceKey, issuer: GrantAuthority, subject: GrantSubject) =
            Grant.issue(signer, issuer, subject, GrantScope.AnyRoomOfIssuer, T, Grant.NO_EXPIRY)
        val stranger = GrantSubject.Key(DeviceKey.generate().id)
        val kept = setOf(
            pass(host, asHost, GrantSubject.Persona(PERSONA_A)),
            pass(host, asHost, GrantSubject.Key(keptKeys[0].id)),
            pass(host, asHost, GrantSubject.Key(keptKeys[1].id)),
            pass(keptElsewhere, GrantAuthority.Persona(PERSONA_A, keptElsewhere.id), stranger),
            pass(keptElsewhere, GrantAuthority.Key(keptElsewhere.id), stranger),
        )
        val erased = setOf(
            pass(host, asHost, GrantSubject.Key(device.id)),
            pass(host, asHost, GrantSubject.Persona(PERSONA_B)),
            pass(host, asHost, GrantSubject.Key(otherKey.id)),
            // Each names the kept persona and the device key: the ruling's first edge.
            pass(keptElsewhere, GrantAuthority.Persona(PERSONA_A, keptElsewhere.id), GrantSubject.Key(device.id)),
            pass(device, GrantAuthority.Key(device.id), GrantSubject.Persona(PERSONA_A)),
        )
        (if (holdErased) kept + erased else kept).forEach { store.keepGrant(it) }
        val keep = setOf(
            KeptPersona(PERSONA_A, keptKeys.map { it.handle }.toSet() + ABSENT_HANDLE, keptKeys.map { it.id }.toSet() + keptElsewhere.id),
            KeptPersona(PERSONA_C, setOf(ABSENT_HANDLE), emptySet()),
        )
        return KeepWorld(device.id, keep, keptKeys, otherKey, kept, erased)
    }

    // ── Damage: what a durable medium can suffer and the in-memory reference cannot ───────────

    /**
     * A key the store cannot read back — a truncated file, garbage in a Keychain item — is replaced
     * with a new key, and the app keeps working as a new device: no throw, and no prompt.
     */
    @Test
    public fun aCorruptKeyIsReplacedNotFatal(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> assertReplacedAfter(fixture, "corrupted") { fixture.corruptKey() }
        }
    }

    /**
     * A key whose private half does not sign for the name it is stored under is refused like a corrupt
     * one. This is the self-test's property: without it a store reading such a pair would hand out a
     * name it cannot prove, and the device would fail every admission while looking healthy.
     */
    @Test
    public fun aKeyThatFailsItsSelfTestIsReplaced(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> {
                var claimed: DidKey? = null
                val replacement = assertReplacedAfter(fixture, "replaced by a mismatched pair") {
                    claimed = fixture.plantMismatchedKey()
                }
                assertNotEquals(claimed, replacement, "the store must not adopt the name the mismatched key claims")
            }
        }
    }

    /** A cleared key — a deleted file, a removed Keychain item — starts the device afresh, without a throw. */
    @Test
    public fun aClearedKeyStartsAsANewDevice(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> assertReplacedAfter(fixture, "cleared") { fixture.clearKey() }
        }
    }

    /**
     * A crash part-way through writing a key leaves the store readable: the key held before the write
     * is still the key, and a later write over the crash's leftovers succeeds.
     *
     * Two phases, because a store writes a key in two situations. Over a held key (replacing a corrupt
     * one), a crash must leave the held key in force. Over no key (a first launch), a crash must leave
     * a medium the next launch can make a key in.
     */
    @Test
    public fun anInterruptedKeyWriteLeavesTheStoreReadable(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> {
                val held = fixture.open(clock) { }.deviceKey().id
                val crashOverHeld = fixture.interruptKeyWrite()
                val residueOverHeld = (crashOverHeld as? KeyWriteInterruption.LeftResidue)?.residue?.invoke()
                val overHeld = KeyGate()
                val afterCrashOverHeld = fixture.open(clock, overHeld::pass).deviceKey().id

                fixture.clearKey()
                val crashOverNothing = fixture.interruptKeyWrite()
                val planted = (crashOverNothing as? KeyWriteInterruption.LeftResidue)?.residue?.invoke()
                val overNothing = KeyGate()
                val fresh = fixture.open(clock, overNothing::pass).deviceKey().id // writes a key over the residue
                val residueAfterWrite = (crashOverNothing as? KeyWriteInterruption.LeftResidue)?.residue?.invoke()
                val freshAgain = fixture.open(clock) { }.deviceKey().id

                assertAll(
                    {
                        assertEquals(
                            crashOverHeld::class, crashOverNothing::class,
                            "precondition: the medium answers the same way both times",
                        )
                    },
                    {
                        if (crashOverNothing is KeyWriteInterruption.LeftResidue) {
                            assertNotNull(residueOverHeld, "rig: the residue existed before the reopen over a held key")
                            assertNotNull(planted, "rig: the residue existed before the reopen over no key")
                            assertTrue(
                                residueAfterWrite == null || !residueAfterWrite.contentEquals(planted),
                                "the next key write leaves the crash's residue gone or overwritten",
                            )
                        }
                    },
                    { assertEquals(held, afterCrashOverHeld, "a crash while writing over a held key leaves the held key") },
                    { assertEquals(0, overHeld.made, "and makes no new one") },
                    { assertEquals(1, overNothing.made, "over no key, the next launch makes one") },
                    { assertNotEquals(held, fresh, "precondition: the cleared key really was gone") },
                    { assertEquals(fresh, freshAgain, "and that key is kept, despite the crash's leftovers") },
                )
            }
        }
    }

    /**
     * A key the medium cannot read *right now* is refused, not replaced: [DeviceKeyStore.deviceKey]
     * throws, no key is made, and once the medium can read again the original key is back.
     *
     * The other half of [aCorruptKeyIsReplacedNotFatal]. A store that answered "no key" whenever the
     * read failed would pass every damage property and turn each passing fault into a new identity.
     */
    @Test
    public fun anUnreadableKeyIsRefusedNotReplaced(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> {
                val held = fixture.open(clock) { }.deviceKey().id
                when (val rig = fixture.makeKeyUnreadable()) {
                    is UnreadableKey.Rigged -> {
                        val gate = KeyGate()
                        val failure = failureOf { fixture.open(clock, gate::pass).deviceKey() }
                        rig.restore()
                        val afterRestore = fixture.open(clock) { }.deviceKey().id
                        assertAll(
                            { assertNotNull(failure, "a key the medium cannot read throws, rather than starting a new device") },
                            { assertEquals(0, gate.made, "and no key is made") },
                            { assertEquals(held, afterRestore, "once the medium can read again, the original key is back") },
                        )
                    }
                    is UnreadableKey.CannotOccur ->
                        assertEquals(held, fixture.open(clock) { }.deviceKey().id, "the key is still the key")
                }
            }
        }
    }

    /**
     * Two stores open over one medium at once — the app called the platform default twice, or two
     * processes share a directory — are one device: one key between them, and neither store's grants
     * lost to the other's write.
     *
     * The first calls overlap through the gate, so both stores are inside [DeviceKeyStore.deviceKey]
     * before either has made a key. A store whose stores each cached the medium would make two keys
     * here, and the second store's grant write would drop the first's.
     */
    @Test
    public fun twoStoresOverOneMediumAreOneDevice(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> {
                val gateA = KeyGate { yield() }
                val gateB = KeyGate { yield() }
                val a = fixture.open(clock, gateA::pass)
                val b = fixture.open(clock, gateB::pass)
                val idA = async { a.deviceKey().id }
                val idB = async { b.deviceKey().id }
                val me = idA.await()
                val alsoMe = idB.await()

                val host = DeviceKey.generate()
                val intoA = grant(host, me, T, GrantScope.Room("A"))
                val intoB = grant(host, me, T, GrantScope.Room("B"))
                a.keepGrant(intoA)
                b.keepGrant(intoB)
                val seenByA = a.grants().toSet()
                val kept = fixture.open(clock) { }.grants().toSet()

                assertAll(
                    { assertNotSame(a, b, "precondition: two stores, not one") },
                    { assertEquals(1, gateA.made + gateB.made, "one key made between two stores over one medium") },
                    { assertEquals(me, alsoMe, "both stores name the same device") },
                    { assertEquals(setOf(intoA, intoB), kept, "neither store's grant is lost to the other's write") },
                    { assertEquals(setOf(intoA, intoB), seenByA, "and each store sees the grant the other kept") },
                )
            }
        }
    }

    /**
     * Grants the store cannot read back are dropped, not fatal: the key is untouched, the device holds
     * no grants, and the next grant it is given is kept. A grant is not a secret and a lost one costs
     * only an ordinary admission next time, so dropping them is the right failure.
     */
    @Test
    public fun corruptGrantsAreDroppedNotFatal(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> {
                val store = fixture.open(clock) { }
                val me = store.deviceKey().id
                val host = DeviceKey.generate()
                store.keepGrant(grant(host, me, T))
                val control = fixture.open(clock) { }.grants().size

                fixture.corruptGrants()
                val reopened = fixture.open(clock) { }
                val keyAfter = reopened.deviceKey().id
                val grantsAfter = reopened.grants()
                val next = grant(host, me, T + 1_000)
                reopened.keepGrant(next)
                val keptAfterward = fixture.open(clock) { }.grants()

                assertAll(
                    { assertEquals(1, control, "precondition: the grant was kept before the damage") },
                    { assertEquals(me, keyAfter, "damaged grants do not touch the key") },
                    { assertEquals(emptyList<Grant>(), grantsAfter, "unreadable grants are dropped") },
                    { assertEquals(listOf(next), keptAfterward, "and the next grant is kept") },
                )
            }
        }
    }

    /**
     * A grants record the medium cannot read *right now* is refused, not read as "no grants":
     * [DeviceKeyStore.grants] and [DeviceKeyStore.keepGrant] throw an [Exception], nothing writes the
     * record while it is out of reach, and once the medium can read again the held grant is intact.
     *
     * The other half of [corruptGrantsAreDroppedNotFatal]. An iPhone reaches it after a restart, before
     * its first unlock, when the grants file's protection class keeps it closed; a permission the
     * process lacks reaches it on any platform. Where the medium refuses the read but would still take
     * a new record, a store that answered "no grants" for a failed read would keep a new grant by
     * writing a record holding only that grant, over every grant the device held.
     *
     * The rig must fire: its probe reads the record straight off the medium, bypassing the store, and
     * the property requires that read to fail. It must also leave the medium writable: its write probe
     * keeps a sibling record through the same backend, in the same place, and the property requires
     * that write to succeed, since a medium that refused it would refuse the mistaken rewrite too. The
     * grant offered during the fault is newer than the held one, so a store that wrote it anyway leaves
     * a different record behind, and the read after the restore reds as well as the rig's own count of
     * writes.
     */
    @Test
    public fun unreadableGrantsAreRefusedNotRewritten(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        when (val fixture = newFixture()) {
            is DeviceKeyStoreFixture.KeepsNothing -> assertForgets(fixture)
            is DeviceKeyStoreFixture.Durable -> {
                val store = fixture.open(clock) { }
                val me = store.deviceKey().id
                val host = DeviceKey.generate()
                val held = grant(host, me, T)
                store.keepGrant(held)
                val control = fixture.open(clock) { }.grants()
                val newer = grant(host, me, T + 1_000)

                val rig = fixture.makeGrantsUnreadable()
                var probeFailure: Throwable? = null
                var writeFailure: Throwable? = null
                var readFailure: Throwable? = null
                var keepFailure: Throwable? = null
                val rewritten: Boolean
                try {
                    probeFailure = thrownBy { rig.probe() }
                    writeFailure = thrownBy { rig.probeWrite() }
                    readFailure = thrownBy { fixture.open(clock) { }.grants() }
                    keepFailure = thrownBy { fixture.open(clock) { }.keepGrant(newer) }
                } finally {
                    rewritten = rig.restore()
                }
                val afterRestore = fixture.open(clock) { }.grants()

                assertAll(
                    { assertEquals(listOf(held), control, "precondition: the grant was kept before the fault") },
                    { assertNotNull(probeFailure, "rig: a read straight off the medium fails while the grants are unreadable") },
                    {
                        assertNull(
                            writeFailure,
                            "rig: the medium still takes a new record while the grants are unreadable, or a mistaken rewrite could not land",
                        )
                    },
                    {
                        assertTrue(
                            readFailure is Exception,
                            "a grants record the medium cannot read throws an Exception, not an empty list; got $readFailure",
                        )
                    },
                    {
                        assertTrue(
                            keepFailure is Exception,
                            "keeping a grant over a record that cannot be read throws an Exception; got $keepFailure",
                        )
                    },
                    { assertFalse(rewritten, "no grant write happens while the record is unreadable") },
                    { assertEquals(listOf(held), afterRestore, "once the medium can read again, the held grant is intact") },
                )
            }
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * The [DeviceKeyStoreFixture.KeepsNothing] arm's promise, asserted wherever a property's subject
     * has no medium to act on: a restart is a new device holding no grants. Never an empty pass — a
     * durable store that declared this arm reds here.
     */
    private suspend fun assertForgets(fixture: DeviceKeyStoreFixture.KeepsNothing) {
        val store = fixture.open(clock) { }
        val before = store.deviceKey().id
        store.keepGrant(grant(DeviceKey.generate(), before, T))
        val restarted = fixture.open(clock) { }
        val after = restarted.deviceKey().id
        val grants = restarted.grants()
        assertAll(
            { assertNotSame(store, restarted, "precondition: a restart is a new store") },
            { assertNotEquals(before, after, "a store that keeps nothing is a new device after a restart") },
            { assertEquals(emptyList<Grant>(), grants, "holding no grants") },
        )
    }

    /**
     * Keep a key, damage it with [damage], and assert a reopen replaces it: no throw, one new key made,
     * a different name that signs, and the replacement kept. Returns the replacement's name.
     *
     * Opens with a control reopen first: if the key did not survive an undamaged reopen, "a new key
     * after damage" would prove nothing about the damage.
     */
    private suspend fun assertReplacedAfter(
        fixture: DeviceKeyStoreFixture.Durable,
        what: String,
        damage: suspend () -> Unit,
    ): DidKey {
        val original = fixture.open(clock) { }.deviceKey().id
        val control = fixture.open(clock) { }.deviceKey().id

        damage()
        val gate = KeyGate()
        val reopened = fixture.open(clock, gate::pass)
        val replacement = reopened.deviceKey()
        val verifies = replacement.id.verify(MESSAGE, replacement.sign(MESSAGE))
        val kept = fixture.open(clock) { }.deviceKey().id

        assertAll(
            { assertEquals(original, control, "precondition: an undamaged reopen keeps the key") },
            { assertEquals(1, gate.made, "a key $what is replaced by one new key") },
            { assertNotEquals(original, replacement.id, "the device starts afresh under a new name") },
            { assertTrue(verifies, "and the new key signs under it") },
            { assertEquals(replacement.id, kept, "the replacement is the key kept from then on") },
        )
        return replacement.id
    }

    /** What [block] threw, or `null` if it returned. Cancellation of this test is never a verdict. */
    private suspend fun failureOf(block: suspend () -> Unit): Exception? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        e
    }

    /**
     * What [block] threw — any [Throwable], so a failure that is not an [Exception] is seen and named
     * rather than escaping the property — or `null` if it returned. Cancellation of this test is never
     * a verdict.
     */
    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        e
    }

    /**
     * Keeps two grants naming [subject] in [store] — one from each of two issuers, in two scopes — and
     * returns them, so a forget that erased only one issuer's or one scope's grants is seen.
     */
    private suspend fun keepTwoGrants(store: DeviceKeyStore, subject: DidKey): Set<Grant> {
        val held = setOf(
            grant(DeviceKey.generate(), subject, T, GrantScope.Room("A")),
            grant(DeviceKey.generate(), subject, T + 1_000, GrantScope.AnyRoomOfIssuer),
        )
        held.forEach { store.keepGrant(it) }
        return held
    }

    private suspend fun grant(
        issuer: DeviceKey,
        subject: DidKey,
        issuedAt: Long,
        scope: GrantScope = GrantScope.AnyRoomOfIssuer,
    ): Grant = Grant.issue(issuer, subject, scope, issuedAt, issuedAt + HOUR)

    /** [signer]'s pass in the name of [authority], letting [subject] back into [scope]. */
    private suspend fun grant(
        signer: DeviceKey,
        authority: GrantAuthority,
        subject: GrantSubject,
        issuedAt: Long,
        scope: GrantScope = GrantScope.AnyRoomOfIssuer,
    ): Grant = Grant.issue(signer, authority, subject, scope, issuedAt, issuedAt + HOUR)

    /**
     * Counts the keys a store makes, through the `beforeKeyIsMade` hook every store calls each time it
     * is about to make one, and runs [during] inside it.
     */
    private class KeyGate(private val during: suspend () -> Unit = {}) {
        var made: Int = 0
            private set

        suspend fun pass() {
            made++
            during()
        }
    }

    /** A clock a property sets by hand, in epoch milliseconds. */
    private class SuiteClock(var at: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(at)
    }

    private companion object {
        const val CALLERS = 50
        const val T = 1_700_000_000_000L
        const val HOUR = 3_600_000L
        val MESSAGE = "signed by the stored key".encodeToByteArray()

        // A store keeps passes by the names in them and never asks whether a persona exists, so a
        // well-formed name is all a property needs.
        val PERSONA_A: PersonaId = checkNotNull(PersonaId.parse("persona:z29d2S7vB453rNYFdR5Ycwt7y9haRT5fwVwL9zTmBhfV2"))
        val PERSONA_B: PersonaId = checkNotNull(PersonaId.parse("persona:z3JF3sEqM796hk5WFqA6EtmEwJQ9quALszsfJyvXNQKy3"))
        val PERSONA_C: PersonaId = checkNotNull(PersonaId.parse("persona:z4Ss5JMkXAD9Z7cktFEdrqeMuT6jGMF1pVozTyPHZ6zT4"))

        /** A handle no store in the suite makes: what a forget keeping it must ignore. */
        val ABSENT_HANDLE: PersonaKeyHandle = PersonaKeyHandle("f".repeat(32))
    }
}

/**
 * How a [DeviceKeyStoreConformanceSuite] reaches the store under test, and what its medium can suffer.
 *
 * Every arm opens a store through `open(clock, beforeKeyIsMade)`. The store must call `beforeKeyIsMade`
 * each time it is about to make a key — the first one, and every replacement — and at no other time. It
 * is how the suite counts the keys a store makes and forces concurrent first calls to overlap, so a
 * store takes it through an internal constructor or factory, and its public entry points pass a no-op.
 *
 * The store must read the time from `clock` and from nothing else: it is the clock a kept pass's
 * [us.tractat.kuilt.identity.Grant.notAfter] is judged by when the store drops the passes that have run
 * out. The suite holds it at a fixed instant, and moves it only in the property that checks the drop,
 * so no other property depends on what the wall clock reads.
 *
 * ## Why this is two-armed and not nullable
 *
 * [InMemoryDeviceKeyStore][us.tractat.kuilt.identity.InMemoryDeviceKeyStore] has no medium: it cannot
 * survive a restart, and so cannot suffer a corrupt key, a mismatched pair, a cleared item or a crash
 * between writes. That is correct rather than a gap, and its own KDoc says so. Nullable damage hooks
 * would express it, and would let a durable store whose damage handling was broken opt out the same
 * way, so the suite would report nothing. A sealed pair makes the medium a decision the subclass
 * states once, and makes each arm checkable: [Durable] must keep its key across a restart and survive
 * every damage hook, while [KeepsNothing] must **forget** across a restart, so a durable store that
 * declared it fails just as loudly. Every damage hook on [Durable] is non-nullable for the same reason.
 *
 * ## What the arms cannot detect
 *
 * [KeepsNothing] proves only that a restart is a new device. It proves nothing about keeping a key,
 * because there is nothing to keep. [Durable] cannot tell a genuine reopen from a thin wrapper that
 * delegates every call to the original store, though it does assert the reopened store and key are
 * new objects that made no key; and it cannot tell stable storage from a page cache.
 */
public sealed interface DeviceKeyStoreFixture {
    /** Opens a store over this fixture's medium, reading the time from [clock]; see [DeviceKeyStoreFixture]. */
    public suspend fun open(clock: Clock, beforeKeyIsMade: suspend () -> Unit): DeviceKeyStore

    /**
     * A store with no medium. Each [open] is a new process: a new device, holding no grants.
     *
     * @param start opens a new store, passing it `beforeKeyIsMade` and the clock it reads.
     */
    public class KeepsNothing(
        private val start: suspend (clock: Clock, beforeKeyIsMade: suspend () -> Unit) -> DeviceKeyStore,
    ) : DeviceKeyStoreFixture {
        override suspend fun open(clock: Clock, beforeKeyIsMade: suspend () -> Unit): DeviceKeyStore = start(clock, beforeKeyIsMade)
    }

    /**
     * A store over a medium that outlives the process. Each [open] is a restart: a new store over the
     * same medium, sharing no memory with the stores opened before it.
     *
     * Each damage hook leaves the medium as that failure would, with no store open.
     *
     * @param reopen opens a new store over this fixture's medium, passing it `beforeKeyIsMade` and the
     *   clock it reads.
     * @param corruptKey makes the stored key unreadable: truncated, or bytes that are not a key at all.
     * @param plantMismatchedKey stores a key that decodes, but whose private half does not sign for the
     *   name it carries, and returns that name. A store that cannot represent such a pair at all (a key
     *   the platform holds as one object) still owes this property: it needs a two-armed fixture here,
     *   reasoned in its own KDoc, never a stub that plants nothing.
     * @param clearKey removes the stored key, leaving the grants.
     * @param interruptKeyWrite leaves what a crash part-way through writing a new key would leave, over
     *   whatever key is held now, and says whether the medium can leave anything; see
     *   [KeyWriteInterruption].
     * @param corruptGrants makes the stored grants unreadable, leaving the key.
     * @param makeKeyUnreadable puts the held key out of the store's reach without damaging it — a
     *   permission it lacks, a file system loop, a Keychain locked before first unlock — and says how
     *   to put it back; see [UnreadableKey].
     * @param makeGrantsUnreadable puts the stored grants record out of the store's reach without
     *   damaging it — a file the process may not open, as an iPhone's grants file is after a restart
     *   until the first unlock — while the medium still takes a new record, and says how to probe and
     *   undo it; see [UnreadableGrants].
     */
    public class Durable(
        private val reopen: suspend (clock: Clock, beforeKeyIsMade: suspend () -> Unit) -> DeviceKeyStore,
        public val corruptKey: suspend () -> Unit,
        public val plantMismatchedKey: suspend () -> DidKey,
        public val clearKey: suspend () -> Unit,
        public val interruptKeyWrite: suspend () -> KeyWriteInterruption,
        public val corruptGrants: suspend () -> Unit,
        public val makeKeyUnreadable: suspend () -> UnreadableKey,
        public val makeGrantsUnreadable: suspend () -> UnreadableGrants,
    ) : DeviceKeyStoreFixture {
        override suspend fun open(clock: Clock, beforeKeyIsMade: suspend () -> Unit): DeviceKeyStore = reopen(clock, beforeKeyIsMade)
    }

    /**
     * What [Durable.makeKeyUnreadable] did: put the key out of reach, or say why this medium never can.
     *
     * Two-armed for the reason the fixture is: a nullable hook would let a store whose refusal is
     * broken opt out, and that is the store this property exists to catch — a Keychain store that read
     * `errSecInteractionNotAllowed` as "no key" would mint a new identity on every launch before the
     * first unlock, and pass every other property here.
     */
    public sealed interface UnreadableKey {
        /** The key is out of reach until [restore] runs, which must bring back the very same key. */
        public class Rigged(public val restore: suspend () -> Unit) : UnreadableKey

        /**
         * This medium has no state in which a key it holds cannot be read, and [reason] says why.
         *
         * Choosing this arm proves nothing: the property then checks only that the key is still there.
         * It cannot detect a store that would replace an unreadable key, so the reason has to be an
         * argument about the medium, not about the test.
         */
        public class CannotOccur(public val reason: String) : UnreadableKey {
            init {
                require(reason.isNotBlank()) { "CannotOccur needs a reason: why this medium can always read its key" }
            }
        }
    }

    /**
     * What [Durable.makeGrantsUnreadable] did: the grants record is out of reach until [restore] runs.
     *
     * **One arm, and non-nullable.** Unlike [UnreadableKey] there is no `CannotOccur`: a store that
     * keeps its grants across a restart keeps them in a medium, and every medium can fail a read — a
     * permission, a protection class, a closing connection. The store with nothing to fault is the one
     * that keeps nothing, which is the fixture's [KeepsNothing] arm, and the property checks that it
     * forgets. A nullable hook, or a `CannotOccur` arm here, would let the store this property exists
     * to catch — one that reads a failed read as "no grants" — opt out by declaring it.
     *
     * The rig leaves the medium able to take a **new** record, because that is the case that loses
     * data: a medium that refused every write as well would refuse the mistaken rewrite on the store's
     * behalf, and the property would pass a store that tried it. [probeWrite] is how the property
     * checks it: a rig that faulted the whole directory instead of the one record would fail it.
     *
     * ## What it cannot detect
     *
     * Only the fault the rig produces: a store that refuses a permission failure correctly and reads
     * an I/O error as "no grants" passes. And [restore]'s answer is the fixture's own witness, so a
     * fixture that always answered `false` would blind the write check. The read after the restore
     * still catches a write that changed the record, but not one that rewrote the same grants.
     *
     * @param probe reads the grants record straight off the medium, bypassing the store; while the
     *   record is unreadable it must throw. The property requires that it does, so a rig that broke
     *   nothing reds rather than passes.
     * @param probeWrite writes a sibling record — never the grants record — straight to the medium
     *   through the same backend, in the same place, while the grants record is unreadable; it must
     *   return. The property requires that it does, so a rig that faulted the whole medium reds rather
     *   than leaves the rewrite check with nothing to catch.
     * @param restore puts the record back within reach, and answers whether anything wrote, replaced
     *   or removed the record while it was unreadable. The suite calls it exactly once, in a `finally`.
     */
    public class UnreadableGrants(
        public val probe: suspend () -> Unit,
        public val probeWrite: suspend () -> Unit,
        public val restore: suspend () -> Boolean,
    )

    /**
     * What [Durable.interruptKeyWrite] left behind: residue a crash would leave, or a statement that
     * this medium writes a key in one step and leaves none.
     *
     * Two-armed because a no-op hook passed the old property, and a store whose medium writes
     * atomically (a Keychain item, an IndexedDB transaction) would write exactly that no-op. Now the
     * no-op has to be named.
     */
    public sealed interface KeyWriteInterruption {
        /**
         * The hook planted what a crash mid-write leaves, and [residue] reads it back: its bytes while
         * it is there, `null` once it is gone. The property checks the residue existed before the
         * reopen, and is gone or overwritten after the next key write.
         */
        public class LeftResidue(public val residue: suspend () -> ByteArray?) : KeyWriteInterruption

        /**
         * The medium writes a key in one step, so a crash leaves the old key or the new one and nothing
         * between, and [reason] says why. This arm cannot detect a store that reads leftovers as a key,
         * because it plants none.
         */
        public class AtomicMedium(public val reason: String) : KeyWriteInterruption {
            init {
                require(reason.isNotBlank()) { "AtomicMedium needs a reason: why a crash can leave no residue" }
            }
        }
    }
}
