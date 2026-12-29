@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, QuilterInternalApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** A write that the connection cannot carry is refused with nothing changed (#3144). Before, it was kept here, and it held up every later one. */
class QuilterTooLargeWriteTest {

    @Test
    fun `a write over the limit is refused and the next one arrives`() = runTest {
        val loom = InMemoryLoom()
        val ann = quilter(LimitedSeam(loom.host(Pattern("notes")), LIMIT), ORSet.empty(), ORSet.serializer(String.serializer()))
        val bob = quilter(LimitedSeam(loom.join(InMemoryTag("bob")), LIMIT), ORSet.empty(), ORSet.serializer(String.serializer()))
        testScheduler.advanceTimeBy(1.minutes)
        ann.mutate { it.add(ann.replica, "before") }

        val refused = assertFailsWith<WriteTooLarge> { ann.mutate { it.add(ann.replica, "x".repeat(LIMIT)) } }
        val stateAfter = ann.state.value.elements
        ann.mutate { it.add(ann.replica, "after") }
        testScheduler.advanceTimeBy(1.minutes)

        assertAll(
            { assertEquals(LIMIT, refused.limitBytes) },
            { assertTrue(refused.frameBytes in LIMIT + 1..LIMIT + 300, "${refused.frameBytes}") },
            { assertTrue("${refused.frameBytes} bytes" in refused.message.orEmpty() && "$LIMIT at most" in refused.message.orEmpty(), refused.message) },
            { assertEquals(setOf("before"), stateAfter) },
            { assertEquals(setOf("before", "after"), ann.state.value.elements) },
            { assertEquals(setOf("before", "after"), bob.state.value.elements) },
        )
    }

    @Test
    fun `every way to write is refused and leaves no trace`() = runTest {
        val large = Patch(GSet.of("x".repeat(LIMIT)))
        val writes = mapOf<String, (Quilter<GSet<String>>) -> Unit>(
            "apply" to { it.apply(large) },
            "applyIfOpen" to { it.applyIfOpen(large) },
            "mutate" to { q -> q.mutate { large } },
            "mutateOrSkip" to { q -> q.mutateOrSkip { large } },
            "writeWithoutPublishing" to { q -> q.writeWithoutPublishing { q.mutate { large } } },
        )
        for ((name, write) in writes) {
            val seam = LimitedSeam(roomOfTwo(), LIMIT)
            val notes = notes(seam)
            runCurrent()
            val sentBefore = seam.broadcasts.size
            assertFailsWith<WriteTooLarge>(name) { write(notes) }
            runCurrent()
            assertAll(
                { assertEquals(emptySet(), notes.state.value.elements, name) },
                { assertEquals(sentBefore, seam.broadcasts.size, name) },
                { assertEquals(emptySet(), notes.pendingDeltasForTest.keys, name) },
            )
        }
    }

    /** The number of a write is in its message, and takes more bytes as it grows. No write that was accepted may outgrow the limit. */
    @Test
    fun `a write of exactly the limit is carried and one byte more is refused`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val seam = LimitedSeam(roomOfTwo(), LIMIT)
        val notes = notes(WaitingSeam(seam, gate))
        runCurrent()
        repeat(300) { n ->
            val padding = generateSequence(LIMIT) { it - 1 }.first { size ->
                runCatchingCancellable { notes.apply(noteOf(n, size)) }.onFailure { assertTrue(it is WriteTooLarge, "$it") }.isSuccess
            }
            if (n == 0) assertFailsWith<WriteTooLarge> { notes.apply(noteOf(1_000, padding + 1)) }
        }
        val held = notes.heldForTest.size
        gate.complete(Unit)
        runCurrent()
        assertAll(
            { assertTrue(held > 100, "rig: $held writes were held, so each got its number later") },
            { assertEquals(300, notes.state.value.elements.size) },
            { assertEquals(LIMIT, seam.broadcasts.max(), "the largest message") },
        )
    }

    /** A mesh with nobody on it has no limit yet. */
    @Test
    fun `the limit counts from the moment a peer brings one`() = runTest {
        val fake = FakeSeam(selfId = SELF, initialPeers = setOf(SELF))
        val seam = LimitedSeam(fake, null)
        val notes = notes(seam)
        runCurrent()
        notes.apply(noteOf(1, 2 * LIMIT))
        runCurrent()
        seam.maxPayloadBytes = LIMIT
        fake.addPeer(PEER)
        runCurrent()
        assertFailsWith<WriteTooLarge> { notes.apply(noteOf(2, LIMIT)) }
        seam.maxPayloadBytes = 2 * LIMIT
        fake.removePeer(PEER)
        runCurrent()
        notes.apply(noteOf(2, LIMIT))
    }

    /** A mesh has no limit to tell without a link, and the peer most likely comes back with the one it had. */
    @Test
    fun `the last limit stays while nobody is there and also while a peer brings none`() = runTest {
        val fake = roomOfTwo()
        val seam = LimitedSeam(fake, LIMIT)
        val notes = notes(seam)
        runCurrent()
        fun refuses(name: String) {
            assertFailsWith<WriteTooLarge>(name) { notes.apply(noteOf(1, LIMIT)) }
            runCurrent()
            notes.apply(Patch(GSet.of(name)))
            runCurrent()
        }
        refuses("before")
        seam.maxPayloadBytes = null
        fake.removePeer(PEER)
        runCurrent()
        refuses("away")
        fake.addPeer(PEER)
        runCurrent()
        refuses("back")
        seam.maxPayloadBytes = 2 * LIMIT
        runCurrent()
        refuses("one refusal")
        notes.apply(noteOf(1, LIMIT))
    }

    /**
     * Writes wait behind a send that hangs. With nobody there, the seam has no limit yet. If that counted as "no limit",
     * they would be joined to one that the first peer's link does not carry.
     */
    @Test
    fun `writes from before the first peer are not joined over the limit that it brings`() = runTest {
        val fake = FakeSeam(selfId = SELF, initialPeers = setOf(SELF))
        val seam = LimitedSeam(fake, null)
        val gate = CompletableDeferred<Unit>()
        val notes = notes(WaitingSeam(seam, gate))
        runCurrent()
        repeat(20) { n -> notes.apply(noteOf(n, LIMIT / 4)) }
        runCurrent()
        val held = notes.heldForTest.size
        seam.maxPayloadBytes = LIMIT
        fake.addPeer(PEER)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertAll(
            { assertTrue(held > 5, "rig: $held writes were held") },
            { assertTrue(seam.broadcasts.max() <= LIMIT, "the largest message: ${seam.broadcasts.max()}") },
            { assertTrue(seam.broadcasts.size < 20, "rig: they are joined up to the limit") },
        )
    }

    /** A bonded link can come or go under a peer that stays. */
    @Test
    fun `a limit that rose while nobody came or went is seen after one refusal`() = runTest {
        val seam = LimitedSeam(roomOfTwo(), LIMIT)
        val notes = notes(seam)
        runCurrent()
        seam.maxPayloadBytes = 2 * LIMIT
        assertFailsWith<WriteTooLarge> { notes.apply(noteOf(1, LIMIT)) }
        runCurrent()
        notes.apply(noteOf(1, LIMIT))
    }

    @Test
    fun `a write right after the start knows the limit`() = runTest {
        assertFailsWith<WriteTooLarge> { notes(LimitedSeam(roomOfTwo(), LIMIT)).apply(noteOf(1, LIMIT)) }
    }

    /** A mesh holds its own lock to answer, and while it tells of a peer. A writer that asked could wait for ever. */
    @Test
    fun `the limit is never read under the lock nor by the writer`() = runTest {
        var writing = false
        val badReads = mutableListOf<String>()
        lateinit var notes: Quilter<GSet<String>>
        var ready = false
        val room = roomOfTwo()
        val seam = object : Seam by room {
            override val maxPayloadBytes: Int get() {
                if (writing) badReads += "by the writer"
                if (ready && notes.isLockHeldByThisThread()) badReads += "under the lock"
                return LIMIT
            }
        }
        notes = notes(seam)
        ready = true
        runCurrent()
        writing = true
        notes.apply(noteOf(1, 10))
        assertFailsWith<WriteTooLarge> { notes.apply(noteOf(2, LIMIT)) }
        writing = false
        runCurrent()
        assertEquals(emptyList(), badReads)
    }

    private fun noteOf(n: Int, size: Int) = Patch(GSet.of("$n-".padEnd(size, 'x')))

    private fun roomOfTwo() = FakeSeam(selfId = SELF, initialPeers = setOf(SELF, PEER))

    private fun TestScope.notes(seam: Seam) = quilter(seam, GSet.empty(), GSet.serializer(String.serializer()))

    private fun <S : Quilted<S>> TestScope.quilter(seam: Seam, initial: S, serializer: KSerializer<S>) = Quilter(
        seam = seam,
        initial = initial,
        valueSerializer = serializer,
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(1),
    )

    private class WaitingSeam(private val inner: Seam, private val gate: CompletableDeferred<Unit>) : Seam by inner {
        override suspend fun broadcast(payload: ByteArray) {
            gate.await()
            inner.broadcast(payload)
        }
    }

    private companion object {
        const val LIMIT = 1_000
        val SELF = PeerId("ann")
        val PEER = PeerId("bob")
    }
}
