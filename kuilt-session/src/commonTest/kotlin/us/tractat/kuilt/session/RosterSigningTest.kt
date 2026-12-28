@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.FakeKeyOperation
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * What a host does when the roster entry it signs for a joiner (#4123), or the joiner's direct
 * `Welcome` (#4130), cannot be signed, or is signed too late: the joiner is refused, and no member is
 * ever told of its seat. Every party that sends the entry shares one outcome, so the rosters cannot
 * split.
 *
 * Real rooms over an [InMemoryLoom]. The host's [FakeKeyScheme] reaches only Bob's entry, by the
 * display name the entry signs, and the second direct `Welcome`, which answers him.
 */
class RosterSigningTest {
    private val config = HeartbeatConfig(interval = 1.seconds, timeout = 4.seconds, reconnectWindow = 6.seconds)

    /** The host's roster signing budget: the fan-out send budget's length. */
    private val budget = config.reconnectWindow + config.timeout

    private class Rooms(val host: Room, val carol: Room, val bob: Room, val carolHeard: List<MembershipEvent>, val joinAs: suspend (Int, String) -> Room) {
        suspend fun leave() = listOf(bob, carol, host).forEach { it.leave() }
    }

    /**
     * Carol is admitted, then Bob joins, with [beforeBobsEntry] run as the host signs Bob's entry and
     * [beforeBobsWelcome] as it signs the direct `Welcome` that answers him.
     * Carol's events are collected from before Bob says Hello.
     */
    private suspend fun TestScope.rooms(beforeBobsWelcome: suspend () -> Unit = {}, beforeBobsEntry: suspend () -> Unit = {}): Rooms {
        var welcomes = 0
        val scheme = FakeKeyScheme(Random(HOST_DEVICE)) { op ->
            val signed = (op as? FakeKeyOperation.Sign)?.message?.decodeToString().orEmpty()
            if ("kuilt/roster-entry" in signed && "Bob" in signed) beforeBobsEntry()
            // A direct Welcome signs no joiner's name: Carol's is the first, Bob's the second.
            if ("kuilt/welcome" in signed && ++welcomes == 2) beforeBobsWelcome()
        }
        val loom = InMemoryLoom()
        fun factory(index: Int, store: DeviceKeyStore = fakeKeyStore(index)) =
            SeamRoomFactory(loom, backgroundScope, virtualClock(), store, actAs = { ActAs.Device }, deviceId = { "device-$index" }, heartbeatConfig = config, admitTimeout = 60.seconds)
        val host = factory(HOST_DEVICE, fakeKeyStore(HOST_DEVICE, scheme))
            .host(Pattern("room"), memberName = "Host", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        val joinAs: suspend (Int, String) -> Room = { index, name -> factory(index).join(InMemoryTag("room"), memberName = name) }
        val carol = joinAs(2, "Carol")
        carol.roster.first { roster -> roster.isNotEmpty() }
        val carolHeard = mutableListOf<MembershipEvent>()
        backgroundScope.launch { carol.events.collect { carolHeard += it } }
        runCurrent()
        val bob = joinAs(1, "Bob")
        return Rooms(host, carol, bob, carolHeard, joinAs)
    }

    /**
     * [room]'s first [MembershipEvent.AdmissionFailed], or `null` when none comes within a few signing
     * budgets of virtual time: an admitted Bob never fails, and a red should say so, not wedge.
     */
    private suspend fun refusalOf(room: Room): MembershipEvent.AdmissionFailed? =
        withTimeoutOrNull(budget * 3) { room.events.filterIsInstance<MembershipEvent.AdmissionFailed>().first() }

    private fun List<MembershipEvent>.joinedNames(): List<String> = filterIsInstance<MembershipEvent.Joined>().map { it.member.identity.displayName }

    /**
     * Bob's entry fails to sign while Dave is being seated, so Dave's burst is waiting on it: Bob is
     * refused retryably, the host lets his seat go, and neither Carol nor Dave is ever told of him.
     * Dave's burst still names Carol, whose entry signed.
     */
    @Test
    fun aJoinerWhoseEntryCannotBeSignedIsRefusedAndNamedToNobody() = runTest {
        val reached = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val r = rooms {
            reached.complete(Unit)
            gate.await()
            error("the platform provider failed")
        }
        reached.await()
        val dave = r.joinAs(3, "Dave")
        val daveHeard = mutableListOf<MembershipEvent>()
        backgroundScope.launch { dave.events.collect { daveHeard += it } }
        r.host.roster.first { roster -> roster.any { it.identity.displayName == "Dave" } }
        val bobSeatedWhileDaveWas = r.host.roster.value.any { it.identity.displayName == "Bob" }
        gate.complete(Unit)
        val failed = refusalOf(r.bob)
        withTimeoutOrNull(budget) { dave.roster.first { roster -> roster.any { it.identity.displayName == "Carol" } } }
        runCurrent()
        val code = (failed?.reason as? AdmissionFailure.Rejected)?.code
        assertAll(
            { assertTrue(bobSeatedWhileDaveWas, "rig: Bob held a seat when Dave's burst was built") },
            { assertEquals(RejectCode.HostFailed, code, "Bob is refused for the host's failure: $failed") },
            { assertEquals(setOf("Carol", "Dave"), r.host.roster.value.map { it.identity.displayName }.toSet(), "the host lets Bob's seat go") },
            { assertTrue("Bob" !in r.carolHeard.joinedNames(), "Carol never hears Bob join: ${r.carolHeard}") },
            { assertTrue("Bob" !in daveHeard.joinedNames(), "nor does Dave, whose burst was waiting on Bob: $daveHeard") },
            { assertTrue(dave.roster.value.none { it.identity.displayName == "Bob" }, "Dave holds no Bob") },
            { assertTrue(dave.roster.value.any { it.identity.displayName == "Carol" }, "control: Dave's burst names Carol") },
        )
        dave.leave()
        r.leave()
    }

    /**
     * A signer that answers, but only after the signing budget, counts as one that failed, for Bob's
     * burst and for Carol's lane alike: Bob is refused and Carol never hears of him. The control signs
     * well inside the budget, and both see Bob.
     */
    @Test
    fun aSignatureLaterThanTheBudgetCountsAsAFailureForEveryone() = runTest {
        val fast = rooms { delay(2.seconds) }
        withTimeoutOrNull(budget) { fast.carol.roster.first { roster -> roster.any { it.identity.displayName == "Bob" } } }
        val fastBobOnCarol = fast.carol.roster.value.any { it.identity.displayName == "Bob" }
        fast.leave()

        val slow = rooms { delay(budget + 5.seconds) }
        val failed = refusalOf(slow.bob)
        delay(budget)
        runCurrent()
        val code = (failed?.reason as? AdmissionFailure.Rejected)?.code
        assertAll(
            { assertTrue(fastBobOnCarol, "control: a signature inside the budget names Bob to Carol") },
            { assertEquals(RejectCode.HostFailed, code, "a late signature refuses Bob: $failed") },
            { assertTrue(slow.host.roster.value.none { it.identity.displayName == "Bob" }, "the host holds no seat for him") },
            { assertTrue("Bob" !in slow.carolHeard.joinedNames(), "Carol never hears Bob join: ${slow.carolHeard}") },
            { assertTrue(slow.carol.roster.value.none { it.identity.displayName == "Bob" }, "and holds no Bob") },
        )
        slow.leave()
    }

    /**
     * Bob's direct `Welcome` shares the budget his entry is signed in (#4130). His entry signs at once,
     * but his `Welcome` comes too late: Bob is refused and Carol never hears of him. The control's
     * `Welcome` takes a while and lands inside the budget, and Carol hears Bob join.
     */
    @Test
    fun aWelcomeSignedLaterThanTheBudgetNamesTheJoinerToNobody() = runTest {
        val fast = rooms(beforeBobsWelcome = { delay(2.seconds) })
        withTimeoutOrNull(budget) { fast.carol.roster.first { roster -> roster.any { it.identity.displayName == "Bob" } } }
        runCurrent()
        val fastBobOnCarol = "Bob" in fast.carolHeard.joinedNames()
        fast.leave()

        var entrySigned = false
        val slow = rooms(beforeBobsWelcome = { delay(budget + 5.seconds) }, beforeBobsEntry = { entrySigned = true })
        val failed = refusalOf(slow.bob)
        delay(budget)
        runCurrent()
        val code = (failed?.reason as? AdmissionFailure.Rejected)?.code
        assertAll(
            { assertTrue(fastBobOnCarol, "control: a Welcome signed inside the budget lets Carol hear Bob join") },
            { assertTrue(entrySigned, "rig: Bob's entry was signed") },
            { assertEquals(RejectCode.HostFailed, code, "a late Welcome refuses Bob: $failed") },
            { assertTrue(slow.host.roster.value.none { it.identity.displayName == "Bob" }, "the host holds no seat for him") },
            { assertTrue("Bob" !in slow.carolHeard.joinedNames(), "Carol never hears Bob join: ${slow.carolHeard}") },
        )
        slow.leave()
    }
}
