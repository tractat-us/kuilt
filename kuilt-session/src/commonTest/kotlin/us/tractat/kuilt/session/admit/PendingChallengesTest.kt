package us.tractat.kuilt.session.admit

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.session.TEST_KEY_A
import us.tractat.kuilt.session.TEST_KEY_B
import us.tractat.kuilt.session.admit.AdmitMessage.Hello
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class PendingChallengesTest {

    private var now = Instant.fromEpochMilliseconds(1_000_000)
    private val table = PendingChallenges(clock = { now })

    private val alice = PeerId("alice")
    private val bob = PeerId("bob")
    private val carol = PeerId("carol")

    private fun hello(name: String) = KeyedHello(
        Hello(displayName = name, sessionId = "session-$name", key = TEST_KEY_A, joinerNonce = ByteArray(Hello.JOINER_NONCE_SIZE)),
        TEST_KEY_A,
        ByteArray(Hello.JOINER_NONCE_SIZE),
        ProtocolVersion.SUPPORTED,
    )

    @Test
    fun openThenTakeReturnsTheEntryAndItStaysCurrent() {
        val hello = hello("alice")
        val nonce = byteArrayOf(1, 2, 3)
        val deadline = now + 30.seconds
        table.open(alice, hello, nonce, deadline, principal = null)

        val pending = table.take(alice, answering = null)

        assertNotNull(pending)
        assertAll(
            { assertSame(hello, pending.keyed) },
            { assertContentEquals(nonce, pending.hostNonce) },
            { assertEquals(deadline, pending.deadline) },
            // A taken challenge is a decision in flight, not a finished one: it stays current until a
            // later open, a drop or its deadline supersedes it.
            { assertTrue(table.isCurrent(alice, pending.generation)) },
            // A challenge is answered once. A second Proof for it finds nothing to take.
            { assertNull(table.take(alice, answering = null)) },
        )
    }

    @Test
    fun takeAfterExpiryReturnsNull() {
        val deadline = now + 30.seconds
        table.open(alice, hello("alice"), byteArrayOf(7), deadline, principal = null)

        // Precondition: one millisecond before the deadline the entry exists, so the null below is
        // the deadline's doing and not an entry that was never there.
        now = deadline - 1.milliseconds
        assertEquals(1, table.retained)

        now = deadline
        assertAll(
            { assertNull(table.take(alice, answering = null)) },
            { assertEquals(0, table.retained, "the lazy check removes what it finds expired") },
        )
    }

    @Test
    fun expiredEntryIsNotCurrent() {
        val deadline = now + 30.seconds
        table.open(alice, hello("alice"), byteArrayOf(7), deadline, principal = null)
        val pending = assertNotNull(table.take(alice, answering = null))

        now = deadline - 1.milliseconds
        val beforeDeadline = table.isCurrent(alice, pending.generation)
        now = deadline
        val atDeadline = table.isCurrent(alice, pending.generation)

        assertAll(
            { assertTrue(beforeDeadline, "positive control: current until the deadline") },
            { assertFalse(atDeadline) },
        )
    }

    @Test
    fun reopenBySameSenderBumpsTheGenerationAndSupersedesTheOld() {
        table.open(alice, hello("first"), byteArrayOf(1), now + 30.seconds, principal = null)
        val first = assertNotNull(table.take(alice, answering = null))
        // Precondition: the first generation is current before the re-open.
        assertTrue(table.isCurrent(alice, first.generation))

        table.open(alice, hello("second"), byteArrayOf(2), now + 30.seconds, principal = null)
        val second = assertNotNull(table.take(alice, answering = null))

        assertAll(
            { assertNotEquals(first.generation, second.generation) },
            { assertEquals(hello("second").hello, second.keyed.hello) },
            { assertFalse(table.isCurrent(alice, first.generation), "the re-open superseded it") },
            { assertTrue(table.isCurrent(alice, second.generation)) },
            { assertEquals(1, table.retained, "one entry per sender") },
        )
    }

    @Test
    fun reopenBeforeTakeOverwritesTheUntakenEntry() {
        table.open(alice, hello("first"), byteArrayOf(1), now + 30.seconds, principal = null)
        table.open(alice, hello("second"), byteArrayOf(2), now + 30.seconds, principal = null)

        val pending = assertNotNull(table.take(alice, answering = null))

        assertAll(
            { assertEquals(hello("second").hello, pending.keyed.hello) },
            { assertContentEquals(byteArrayOf(2), pending.hostNonce) },
        )
    }

    @Test
    fun sweepOnOpenEvictsExpiredEntriesOfOtherSenders() {
        table.open(bob, hello("bob"), byteArrayOf(1), now + 10.seconds, principal = null)
        table.open(carol, hello("carol"), byteArrayOf(2), now + 60.seconds, principal = null)
        now += 20.seconds

        // Precondition: bob's entry has expired but is still held. Nothing has looked at it, and no
        // timer runs, so whatever removes it below is the open.
        assertEquals(2, table.retained)

        table.open(alice, hello("alice"), byteArrayOf(3), now + 30.seconds, principal = null)

        assertAll(
            { assertEquals(2, table.retained, "bob swept, carol and alice kept") },
            { assertNotNull(table.take(carol, answering = null), "an unexpired entry of another sender survives") },
            { assertNotNull(table.take(alice, answering = null)) },
            { assertNull(table.take(bob, answering = null)) },
        )
    }

    @Test
    fun takeOfUnknownSenderReturnsNull() {
        val onEmptyTable = table.take(alice, answering = null)
        table.open(bob, hello("bob"), byteArrayOf(1), now + 30.seconds, principal = null)

        assertAll(
            { assertNull(onEmptyTable) },
            { assertNull(table.take(alice, answering = null), "another sender's entry is not alice's") },
            { assertNotNull(table.take(bob, answering = null), "positive control: the entry that does exist is taken") },
        )
    }

    @Test
    fun dropRemovesTheEntryAndAReopenDoesNotRevalidateTheOldGeneration() {
        table.open(alice, hello("first"), byteArrayOf(1), now + 30.seconds, principal = null)
        table.open(bob, hello("bob"), byteArrayOf(9), now + 30.seconds, principal = null)
        val first = assertNotNull(table.take(alice, answering = null))
        assertTrue(table.isCurrent(alice, first.generation))

        table.drop(alice)
        val afterDrop = table.isCurrent(alice, first.generation)
        table.open(alice, hello("second"), byteArrayOf(2), now + 30.seconds, principal = null)
        val afterReopen = table.isCurrent(alice, first.generation)

        assertAll(
            { assertFalse(afterDrop) },
            // Generations are unique across the table, not counted per sender, so a sender that is
            // dropped and opens again never hands a stale decision the number it was waiting on.
            { assertFalse(afterReopen) },
            { assertNotNull(table.take(bob, answering = null), "dropping alice touched nobody else") },
        )
    }

    @Test
    fun retireOnTheCurrentGenerationRemovesTheEntry() {
        table.open(alice, hello("alice"), byteArrayOf(1), now + 30.seconds, principal = null)
        val pending = assertNotNull(table.take(alice, answering = null))
        // Precondition: the entry is held and current, so a `true` below is a removal, not a no-op.
        assertAll(
            { assertEquals(1, table.retained) },
            { assertTrue(table.isCurrent(alice, pending.generation)) },
        )

        val retired = table.retire(alice, pending.generation)

        assertAll(
            { assertTrue(retired) },
            { assertEquals(0, table.retained) },
            { assertFalse(table.isCurrent(alice, pending.generation)) },
        )
    }

    @Test
    fun retireOnASupersededGenerationLeavesTheNewerEntryTakeable() {
        // The race retire exists for: a decision on generation 1 finishes after a re-Hello opened
        // generation 2. Retiring generation 1 must not cost the joiner its second challenge.
        table.open(alice, hello("first"), byteArrayOf(1), now + 30.seconds, principal = null)
        val first = assertNotNull(table.take(alice, answering = null))
        table.open(alice, hello("second"), byteArrayOf(2), now + 30.seconds, principal = null)

        val retired = table.retire(alice, first.generation)
        val second = table.take(alice, answering = null)

        assertAll(
            { assertFalse(retired) },
            { assertNotNull(second, "generation 2 survives the stale retire") },
            { assertEquals(hello("second").hello, second?.keyed?.hello) },
        )
    }

    @Test
    fun retireOnAnExpiredGenerationReturnsFalse() {
        val deadline = now + 30.seconds
        table.open(alice, hello("alice"), byteArrayOf(1), deadline, principal = null)
        val pending = assertNotNull(table.take(alice, answering = null))
        now = deadline
        // Precondition: the expired entry is still held, so the false below is about expiry.
        assertEquals(1, table.retained)

        assertAll(
            // A decision that outlived its deadline is stale: the joiner has already timed out.
            { assertFalse(table.retire(alice, pending.generation)) },
            { assertEquals(0, table.retained, "the expired entry is removed all the same") },
        )
    }

    @Test
    fun openCopiesTheHostNonce() {
        val nonce = byteArrayOf(1, 2, 3)
        table.open(alice, hello("alice"), nonce, now + 30.seconds, principal = null)
        nonce[0] = 99

        val pending = assertNotNull(table.take(alice, answering = null))

        assertAll(
            { assertEquals(99, nonce[0], "precondition: the caller's array was mutated") },
            { assertContentEquals(byteArrayOf(1, 2, 3), pending.hostNonce) },
        )
    }

    @Test
    fun isCurrentOfUnknownSenderIsFalse() {
        table.open(bob, hello("bob"), byteArrayOf(1), now + 30.seconds, principal = null)
        val bobs = assertNotNull(table.take(bob, answering = null))

        assertAll(
            { assertTrue(table.isCurrent(bob, bobs.generation), "positive control") },
            { assertFalse(table.isCurrent(alice, bobs.generation), "a generation is bound to its sender") },
        )
    }

    /** #3610: a drop keyed to a mark removes what was open then and keeps what was opened after. */
    @Test
    fun dropOpenedByKeepsAnEntryOpenedAfterTheMark() {
        val before = table.mark()
        val older = table.open(alice, hello("alice"), byteArrayOf(1), now + 30.seconds, principal = null)
        val mark = table.mark()
        val newer = table.open(alice, hello("alice"), byteArrayOf(2), now + 30.seconds, principal = null)
        table.open(bob, hello("bob"), byteArrayOf(3), now + 30.seconds, principal = null)

        table.dropOpenedBy(alice, mark)
        val aliceKept = table.isCurrent(alice, newer)
        table.dropOpenedBy(bob, mark)
        val bobKept = table.retained == 2
        table.dropOpenedBy(alice, table.mark())

        assertAll(
            { assertEquals(0L, before, "no generation is minted before the first open") },
            { assertEquals(older, mark, "the mark is the newest generation minted") },
            { assertTrue(aliceKept, "alice's entry opened after the mark survives a drop at that mark") },
            { assertTrue(bobKept, "bob's entry, opened after the mark too, survives") },
            { assertFalse(table.isCurrent(alice, newer), "a drop at a later mark removes it") },
            { assertEquals(1, table.retained, "and only alice's") },
        )
    }

    /** The route watcher's order (#3610): an entry opened while the read runs is above the mark. */
    @Test
    fun markBeforeMarksAheadOfTheRead() {
        val before = table.open(alice, hello("alice"), byteArrayOf(1), now + 30.seconds, principal = null)
        val (mark, during) = table.markBefore { table.open(alice, hello("alice"), byteArrayOf(2), now + 30.seconds, principal = null) }

        table.dropOpenedBy(alice, mark)

        assertAll(
            { assertEquals(before, mark, "the mark was taken before the read opened anything") },
            { assertTrue(table.isCurrent(alice, during), "the entry opened during the read survives a drop at the mark") },
        )
    }

    @Test
    fun dropOpenedByRemovesAnEntryOpenedAtTheMark() {
        val generation = table.open(alice, hello("alice"), byteArrayOf(1), now + 30.seconds, principal = null)
        assertTrue(table.isCurrent(alice, generation), "precondition: the entry is open")

        table.dropOpenedBy(alice, table.mark())

        assertAll(
            { assertFalse(table.isCurrent(alice, generation)) },
            { assertEquals(0, table.retained) },
        )
    }

    @Test
    fun openSweepsOutEveryExpiredEntry() {
        repeat(40) { table.open(PeerId("stranger-$it"), hello("stranger"), byteArrayOf(1), now + 30.seconds, principal = null) }
        assertEquals(40, table.retained)
        now += 30.seconds
        table.open(alice, hello("alice"), byteArrayOf(2), now + 30.seconds, principal = null)
        assertEquals(1, table.retained)
    }

    @Test
    fun extendMovesTheDeadlineOfAChallengeThatWaitsForItsProof() {
        val generation = table.open(alice, hello("alice"), byteArrayOf(7), now + 30.seconds, principal = null)
        val later = now + 60.seconds
        table.extend(alice, generation, later)
        table.extend(alice, generation, now + 40.seconds) // never back
        now = later - 1.milliseconds
        assertTrue(table.isCurrent(alice, generation))
        now = later
        assertFalse(table.isCurrent(alice, generation))
    }

    @Test
    fun extendDoesNothingOnceTheProofIsThereOrTheChallengeIsOver() {
        val deadline = now + 30.seconds
        val replaced = table.open(alice, hello("alice"), byteArrayOf(7), deadline, principal = null)
        val taken = table.open(alice, hello("alice"), byteArrayOf(8), deadline, principal = null)
        val expired = table.open(bob, hello("bob"), byteArrayOf(9), deadline, principal = null)
        table.extend(alice, replaced, now + 60.seconds)
        assertEquals(deadline, table.take(alice, answering = null)?.deadline, "an older challenge does not move a newer one")
        table.extend(alice, taken, now + 60.seconds)
        now = deadline
        table.extend(bob, expired, now + 60.seconds)
        assertAll(
            { assertFalse(table.isCurrent(alice, taken), "taken") },
            { assertFalse(table.isCurrent(bob, expired), "expired") },
        )
    }

    /** Each way a challenge stops waiting for its proof ends the wait that keeps it open. */
    @Test
    fun awaitSettledReturnsOnceNoProofIsWaitedFor() = runTest {
        val ways = mapOf<String, (Long) -> Unit>(
            "taken" to { table.take(alice, answering = null) },
            "retired" to { table.retire(alice, it) },
            "dropped" to { table.drop(alice) },
            "dropped by the route watcher" to { table.dropOpenedBy(alice, table.mark()) },
            "replaced" to { table.open(alice, hello("alice"), byteArrayOf(2), now + 60.seconds, principal = null) },
            "expired and swept" to {
                now += 90.seconds
                table.open(bob, hello("bob"), byteArrayOf(3), now + 30.seconds, principal = null)
            },
        )
        for ((way, settle) in ways) {
            val generation = table.open(alice, hello("alice"), byteArrayOf(1), now + 30.seconds, principal = null)
            val waiting = launch { table.awaitSettled(alice, generation) }
            runCurrent()
            assertTrue(waiting.isActive, "waits before it is $way")
            settle(generation)
            runCurrent()
            assertTrue(waiting.isCompleted, way)
        }
    }

    private fun helloOf(key: DidKey = TEST_KEY_A, nonce: Byte = 1) = ByteArray(Hello.JOINER_NONCE_SIZE) { nonce }.let {
        KeyedHello(Hello(displayName = "alice", sessionId = "s", key = key, joinerNonce = it), key, it, ProtocolVersion.SUPPORTED)
    }

    @Test
    fun aHelloRepeatsOneWhoseProofWasTaken() {
        val link = Principal("account-alice")
        table.open(alice, helloOf(), byteArrayOf(1), now + 30.seconds, link)
        assertFalse(table.repeats(alice, helloOf(), link), "a challenge that waits for its proof may have been lost")

        assertNotNull(table.take(alice, answering = null))
        assertAll(
            { assertTrue(table.repeats(alice, helloOf(), link), "the same Hello") },
            { assertFalse(table.repeats(alice, helloOf(nonce = 2), link), "another nonce") },
            { assertFalse(table.repeats(alice, helloOf(key = TEST_KEY_B), link), "another key") },
            { assertFalse(table.repeats(alice, helloOf(), Principal("account-mallory")), "a link of somebody else's") },
            { assertFalse(table.repeats(alice, helloOf(), null), "a link nothing attests") },
            { assertFalse(table.repeats(bob, helloOf(), link), "another sender") },
        )
    }

    /** The decision in flight goes on as if the copy had not come: same generation, same deadline. */
    @Test
    fun aRepeatChangesNothingForTheDecision() {
        val deadline = now + 30.seconds
        val generation = table.open(alice, helloOf(), byteArrayOf(1), deadline, principal = null)
        table.take(alice, answering = null)
        now = deadline - 1.milliseconds
        assertTrue(table.repeats(alice, helloOf(), principal = null))
        assertTrue(table.isCurrent(alice, generation))
        now = deadline
        assertAll(
            { assertFalse(table.repeats(alice, helloOf(), principal = null), "nothing is being decided any more") },
            { assertFalse(table.retire(alice, generation)) },
        )
    }

    /**
     * The route watcher read a list without alice, she came back and repeated her Hello, and only then does the watcher act.
     * The copy was not challenged, so the entry is all she has (#3610). A departure read after the copy does end it.
     */
    @Test
    fun aRepeatOutlivesADepartureReadBeforeIt() {
        val generation = table.open(alice, helloOf(), byteArrayOf(1), now + 30.seconds, principal = null)
        table.take(alice, answering = null)
        val before = table.mark()
        assertTrue(table.repeats(alice, helloOf(), principal = null), "rig: a copy")
        table.dropOpenedBy(alice, before)
        assertTrue(table.isCurrent(alice, generation))

        table.dropOpenedBy(alice, table.mark())
        assertFalse(table.isCurrent(alice, generation))
    }
}
