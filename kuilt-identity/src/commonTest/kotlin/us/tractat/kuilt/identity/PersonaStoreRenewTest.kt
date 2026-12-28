package us.tractat.kuilt.identity

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Approve once, then automatic (personas spec § *Approval and auto mode*, #4263): a request asking no
 * more than its agent was last given is signed without the hook, and every other one asks it.
 *
 * Real P-256 throughout. Every arm that must ask uses a hook that says **no**, so a signature there can
 * only be a silent one; every arm that must be silent uses the same hook, so nothing but a silent
 * renewal can sign it. Each fixture starts from one delegation the person approved, and the control
 * that it renews silently as it stands is [anAgentAskingNoMoreThanItWasGivenIsNotPutToThePersonAgain].
 */
class PersonaStoreRenewTest {
    private val clock = SetClock(NOW)

    private inner class Fixture(
        val durable: InMemoryDurableStore,
        val keys: InMemoryDeviceKeyStore,
        val store: PersonaStore,
        val person: PersonaId,
        val key: HookedKey,
        val agent: PersonaId,
        val approved: Delegation,
    ) {
        fun request(
            period: Long = HOUR,
            scopes: Set<DelegatedScope> = setOf(READ, WRITE),
            agent: PersonaId = this.agent,
            notAfter: Long = clock.millis + period,
        ) = DelegationRequest(person, agent, scopes, notAfter, Origin)

        /** [request] put to [on] with a hook that says no: what it answered, and how often the hook was asked. */
        suspend fun renew(request: DelegationRequest = request(), on: PersonaStore = store): Renewal {
            var asked = 0
            val signsBefore = key.signs
            val outcome = on.delegate(key, request, clock) { asked++; null }
            return Renewal(outcome, asked, key.signs - signsBefore)
        }

        suspend fun renewUntilRevoked(request: DelegationRequest): Renewal {
            var asked = 0
            val signsBefore = key.signs
            val outcome = store.delegateUntilRevoked(key, request, clock) { asked++; null }
            return Renewal(outcome, asked, key.signs - signsBefore)
        }

        suspend fun reopen(): PersonaStore = PersonaStore.open(durable, keys)

        /** The store as it opens when its bytes hold [delegations] for the person instead of its own. */
        suspend fun reopenHolding(vararg delegations: Delegation): PersonaStore {
            val bytes = assertNotNull(durable.read(PersonaStore.DEFAULT_STORE_KEY))
            val stored = assertNotNull(PersonaStoreLayout.decode(bytes))
            val records = stored.records.map { it.holding(delegations.toList()) }
            val other = InMemoryDurableStore()
            other.write(PersonaStore.DEFAULT_STORE_KEY, PersonaStoreLayout.encode(records, stored.tombstones, pending = stored.pending))
            return PersonaStore.open(other, keys).also {
                assertEquals(delegations.toList(), it.delegations(person), "rig: the store holds what was planted")
            }
        }

        private fun PersonaStoreLayout.Record.holding(delegations: List<Delegation>) = PersonaStoreLayout.Record(
            localDeviceId, current, generation, former, judged, held, forgetting, recovery, delegations, agentCutoffs,
        )
    }

    private class Renewal(val outcome: DelegationOutcome, val asked: Int, val signs: Int) {
        val delegation: Delegation? get() = (outcome as? DelegationOutcome.Delegated)?.delegation
    }

    /** A person whose hook said yes once, to [agent] for [scopes] over [period]. */
    private suspend fun fixture(
        seed: Int = 1,
        period: Long = HOUR,
        scopes: Set<DelegatedScope> = setOf(READ, WRITE),
        untilRevoked: Boolean = false,
    ): Fixture {
        clock.millis = NOW
        val durable = InMemoryDurableStore()
        val keys = InMemoryDeviceKeyStore()
        val store = PersonaStore.open(durable, keys)
        val person = store.mint(Random(seed))
        val key = HookedKey(person.key)
        val agent = agentElsewhere(seed + 100)
        val notAfter = if (untilRevoked) Grant.NO_EXPIRY else NOW + period
        val request = DelegationRequest(person.id, agent, scopes, notAfter, Origin)
        val yes = DelegationApprover { DelegationAnswer(it.scopes, it.notAfter) }
        val outcome = if (untilRevoked) store.delegateUntilRevoked(key, request, clock, yes) else store.delegate(key, request, clock, yes)
        val approved = assertIs<DelegationOutcome.Delegated>(outcome, "rig: the person approved once").delegation
        return Fixture(durable, keys, store, person.id, key, agent, approved)
    }

    private suspend fun agentElsewhere(seed: Int): PersonaId = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore()).mint(Random(seed)).id

    private fun silent(name: String, renewal: Renewal): List<() -> Unit> = listOf(
        { assertTrue(assertIs<DelegationOutcome.Delegated>(renewal.outcome, "$name: ${renewal.outcome}").renewed, "$name: and says so") },
        { assertEquals(0, renewal.asked, "$name: the hook was not asked") },
    )

    private fun asked(name: String, renewal: Renewal): List<() -> Unit> = listOf(
        { assertEquals(DelegationOutcome.Declined, renewal.outcome, name) },
        { assertEquals(1, renewal.asked, "$name: the hook was asked") },
        { assertEquals(0, renewal.signs, "$name: nothing was signed") },
    )

    @Test
    fun anAgentAskingNoMoreThanItWasGivenIsNotPutToThePersonAgain(): TestResult = runTest {
        val f = fixture()
        clock.millis += 30 * MINUTE
        val renewal = f.renew()
        val signed = renewal.delegation?.isSignedByIssuer() == true
        val reopened = f.reopen()
        val kept = reopened.delegations(f.person)
        clock.millis += 30 * MINUTE
        val afterRestart = f.renew(on = reopened)
        assertAll(
            *silent("a renewal", renewal).toTypedArray(),
            { assertEquals(1, renewal.signs) },
            { assertTrue(signed, "signed by the person's key") },
            { assertEquals(GrantAuthority.Persona(f.person, f.key.id), renewal.delegation?.issuer) },
            { assertEquals(GrantSubject.Persona(f.agent), renewal.delegation?.subject) },
            { assertEquals(setOf(READ, WRITE), renewal.delegation?.scopes) },
            { assertEquals(NOW + 30 * MINUTE, renewal.delegation?.issuedAt, "dated now, not when the person said yes") },
            { assertEquals(NOW + 90 * MINUTE, renewal.delegation?.notAfter) },
            { assertEquals(listOf(f.approved, renewal.delegation), kept, "and kept, across a reopen") },
            *silent("a renewal after a restart", afterRestart).toTypedArray(),
        )
    }

    /** One scope more, one millisecond longer, no expiry, or another agent: each asks. */
    @Test
    fun askingForAnythingMoreAsksThePerson(): TestResult = runTest {
        val scope = fixture().let { it.renew(it.request(scopes = setOf(READ, WRITE, ADMIN))) }
        val swapped = fixture().let { it.renew(it.request(scopes = setOf(READ, ADMIN))) }
        val longer = fixture().let { it.renew(it.request(period = HOUR + 1)) }
        val forGood = fixture().let { it.renewUntilRevoked(it.request(notAfter = Grant.NO_EXPIRY)) }
        val stranger = fixture().let { it.renew(it.request(agent = agentElsewhere(77))) }
        val atTheEdge = fixture().let { it.renew(it.request(period = HOUR)) }
        assertAll(
            *asked("a scope more", scope).toTypedArray(),
            *asked("one scope for another", swapped).toTypedArray(),
            *asked("a millisecond longer", longer).toTypedArray(),
            *asked("no expiry", forGood).toTypedArray(),
            *asked("another agent", stranger).toTypedArray(),
            *silent("control: exactly what it had", atTheEdge).toTypedArray(),
        )
    }

    /** "No more than it was last given": once renewed for less, less is what it was last given. */
    @Test
    fun aNarrowerRenewalIsSilentAndNarrowsWhatComesAfter(): TestResult = runTest {
        val f = fixture()
        clock.millis += MINUTE
        val narrower = f.renew(f.request(period = 10 * MINUTE, scopes = setOf(READ)))
        clock.millis += MINUTE
        val scopesBack = f.renew(f.request(period = 10 * MINUTE))
        val periodBack = f.renew(f.request(scopes = setOf(READ)))
        assertAll(
            *silent("narrower", narrower).toTypedArray(),
            { assertEquals(setOf(READ), narrower.delegation?.scopes) },
            *asked("the scopes it had before that", scopesBack).toTypedArray(),
            *asked("the period it had before that", periodBack).toTypedArray(),
        )
    }

    /** The person may grant less than was asked for: that grant, not the request, is what renews. */
    @Test
    fun whatThePersonGrantedIsTheMeasureNotWhatWasAsked(): TestResult = runTest {
        val f = fixture()
        val other = agentElsewhere(78)
        val granted = f.store.delegate(f.key, f.request(agent = other), clock) { DelegationAnswer(setOf(READ), clock.millis + 10 * MINUTE) }
        assertIs<DelegationOutcome.Delegated>(granted, "rig: granted less than asked")
        val same = f.renew(f.request(agent = other))
        val asGranted = f.renew(f.request(agent = other, period = 10 * MINUTE, scopes = setOf(READ)))
        assertAll(
            *asked("the first request again", same).toTypedArray(),
            *silent("control: what was granted", asGranted).toTypedArray(),
        )
    }

    /** What the store reads back is judged before it stands for the person's yes: its signature, and its signer. */
    @Test
    fun aStoredDelegationIsCheckedBeforeItStandsForThePersonsYes(): TestResult = runTest {
        val f = fixture()
        val stranger = DeviceKey.generate()
        val wide = setOf(READ, WRITE, ADMIN)
        val subject = GrantSubject.Persona(f.agent)
        val good = Delegation.issue(f.key.inner, GrantAuthority.Persona(f.person, f.key.id), subject, wide, NOW, NOW + HOUR)
        val damaged = assertNotNull(Delegation.decode(good.wire.also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }))
        val byStranger = Delegation.issue(stranger, GrantAuthority.Persona(f.person, stranger.id), subject, wide, NOW, NOW + HOUR)
        val strangerSigned = byStranger.isSignedByIssuer()
        val request = f.request(scopes = wide)
        val badSignature = f.renew(request, on = f.reopenHolding(damaged))
        val badSigner = f.renew(request, on = f.reopenHolding(byStranger))
        val control = f.renew(request, on = f.reopenHolding(good))
        assertAll(
            { assertTrue(strangerSigned, "rig: the stranger's signature is good, so only its standing refuses it") },
            *asked("a signature that does not verify", badSignature).toTypedArray(),
            *asked("a signer that does not speak for the person", badSigner).toTypedArray(),
            *silent("control: the person's own", control).toTypedArray(),
        )
    }

    /** The key that signed is revoked, and another of the person's keys is asked to renew. */
    @Test
    fun aDelegationARevokedKeySignedIsNotRenewed(): TestResult = runTest {
        suspend fun arm(revoked: Boolean): Renewal {
            val f = fixture()
            val phone = DeviceKey.generate()
            val endorsed = f.store.endorse(f.person, f.key.inner, phone.id, PersonaSealingKey(DeviceKey.generate().id.compressedPoint()), DeviceRank.Ordinary)
            assertIs<PersonaWrite.Written<*>>(endorsed, "rig: the phone is endorsed")
            val byPhone = Delegation.issue(phone, GrantAuthority.Persona(f.person, phone.id), GrantSubject.Persona(f.agent), setOf(READ), NOW, NOW + HOUR)
            if (revoked) assertIs<RevocationOutcome.Revoked>(f.store.revoke(f.person, f.key.inner, phone.id), "rig: the phone is revoked")
            return f.renew(f.request(scopes = setOf(READ)), on = f.reopenHolding(byPhone))
        }
        assertAll(
            *asked("its signer revoked", arm(revoked = true)).toTypedArray(),
            *silent("control: its signer valid", arm(revoked = false)).toTypedArray(),
        )
    }

    @Test
    fun aRevokedAgentIsPutToThePersonAgain(): TestResult = runTest {
        val f = fixture()
        val cutoff = f.store.revokeAgent(f.person, f.agent, clock)
        clock.millis = cutoff
        val revoked = f.renew()
        val approvedAgain = f.store.delegate(f.key, f.request(), clock) { DelegationAnswer(it.scopes, it.notAfter) }
        clock.millis += MINUTE
        val renewed = f.renew()
        assertAll(
            *asked("after the revocation", revoked).toTypedArray(),
            { assertEquals(false, assertIs<DelegationOutcome.Delegated>(approvedAgain, "rig: the person says yes again").renewed) },
            *silent("control: that yes renews", renewed).toTypedArray(),
        )
    }

    /**
     * The revocation lands after the renewal is signed and before it is kept. Its clock is behind the
     * renewal's, so its cutoff voids what the person approved and not the renewal: the renewal's own date
     * cannot refuse it, only the approval no longer standing. The control interrupts with nothing.
     */
    @Test
    fun aRevocationRacingARenewalStopsIt(): TestResult = runTest {
        suspend fun arm(revoke: Boolean): Triple<Fixture, Renewal, Int> {
            val f = fixture()
            clock.millis += 30 * MINUTE
            var fired = 0
            f.key.afterSign = {
                f.key.afterSign = {}
                fired++
                if (revoke) {
                    val cutoff = f.store.revokeAgent(f.person, f.agent, SetClock(NOW))
                    assertEquals(NOW + 1, cutoff, "rig: past what the person approved, before the renewal")
                }
            }
            return Triple(f, f.renew(), fired)
        }
        val (f, raced, fired) = arm(revoke = true)
        val (control, renewed, controlFired) = arm(revoke = false)
        assertAll(
            { assertEquals(1 to 1, fired to controlFired, "rig: the window was entered once") },
            { assertEquals(DelegationOutcome.Declined, raced.outcome, "the person was asked, and said no") },
            { assertEquals(1, raced.asked) },
            { assertEquals(listOf(f.approved), f.store.delegations(f.person), "the signed renewal is dropped") },
            *silent("control", renewed).toTypedArray(),
            { assertEquals(2, control.store.delegations(control.person).size, "control: kept") },
        )
    }

    /** Two requests at once: the second is judged against what the first left, and neither asks. */
    @Test
    fun twoRenewalsAtOnceAreEachMeasuredAgainstTheLastOneKept(): TestResult = runTest {
        suspend fun arm(first: Set<DelegatedScope>): Pair<Renewal, Renewal> {
            val f = fixture()
            clock.millis += MINUTE
            lateinit var inner: Renewal
            f.key.afterSign = {
                f.key.afterSign = {}
                inner = f.renew(f.request(scopes = first))
            }
            val outer = f.renew()
            return inner to outer
        }
        val (sameInner, sameOuter) = arm(setOf(READ, WRITE))
        val (narrowInner, wideOuter) = arm(setOf(READ))
        assertAll(
            *silent("the first", sameInner).toTypedArray(),
            *silent("the second", sameOuter).toTypedArray(),
            *silent("a narrower first", narrowInner).toTypedArray(),
            { assertEquals(DelegationOutcome.Declined, wideOuter.outcome, "is what the second is measured against") },
            { assertEquals(1, wideOuter.asked) },
        )
    }

    /** An approval stands until the store may drop it: its expiry and the skew allowance. */
    @Test
    fun anApprovalThatHasRunOutIsNotRenewed(): TestResult = runTest {
        val gone = NOW + HOUR + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        val before = fixture().let { clock.millis = gone - 1; it.renew() }
        val at = fixture().let { clock.millis = gone; it.renew() }
        assertAll(
            *silent("a millisecond before", before).toTypedArray(),
            *asked("run out", at).toTypedArray(),
        )
    }

    /** A clock set back past the allowance: the approval is dated in the future, as no verifier would take it. */
    @Test
    fun anApprovalDatedAheadOfTheClockIsNotRenewed(): TestResult = runTest {
        val edge = NOW - GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        val ahead = fixture().let { clock.millis = edge - 1; it.renew() }
        val within = fixture().let { clock.millis = edge; it.renew() }
        assertAll(
            *asked("dated past the allowance", ahead).toTypedArray(),
            *silent("control: within it", within).toTypedArray(),
        )
    }

    /** The store holding the agent holds no person, so it renews nothing; and a store holding both asks. */
    @Test
    fun aStoreThatHoldsTheAgentsKeyRenewsNothing(): TestResult = runTest {
        val f = fixture()
        val agents = PersonaStore.open(InMemoryDurableStore(), InMemoryDeviceKeyStore())
        val held = agents.mint(Random(101))
        val toHeld = f.store.delegate(f.key, f.request(agent = held.id), clock) { DelegationAnswer(it.scopes, it.notAfter) }
        assertIs<DelegationOutcome.Delegated>(toHeld, "rig: the person approved the agent the other store holds")
        val elsewhere = assertFailsWith<IllegalArgumentException> { agents.delegate(held.key, f.request(agent = held.id), clock) { null } }
        clock.millis += MINUTE
        val fromThePerson = f.renew(f.request(agent = held.id))

        val both = PersonaStore.open(f.durable, f.keys)
        val mixed = both.mint(Random(5))
        val approved = both.delegate(f.key, f.request(agent = mixed.id), clock) { DelegationAnswer(it.scopes, it.notAfter) }
        assertIs<DelegationOutcome.Delegated>(approved, "rig: the person approved the agent beside it")
        clock.millis += MINUTE
        val inOneStore = f.renew(f.request(agent = mixed.id), on = both)
        val control = f.renew(on = both)
        assertAll(
            { assertTrue(elsewhere.message.orEmpty().contains("does not hold"), "${elsewhere.message}") },
            *silent("control: the person's own store", fromThePerson).toTypedArray(),
            *asked("the agent's key beside the person's", inOneStore).toTypedArray(),
            *silent("control: an agent held elsewhere", control).toTypedArray(),
        )
    }

    /** Asked for the very terms it last gave, the store hands those back: a no-expiry agent adds nothing by asking. */
    @Test
    fun theSameTermsAgainAreHandedBackUnsigned(): TestResult = runTest {
        val f = fixture(untilRevoked = true)
        clock.millis += HOUR
        val again = f.renewUntilRevoked(f.request(notAfter = Grant.NO_EXPIRY))
        val kept = f.store.delegations(f.person)
        f.store.revokeAgent(f.person, f.agent, clock)
        clock.millis += 1
        val revoked = f.renewUntilRevoked(f.request(notAfter = Grant.NO_EXPIRY))
        assertAll(
            *silent("the same again", again).toTypedArray(),
            { assertEquals(f.approved, again.delegation) },
            { assertEquals(0, again.signs) },
            { assertEquals(listOf(f.approved), kept) },
            *asked("once revoked", revoked).toTypedArray(),
        )
    }

    @Test
    fun aWriteDropsOnlyWhatHasRunOutPastTheAllowance(): TestResult = runTest {
        val f = fixture()
        val gone = f.approved.notAfter + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        clock.millis = gone - 1
        val last = assertNotNull(f.renew().delegation, "rig: renewed a millisecond before")
        val justBefore = f.store.delegations(f.person)
        clock.millis = gone
        val next = assertNotNull(f.renew().delegation, "rig: renewed as the first ran out")
        val after = f.store.delegations(f.person)
        val reopened = f.reopen().delegations(f.person)
        assertAll(
            { assertEquals(listOf(f.approved, last), justBefore, "a verifier whose clock runs behind may still honour it") },
            { assertEquals(listOf(last, next), after) },
            { assertEquals(listOf(last, next), reopened, "on disk too") },
        )
    }

    /**
     * A cutoff goes with the last delegation it voids, or the published list would hold it for ever: it
     * keeps one for an agent the store shows no delegation to. One that still voids something stays.
     */
    @Test
    fun aCutoffIsDroppedWithTheLastDelegationItVoids(): TestResult = runTest {
        val f = fixture()
        val forGood = agentElsewhere(79)
        val never = agentElsewhere(80)
        val other = agentElsewhere(81)
        f.store.delegateUntilRevoked(f.key, f.request(agent = forGood, notAfter = Grant.NO_EXPIRY), clock) { DelegationAnswer(it.scopes, it.notAfter) }
        for (agent in listOf(f.agent, forGood, never)) f.store.revokeAgent(f.person, agent, clock)
        suspend fun writeAt(millis: Long): Set<PersonaId> {
            clock.millis = millis
            assertIs<DelegationOutcome.Delegated>(f.store.delegate(f.key, f.request(agent = other), clock) { DelegationAnswer(it.scopes, it.notAfter) })
            return f.store.agentCutoffs(f.person).keys
        }
        val gone = f.approved.notAfter + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        val justBefore = writeAt(gone - 1)
        val after = writeAt(gone)
        val published = f.store.publishRevocations(f.person, f.key, clock).cutoffs.keys
        assertAll(
            { assertEquals(setOf(f.agent, forGood, never), justBefore) },
            { assertEquals(setOf(forGood, never), after) },
            { assertEquals(setOf(forGood, never), published) },
        )
    }

    /** However often an agent asks, the person's yes adds a bounded number of entries. */
    @Test
    fun silentRenewalsAreBoundedPerAgent(): TestResult = runTest {
        val f = fixture()
        val before = List(PersonaStore.MAX_LIVE_RENEWALS - 1) { clock.millis += 1; f.renew() }
        val kept = f.store.delegations(f.person).size
        clock.millis += 1
        val past = f.renew()
        val sameAgain = f.renew(f.request(notAfter = f.store.delegations(f.person).last().notAfter))
        clock.millis = f.approved.notAfter + GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS
        val onceOneRanOut = f.renew()
        assertAll(
            { assertEquals(0, before.sumOf { it.asked }, "none up to the bound asks") },
            { assertEquals(PersonaStore.MAX_LIVE_RENEWALS, kept) },
            *asked("past it", past).toTypedArray(),
            *silent("the last one's own terms add nothing", sameAgain).toTypedArray(),
            { assertEquals(0, sameAgain.signs) },
            *silent("once one has run out", onceOneRanOut).toTypedArray(),
        )
    }

    private class SetClock(var millis: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(millis)
    }

    private object Origin : RequestOrigin {
        override val description: String = "a test"
    }

    /** The person's key, counting its signatures. [afterSign] runs in the window before the store keeps one. */
    private class HookedKey(val inner: PersonaDeviceKey) : PersonaDeviceKey by inner {
        var signs = 0
        var afterSign: suspend () -> Unit = {}

        override suspend fun sign(message: ByteArray): ByteArray {
            signs++
            return inner.sign(message).also { afterSign() }
        }
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        val READ = DelegatedScope("board:read")
        val WRITE = DelegatedScope("board:write")
        val ADMIN = DelegatedScope("board:admin")
    }
}
