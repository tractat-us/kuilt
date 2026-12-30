@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
    SessionInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionProof
import us.tractat.kuilt.identity.DelegatedScope
import us.tractat.kuilt.identity.Delegation
import us.tractat.kuilt.identity.DelegationAnswer
import us.tractat.kuilt.identity.DelegationOutcome
import us.tractat.kuilt.identity.DelegationRequest
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantBasis
import us.tractat.kuilt.identity.HearOutcome
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RequestOrigin
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.StoredPersona
import us.tractat.kuilt.identity.proofFor
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionDecision
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.GrantTerms
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.PolicyVerdict
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.session.admit.Seat
import us.tractat.kuilt.session.admit.SeatClaim
import us.tractat.kuilt.session.admit.SeatLiveness
import us.tractat.kuilt.session.admit.SeatStep
import us.tractat.kuilt.session.admit.Vetting
import us.tractat.kuilt.session.admit.decideClaim
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * What a real host decides for one agent that comes back, over the whole space of the seat model
 * (#4465): two peer ids, each holding no seat, a connected one or a partitioned one; three things a
 * seat can have been vetted on (the agent as itself, Ada's agent, Bob's agent); and what the agent
 * shows now, with or without a pass, to a policy that says yes or no.
 *
 * The tables were recorded from the host as it was before the decision was gathered into one function,
 * so a cell that moves is a change of behaviour, not a detail of the refactor.
 *
 * **Reading a row.** `aI | …` is the seat under the claimed id, then the one under the other: `I`, `A`
 * or `B` for whom it was vetted for (itself, Ada, Bob), upper case connected and lower case
 * partitioned, `-` for none. A cell is what each settle pass decided, in order, then `>` and the two
 * seats left: `W` ask the window, `V` ask the policy, `P` pin the person, `R` release a seat, `J`
 * judge the delegation again, `S` settle a spent window; and to end, `=` restored, `^` taken over, `+`
 * admitted, `x` refused. `.` is a cell whose rig cannot arise.
 */
class DelegatedSeatTableTest {
    private val own = PeerId("own")
    private val other = PeerId("other")

    @Test
    fun anAgentShowingNoDelegation() = runTest { assertTable(SHOWN_NOTHING, table('I')) }

    @Test
    fun anAgentShowingAdasDelegation() = runTest { assertTable(SHOWN_ADAS, table('A')) }

    @Test
    fun anAgentShowingBobsDelegation() = runTest { assertTable(SHOWN_BOBS, table('B')) }

    @Test
    fun aChangeWhileAnAgentShowingNoDelegationWaits() = runTest { assertTable(CHANGED_NOTHING, changes('I')) }

    @Test
    fun aChangeWhileAnAgentShowingAdasDelegationWaits() = runTest { assertTable(CHANGED_ADAS, changes('A')) }

    /** A pass given for anyone but whom the agent shows now counts for nothing: the same as no pass, everywhere. */
    @Test
    fun aPassGivenForAnotherCountsForNothing() = runTest { passesForOthersCountForNothing(SEATS.take(4)) }

    /** The other half of the table. */
    @Test
    fun aPassGivenForAnotherCountsForNothingInTheOtherSeats() = runTest { passesForOthersCountForNothing(SEATS.drop(4)) }

    private suspend fun TestScope.passesForOthersCountForNothing(seats: String) {
        val differing = seats.flatMap { mine ->
            SEATS.flatMap { theirs ->
                BASES.flatMap { shown ->
                    val without = exchange(mine, theirs, shown, pass = null, admits = true)
                    BASES.filter { it != shown }.mapNotNull { pass ->
                        val with = exchange(mine, theirs, shown, pass, admits = true)
                        "$mine$theirs shows $shown, pass for $pass: $with, without $without".takeIf { with != without }
                    }
                }
            }
        }
        assertEquals(emptyList(), differing)
    }

    /**
     * An agent holds two good passes, one given to it as itself and one as Ada's. Showing Ada's delegation
     * it comes back unasked on the second, and the first does not stand in its way: neither presented
     * beside it, nor kept by the host as the last one it signed.
     */
    @Test
    fun aPassForAnotherDoesNotHideTheOneThatCounts() = runTest {
        val w = world()
        suspend fun visit(shown: Char, passes: List<Grant> = emptyList()): Grant {
            w.knock(own, shown, passes)
            assertEquals("$shown-", w.seats(), "rig: seated")
            val pass = w.host.passesTo(own).last()
            w.host.sayGoodbye(own)
            // Passes dated apart, so the host's record is of the later one.
            w.host.advanceKeeping(emptySet(), KEY_SEAT_HEARTBEAT.interval)
            return pass
        }
        val adas = visit('A')
        val asItself = visit('I')
        val asked = w.asked
        visit('A', listOf(asItself, adas))
        assertAll(
            { assertEquals(listOf(null, w.people.getValue('A').stored.id), listOf(asItself, adas).map { it.basis?.person }, "rig: one of each") },
            { assertTrue(asItself.issuedAt > adas.issuedAt, "rig: the host's record is of the one given to the agent as itself") },
            { assertEquals(asked, w.asked, "back unasked, on Ada's") },
        )
        w.host.room.leave()
    }

    /**
     * A key seated as its device comes back as a persona, each time as the agent of another person it made
     * up (#4474). It is refused, since a seat is restored only as whom it was admitted as. The policy was
     * never asked about any of those people, so the host holds none of them, and a list one of them then
     * shows is news of nobody. By every way in to the seat: its own id, connected or not, and a new id.
     */
    @Test
    fun aKeyRefusedForItsPersonaPinsNobody() = runTest {
        suspend fun attempts(from: PeerId, partitioned: Boolean): List<() -> Unit> {
            val what = "from ${from.value}, partitioned=$partitioned"
            val w = world(met = false)
            w.host.admit(own, w.agent.stored.key, nonce = 1)
            if (partitioned) w.host.partition(own, alive = emptySet())
            val asked = w.asked
            val seats = w.seats()
            val people = (1..5).map { persona(100 + it, seed = 100 + it) }
            people.forEach { w.knock(from, w.agent, w.delegate(it), it) }
            val refused = w.host.rejectsTo(from).map { it.code }
            val seatsAfter = w.seats()
            val askedAfter = w.asked
            val held = people.map { w.personas.graph(it.stored.id) }
            w.admits = false
            val visitor = PeerId("visitor")
            w.knock(visitor, people.first(), delegation = null, person = null, list = w.listOf(people.first()))
            val checks = listOf(
                { assertEquals(List(people.size) { RejectCode.PersonaUnproven as RejectCode }, refused, "$what: refused each time") },
                { assertEquals(asked, askedAfter, "$what: the policy was not asked") },
                { assertEquals(seats, seatsAfter, "$what: the seat it was vetted for is untouched") },
                { assertEquals(people.map { null }, held, "$what: and the host holds none of them") },
                { assertEquals(1, w.host.rejectsTo(visitor).size, "$what: rig: the made-up person was refused") },
                { assertEquals(null, w.personas.graph(people.first().stored.id), "$what: its own list changes nothing") },
            )
            w.host.room.leave()
            return checks
        }
        val checks = attempts(own, partitioned = false) + attempts(own, partitioned = true) + attempts(other, partitioned = true)
        assertAll(*checks.toTypedArray())
    }

    /**
     * Whatever the key's two seats, its pass and the policy's answer, a person is pinned only once the policy
     * has said yes to this persona as that person's agent: now, for a seat the key holds, or for its pass. The
     * TLA+ model has one persona. This has two, and the device alone.
     */
    @Test
    fun aPersonIsPinnedOnlyForAnAgentThePolicyVetted() = runTest {
        val (agent, sibling, ada, bob) = listOf(42, 44, 41, 43).map { persona(it, seed = it) }
        val personas = listOf(null, agent.stored.id, sibling.stored.id)
        val vettings = listOf(Vetting.AsItself) + listOf(ada, bob).map { Vetting.For(GrantBasis(it.stored.id, setOf(DelegatedScope("board:write")))) }
        val seats = listOf(null) + SeatLiveness.entries.flatMap { liveness ->
            personas.flatMap { persona -> vettings.map { Seat(agent.stored.key.id, liveness, Instant.DISTANT_PAST, persona, it, admittedAtMs = 0) } }
        }
        val answers = listOf(null) + vettings.flatMap { about ->
            listOf(AdmissionDecision.Admit(GrantTerms(1.hours)), AdmissionDecision.Reject(RejectCode.Unspecified)).map { PolicyVerdict(it, about) }
        }
        var pinned = 0
        var refused = 0
        val unvetted = mutableListOf<String>()
        for (mine in seats) for (theirs in seats) for (persona in personas) for (shown in vettings) for (pass in listOf(null) + vettings) for (answer in answers) {
            val held = listOf(own to mine, other to theirs).mapNotNull { (id, seat) -> seat?.let { id to it } }.toMap()
            val ruling = decideClaim(SeatClaim(own, agent.stored.key.id, persona, shown, pass, cutoff = null), held, answer, spent = null)
            if (ruling.step is SeatStep.WrongPersona) refused++
            if (!ruling.pinFirst) continue
            pinned++
            val vetted = held.values.any { it.persona == persona && it.vetting == shown } || pass == shown ||
                (answer?.decision is AdmissionDecision.Admit && answer.about == shown)
            if (!vetted) unvetted += "$mine, $theirs, $persona shows $shown, step ${ruling.step::class.simpleName}"
        }
        assertAll(
            { assertTrue(pinned > 0 && refused > 0, "rig: some are pinned ($pinned), and some refused for their persona ($refused)") },
            { assertEquals(emptyList(), unvetted.take(3), "${unvetted.size} pinned unvetted") },
        )
    }

    /** Each row: with no pass, then with a pass given for whom the agent shows; the policy says yes, then no. */
    private suspend fun TestScope.table(shown: Char): List<String> = rows { mine, theirs ->
        listOf(null, shown).flatMap { pass -> listOf(true, false).map { admits -> exchange(mine, theirs, shown, pass, admits) } }
    }

    /**
     * Each row: every seat drops, then the delegation shown is revoked, while the host waits on the window
     * of a seat it already won; then the same two while the policy decides, which then says yes.
     */
    private suspend fun TestScope.changes(shown: Char): List<String> = rows { mine, theirs ->
        listOf('W', 'V').flatMap { at -> Change.entries.map { change -> exchange(mine, theirs, shown, pass = null, admits = true, at, change) } }
    }

    private suspend fun rows(cells: suspend (mine: Char, theirs: Char) -> List<String>): List<String> =
        SEATS.flatMap { mine -> SEATS.map { theirs -> "$mine$theirs | " + cells(mine, theirs).joinToString(" | ") } }

    private fun assertTable(recorded: String, decided: List<String>) {
        assertEquals(SEATS.length * SEATS.length, decided.size, "rig: every pair of seats was tried")
        assertEquals(recorded.trimIndent(), decided.joinToString("\n"))
    }

    private enum class Change { SeatsDrop, Revoked }

    /**
     * One host with [mine] under the claimed id and [theirs] under the other, and what it decides for an
     * agent showing [shown], with a pass given for [pass]. [change] happens while the host waits [at] the
     * window or the policy.
     */
    private suspend fun TestScope.exchange(
        mine: Char,
        theirs: Char,
        shown: Char,
        pass: Char?,
        admits: Boolean,
        at: Char? = null,
        change: Change? = null,
    ): String {
        if (change == Change.Revoked && shown == 'I') return "."
        val w = world()
        val passes = pass?.let {
            w.knock(own, it)
            w.host.passesTo(own).takeLast(1).also { w.host.sayGoodbye(own) }
        }
        listOf(own to mine, other to theirs).forEach { (id, seat) -> if (seat != '-') w.knock(id, seat.uppercaseChar()) }
        val away = listOf(own to mine, other to theirs).filter { it.second.isLowerCase() }.map { it.first }
        val here = listOf(own to mine, other to theirs).filter { it.second.isUpperCase() }.map { it.first }.toSet()
        if (away.isNotEmpty()) w.host.advanceKeeping(here, PARTITION_DETECTED)
        assertEquals("$mine$theirs", w.seats(), "rig: the seats are as the row says")

        val trace = StringBuilder()
        assertIs<SeamRoom>(w.host.room).seatSettledForTest = { trace.append(CODES.getValue(it)) }
        w.admits = admits
        val gate = CompletableDeferred<Unit>()
        if (at == 'W') w.host.hold.holdAnswer = gate
        if (at == 'V') w.policyGate = gate
        w.knock(own, shown, passes.orEmpty())
        val waited = at == null || trace.lastOrNull() == at
        if (waited && change != null) {
            when (change) {
                Change.SeatsDrop -> w.host.advanceKeeping(emptySet(), PARTITION_DETECTED)
                Change.Revoked -> w.revoke(shown)
            }
        }
        gate.complete(Unit)
        testScheduler.runCurrent()
        val seats = w.seats()
        w.host.room.leave()
        testScheduler.runCurrent()
        assertTrue(trace.last() in ENDS, "rig: the exchange ended: $trace")
        return if (waited) "$trace>$seats" else "."
    }

    // ── The rig ───────────────────────────────────────────────────────────────

    private class Holder(val store: PersonaStore, val stored: StoredPersona) {
        fun statements() = checkNotNull(store.graph(stored.id)).proofFor(stored.key.id, hostHasSeen = emptySet(), budgetBytes = 16 * 1024).statements
    }

    private suspend fun persona(device: Int, seed: Int): Holder {
        val keys = fakeKeyStore(device)
        val store = PersonaStore.open(InMemoryDurableStore(), keys, keys.keyScheme)
        return Holder(store, store.mint(Random(seed)))
    }

    private inner class World(val host: RawHost, val personas: PersonaCache, val agent: Holder, val people: Map<Char, Holder>, val clock: Clock) {
        var admits = true
        var asked = 0
        var policyGate: CompletableDeferred<Unit>? = null
        private var nonce: Byte = 0

        fun seats(): String = listOf(own, other).joinToString("") { id ->
            val member = host.member(id) ?: return@joinToString "-"
            val named = member.actingFor?.let { person -> people.entries.single { it.value.stored.id == person }.key } ?: 'I'
            (if (member.liveness is Liveness.Partitioned) named.lowercaseChar() else named).toString()
        }

        suspend fun knock(from: PeerId, shown: Char, passes: List<Grant> = emptyList()) {
            val person = people[shown]
            knock(from, agent, person?.let { delegate(it) }, person, passes)
        }

        suspend fun knock(from: PeerId, who: Holder, delegation: Delegation?, person: Holder?, passes: List<Grant> = emptyList(), list: ByteArray? = null) {
            host.say(from, host.hello(from.value, who.stored.key.id, ++nonce))
            val c = host.challengesTo(from).last()
            val proof = AdmissionProof.signV2(who.stored.key, who.stored.id, c.roomId, c.hostKey, c.hostPersona, KEY_SEAT_HOST.value, from.value, null, c.hostNonce)
            val beside = person?.statements().orEmpty().map { it.wire }
            host.answering(from, c, who.stored.key)
            host.say(from, AdmitMessage.Proof(proof.wire, passes.map { it.wire }, who.statements().map { it.wire }, delegation?.wire, beside, list))
        }

        suspend fun revoke(shown: Char) {
            val person = people.getValue(shown)
            person.store.revokeAgent(person.stored.id, agent.stored.id, clock)
            assertEquals(HearOutcome.Merged, personas.hear(listOf(person), null, emptyList()), "rig: the host heard")
        }

        /** [person]'s own revocation list, as its device signs it now. */
        suspend fun listOf(person: Holder): ByteArray = person.store.publishRevocations(person.stored.id, person.stored.key, clock).wire

        suspend fun delegate(from: Holder): Delegation {
            val origin = object : RequestOrigin {
                override val description = "a test"
            }
            val until = (clock.now() + 1.hours).toEpochMilliseconds()
            val request = DelegationRequest(from.stored.id, agent.stored.id, setOf(DelegatedScope("board:write")), until, origin)
            val outcome = from.store.delegate(from.stored.key, request, clock) { DelegationAnswer(it.scopes, it.notAfter) }
            return assertIs<DelegationOutcome.Delegated>(outcome).delegation
        }
    }

    /** A host that has [met] Ada and Bob, so it keeps what it hears of them, and holds no seat for either. */
    private suspend fun TestScope.world(met: Boolean = true): World {
        lateinit var world: World
        val policy = AdmissionPolicy {
            world.asked++
            world.policyGate?.await()
            if (world.admits) AdmissionDecision.Admit(GrantTerms(1.hours)) else AdmissionDecision.Reject(RejectCode.Unspecified)
        }
        val personas = fakePersonaCache(64)
        val visitor = PeerId("visitor")
        val host = rawHost(setOf(own, other, visitor), admission = HostAdmission(policy, RevocationList.inMemory(), personas))
        world = World(host, personas, persona(42, seed = 2), mapOf('A' to persona(41, seed = 1), 'B' to persona(43, seed = 3)), virtualTimeClock())
        if (met) world.people.values.forEach { person ->
            world.knock(visitor, person, delegation = null, person = null)
            assertNotNull(host.member(visitor), "rig: the person was here")
            host.sayGoodbye(visitor)
        }
        return world
    }

    private companion object {
        const val BASES = "IAB"
        const val SEATS = "-IiAaBb"
        const val ENDS = "=^+x"
        val CODES = mapOf(
            "AskWindow" to 'W', "Vet" to 'V', "Pin" to 'P', "Released" to 'R', "Rejudge" to 'J', "SpentWindowSettled" to 'S',
            "Restored" to '=', "Superseded" to '^', "Admitted" to '+', "Refused" to 'x', "Stale" to '?', "AwaitWindow" to '~',
        )
        const val SHOWN_NOTHING = """
            -- | V+>I- | Vx>-- | +>I- | +>I-
            -I | V+>II | Vx>-I | V+>II | Vx>-I
            -i | W^>I- | W^>I- | W^>I- | W^>I-
            -A | V+>IA | Vx>-A | +>IA | +>IA
            -a | RV+>I- | RVx>-- | R+>I- | R+>I-
            -B | V+>IB | Vx>-B | +>IB | +>IB
            -b | RV+>I- | RVx>-- | R+>I- | R+>I-
            I- | =>I- | =>I- | =>I- | =>I-
            II | =>II | =>II | =>II | =>II
            Ii | =>Ii | =>Ii | =>Ii | =>Ii
            IA | =>IA | =>IA | =>IA | =>IA
            Ia | R=>I- | R=>I- | R=>I- | R=>I-
            IB | =>IB | =>IB | =>IB | =>IB
            Ib | R=>I- | R=>I- | R=>I- | R=>I-
            i- | W=>I- | W=>I- | W=>I- | W=>I-
            iI | W=>II | W=>II | W=>II | W=>II
            ii | W=>Ii | W=>Ii | W=>Ii | W=>Ii
            iA | W=>IA | W=>IA | W=>IA | W=>IA
            ia | RW=>I- | RW=>I- | RW=>I- | RW=>I-
            iB | W=>IB | W=>IB | W=>IB | W=>IB
            ib | RW=>I- | RW=>I- | RW=>I- | RW=>I-
            A- | RV+>I- | RVx>-- | R+>I- | R+>I-
            AI | RV+>II | RVx>-I | RV+>II | RVx>-I
            Ai | RW^>I- | RW^>I- | RW^>I- | RW^>I-
            AA | RV+>IA | RVx>-A | R+>IA | R+>IA
            Aa | RRV+>I- | RRVx>-- | RR+>I- | RR+>I-
            AB | RV+>IB | RVx>-B | R+>IB | R+>IB
            Ab | RRV+>I- | RRVx>-- | RR+>I- | RR+>I-
            a- | RV+>I- | RVx>-- | R+>I- | R+>I-
            aI | RV+>II | RVx>-I | RV+>II | RVx>-I
            ai | RW^>I- | RW^>I- | RW^>I- | RW^>I-
            aA | RV+>IA | RVx>-A | R+>IA | R+>IA
            aa | RRV+>I- | RRVx>-- | RR+>I- | RR+>I-
            aB | RV+>IB | RVx>-B | R+>IB | R+>IB
            ab | RRV+>I- | RRVx>-- | RR+>I- | RR+>I-
            B- | RV+>I- | RVx>-- | R+>I- | R+>I-
            BI | RV+>II | RVx>-I | RV+>II | RVx>-I
            Bi | RW^>I- | RW^>I- | RW^>I- | RW^>I-
            BA | RV+>IA | RVx>-A | R+>IA | R+>IA
            Ba | RRV+>I- | RRVx>-- | RR+>I- | RR+>I-
            BB | RV+>IB | RVx>-B | R+>IB | R+>IB
            Bb | RRV+>I- | RRVx>-- | RR+>I- | RR+>I-
            b- | RV+>I- | RVx>-- | R+>I- | R+>I-
            bI | RV+>II | RVx>-I | RV+>II | RVx>-I
            bi | RW^>I- | RW^>I- | RW^>I- | RW^>I-
            bA | RV+>IA | RVx>-A | R+>IA | R+>IA
            ba | RRV+>I- | RRVx>-- | RR+>I- | RR+>I-
            bB | RV+>IB | RVx>-B | R+>IB | R+>IB
            bb | RRV+>I- | RRVx>-- | RR+>I- | RR+>I-
        """
        const val SHOWN_ADAS = """
            -- | VP+>A- | Vx>-- | P+>A- | P+>A-
            -I | VP+>AI | Vx>-I | P+>AI | P+>AI
            -i | VP+>Ai | Vx>-i | P+>Ai | P+>Ai
            -A | VP+>AA | Vx>-A | VP+>AA | Vx>-A
            -a | PW^>A- | PW^>A- | PW^>A- | PW^>A-
            -B | VP+>AB | Vx>-B | P+>AB | P+>AB
            -b | RVP+>A- | RVx>-- | RP+>A- | RP+>A-
            I- | VPR+>A- | Vx>I- | RP+>A- | RP+>A-
            II | VPR+>AI | Vx>II | RP+>AI | RP+>AI
            Ii | VPR+>Ai | Vx>Ii | RP+>Ai | RP+>Ai
            IA | VPR+>AA | Vx>IA | VPR+>AA | Vx>IA
            Ia | RPW^>A- | RPW^>A- | RPW^>A- | RPW^>A-
            IB | VPR+>AB | Vx>IB | RP+>AB | RP+>AB
            Ib | RVPR+>A- | RVx>I- | RRP+>A- | RRP+>A-
            i- | VPR+>A- | Vx>i- | RP+>A- | RP+>A-
            iI | VPR+>AI | Vx>iI | RP+>AI | RP+>AI
            ii | VPR+>Ai | Vx>ii | RP+>Ai | RP+>Ai
            iA | VPR+>AA | Vx>iA | VPR+>AA | Vx>iA
            ia | RPW^>A- | RPW^>A- | RPW^>A- | RPW^>A-
            iB | VPR+>AB | Vx>iB | RP+>AB | RP+>AB
            ib | RVPR+>A- | RVx>i- | RRP+>A- | RRP+>A-
            A- | P=>A- | P=>A- | P=>A- | P=>A-
            AI | P=>AI | P=>AI | P=>AI | P=>AI
            Ai | P=>Ai | P=>Ai | P=>Ai | P=>Ai
            AA | P=>AA | P=>AA | P=>AA | P=>AA
            Aa | P=>Aa | P=>Aa | P=>Aa | P=>Aa
            AB | P=>AB | P=>AB | P=>AB | P=>AB
            Ab | RP=>A- | RP=>A- | RP=>A- | RP=>A-
            a- | PW=>A- | PW=>A- | PW=>A- | PW=>A-
            aI | PW=>AI | PW=>AI | PW=>AI | PW=>AI
            ai | PW=>Ai | PW=>Ai | PW=>Ai | PW=>Ai
            aA | PW=>AA | PW=>AA | PW=>AA | PW=>AA
            aa | PW=>Aa | PW=>Aa | PW=>Aa | PW=>Aa
            aB | PW=>AB | PW=>AB | PW=>AB | PW=>AB
            ab | RPW=>A- | RPW=>A- | RPW=>A- | RPW=>A-
            B- | RVP+>A- | RVx>-- | RP+>A- | RP+>A-
            BI | RVP+>AI | RVx>-I | RP+>AI | RP+>AI
            Bi | RVP+>Ai | RVx>-i | RP+>Ai | RP+>Ai
            BA | RVP+>AA | RVx>-A | RVP+>AA | RVx>-A
            Ba | RPW^>A- | RPW^>A- | RPW^>A- | RPW^>A-
            BB | RVP+>AB | RVx>-B | RP+>AB | RP+>AB
            Bb | RRVP+>A- | RRVx>-- | RRP+>A- | RRP+>A-
            b- | RVP+>A- | RVx>-- | RP+>A- | RP+>A-
            bI | RVP+>AI | RVx>-I | RP+>AI | RP+>AI
            bi | RVP+>Ai | RVx>-i | RP+>Ai | RP+>Ai
            bA | RVP+>AA | RVx>-A | RVP+>AA | RVx>-A
            ba | RPW^>A- | RPW^>A- | RPW^>A- | RPW^>A-
            bB | RVP+>AB | RVx>-B | RP+>AB | RP+>AB
            bb | RRVP+>A- | RRVx>-- | RRP+>A- | RRP+>A-
        """
        const val SHOWN_BOBS = """
            -- | VP+>B- | Vx>-- | P+>B- | P+>B-
            -I | VP+>BI | Vx>-I | P+>BI | P+>BI
            -i | VP+>Bi | Vx>-i | P+>Bi | P+>Bi
            -A | VP+>BA | Vx>-A | P+>BA | P+>BA
            -a | RVP+>B- | RVx>-- | RP+>B- | RP+>B-
            -B | VP+>BB | Vx>-B | VP+>BB | Vx>-B
            -b | PW^>B- | PW^>B- | PW^>B- | PW^>B-
            I- | VPR+>B- | Vx>I- | RP+>B- | RP+>B-
            II | VPR+>BI | Vx>II | RP+>BI | RP+>BI
            Ii | VPR+>Bi | Vx>Ii | RP+>Bi | RP+>Bi
            IA | VPR+>BA | Vx>IA | RP+>BA | RP+>BA
            Ia | RVPR+>B- | RVx>I- | RRP+>B- | RRP+>B-
            IB | VPR+>BB | Vx>IB | VPR+>BB | Vx>IB
            Ib | RPW^>B- | RPW^>B- | RPW^>B- | RPW^>B-
            i- | VPR+>B- | Vx>i- | RP+>B- | RP+>B-
            iI | VPR+>BI | Vx>iI | RP+>BI | RP+>BI
            ii | VPR+>Bi | Vx>ii | RP+>Bi | RP+>Bi
            iA | VPR+>BA | Vx>iA | RP+>BA | RP+>BA
            ia | RVPR+>B- | RVx>i- | RRP+>B- | RRP+>B-
            iB | VPR+>BB | Vx>iB | VPR+>BB | Vx>iB
            ib | RPW^>B- | RPW^>B- | RPW^>B- | RPW^>B-
            A- | RVP+>B- | RVx>-- | RP+>B- | RP+>B-
            AI | RVP+>BI | RVx>-I | RP+>BI | RP+>BI
            Ai | RVP+>Bi | RVx>-i | RP+>Bi | RP+>Bi
            AA | RVP+>BA | RVx>-A | RP+>BA | RP+>BA
            Aa | RRVP+>B- | RRVx>-- | RRP+>B- | RRP+>B-
            AB | RVP+>BB | RVx>-B | RVP+>BB | RVx>-B
            Ab | RPW^>B- | RPW^>B- | RPW^>B- | RPW^>B-
            a- | RVP+>B- | RVx>-- | RP+>B- | RP+>B-
            aI | RVP+>BI | RVx>-I | RP+>BI | RP+>BI
            ai | RVP+>Bi | RVx>-i | RP+>Bi | RP+>Bi
            aA | RVP+>BA | RVx>-A | RP+>BA | RP+>BA
            aa | RRVP+>B- | RRVx>-- | RRP+>B- | RRP+>B-
            aB | RVP+>BB | RVx>-B | RVP+>BB | RVx>-B
            ab | RPW^>B- | RPW^>B- | RPW^>B- | RPW^>B-
            B- | P=>B- | P=>B- | P=>B- | P=>B-
            BI | P=>BI | P=>BI | P=>BI | P=>BI
            Bi | P=>Bi | P=>Bi | P=>Bi | P=>Bi
            BA | P=>BA | P=>BA | P=>BA | P=>BA
            Ba | RP=>B- | RP=>B- | RP=>B- | RP=>B-
            BB | P=>BB | P=>BB | P=>BB | P=>BB
            Bb | P=>Bb | P=>Bb | P=>Bb | P=>Bb
            b- | PW=>B- | PW=>B- | PW=>B- | PW=>B-
            bI | PW=>BI | PW=>BI | PW=>BI | PW=>BI
            bi | PW=>Bi | PW=>Bi | PW=>Bi | PW=>Bi
            bA | PW=>BA | PW=>BA | PW=>BA | PW=>BA
            ba | RPW=>B- | RPW=>B- | RPW=>B- | RPW=>B-
            bB | PW=>BB | PW=>BB | PW=>BB | PW=>BB
            bb | PW=>Bb | PW=>Bb | PW=>Bb | PW=>Bb
        """
        const val CHANGED_NOTHING = """
            -- | . | . | V+>I- | .
            -I | . | . | VW^>I- | .
            -i | W^>I- | . | . | .
            -A | . | . | VR+>I- | .
            -a | . | . | RV+>I- | .
            -B | . | . | VR+>I- | .
            -b | . | . | RV+>I- | .
            I- | . | . | . | .
            II | . | . | . | .
            Ii | . | . | . | .
            IA | . | . | . | .
            Ia | . | . | . | .
            IB | . | . | . | .
            Ib | . | . | . | .
            i- | W=>I- | . | . | .
            iI | W=>Ii | . | . | .
            ii | W=>Ii | . | . | .
            iA | W=>Ia | . | . | .
            ia | RW=>I- | . | . | .
            iB | W=>Ib | . | . | .
            ib | RW=>I- | . | . | .
            A- | . | . | RV+>I- | .
            AI | . | . | RVW^>I- | .
            Ai | RW^>I- | . | . | .
            AA | . | . | RVR+>I- | .
            Aa | . | . | RRV+>I- | .
            AB | . | . | RVR+>I- | .
            Ab | . | . | RRV+>I- | .
            a- | . | . | RV+>I- | .
            aI | . | . | RVW^>I- | .
            ai | RW^>I- | . | . | .
            aA | . | . | RVR+>I- | .
            aa | . | . | RRV+>I- | .
            aB | . | . | RVR+>I- | .
            ab | . | . | RRV+>I- | .
            B- | . | . | RV+>I- | .
            BI | . | . | RVW^>I- | .
            Bi | RW^>I- | . | . | .
            BA | . | . | RVR+>I- | .
            Ba | . | . | RRV+>I- | .
            BB | . | . | RVR+>I- | .
            Bb | . | . | RRV+>I- | .
            b- | . | . | RV+>I- | .
            bI | . | . | RVW^>I- | .
            bi | RW^>I- | . | . | .
            bA | . | . | RVR+>I- | .
            ba | . | . | RRV+>I- | .
            bB | . | . | RVR+>I- | .
            bb | . | . | RRV+>I- | .
        """
        const val CHANGED_ADAS = """
            -- | . | . | VP+>A- | VJV+>I-
            -I | . | . | VP+>Ai | VJV+>II
            -i | . | . | VP+>Ai | VJW^>I-
            -A | . | . | VPW^>A- | VJV+>IA
            -a | PW^>A- | PWJSV+>I- | . | .
            -B | . | . | VRP+>A- | VJV+>IB
            -b | . | . | RVP+>A- | RVJV+>I-
            I- | . | . | VPR+>A- | VJ=>I-
            II | . | . | VPR+>Ai | VJ=>II
            Ii | . | . | VPR+>Ai | VJ=>Ii
            IA | . | . | VPRW^>A- | VJ=>IA
            Ia | RPW^>A- | RPWJSV+>I- | . | .
            IB | . | . | VRPR+>A- | VJ=>IB
            Ib | . | . | RVPR+>A- | RVJ=>I-
            i- | . | . | VPR+>A- | VJW=>I-
            iI | . | . | VPR+>Ai | VJW=>II
            ii | . | . | VPR+>Ai | VJW=>Ii
            iA | . | . | VPRW^>A- | VJW=>IA
            ia | RPW^>A- | RPWJSV+>I- | . | .
            iB | . | . | VRPR+>A- | VJW=>IB
            ib | . | . | RVPR+>A- | RVJW=>I-
            A- | . | . | . | .
            AI | . | . | . | .
            Ai | . | . | . | .
            AA | . | . | . | .
            Aa | . | . | . | .
            AB | . | . | . | .
            Ab | . | . | . | .
            a- | PW=>A- | PWJSV+>I- | . | .
            aI | PW=>Ai | PWJSV+>II | . | .
            ai | PW=>Ai | PWJSW^>I- | . | .
            aA | PW=>Aa | PWJSV+>IA | . | .
            aa | PW=>Aa | PWJSRV+>I- | . | .
            aB | PW=>Ab | PWJSV+>IB | . | .
            ab | RPW=>A- | RPWJSV+>I- | . | .
            B- | . | . | RVP+>A- | RVJV+>I-
            BI | . | . | RVP+>Ai | RVJV+>II
            Bi | . | . | RVP+>Ai | RVJW^>I-
            BA | . | . | RVPW^>A- | RVJV+>IA
            Ba | RPW^>A- | RPWJSV+>I- | . | .
            BB | . | . | RVRP+>A- | RVJV+>IB
            Bb | . | . | RRVP+>A- | RRVJV+>I-
            b- | . | . | RVP+>A- | RVJV+>I-
            bI | . | . | RVP+>Ai | RVJV+>II
            bi | . | . | RVP+>Ai | RVJW^>I-
            bA | . | . | RVPW^>A- | RVJV+>IA
            ba | RPW^>A- | RPWJSV+>I- | . | .
            bB | . | . | RVRP+>A- | RVJV+>IB
            bb | . | . | RRVP+>A- | RRVJV+>I-
        """
    }
}
