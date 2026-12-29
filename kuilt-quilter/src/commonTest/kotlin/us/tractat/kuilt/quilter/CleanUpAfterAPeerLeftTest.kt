package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.Fugue
import us.tractat.kuilt.crdt.MovableTree
import us.tractat.kuilt.crdt.MovableTree.Companion.ROOT_ID
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.VersionVector
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * The clean-up of a shared log after a phone has left it for good (#4829), and after it is back.
 *
 * The host and a second member clean up as they go. The phone is evicted in between.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)
abstract class CleanUpAfterAPeerLeftTest<S : Quilted<S>> {

    protected abstract val empty: S
    protected abstract val serializer: KSerializer<S>

    /** The delta that adds [text] at the end, or as a node. */
    protected abstract fun add(s: S, by: ReplicaId, text: String): S

    /** A delta that changes the first element, so that a clean-up has something to collect. */
    protected abstract fun leaveRemains(s: S, by: ReplicaId): S
    protected abstract fun cleanUp(q: Quilter<S>, scope: CoroutineScope)

    /** What a clean-up that every member is ready for would still collect in [s]. */
    protected abstract fun remains(s: S): Int
    protected abstract fun read(s: S): Any

    private val phoneId = PeerId("phone")

    private fun TestScope.member(seam: Seam, replica: ReplicaId, initial: S = empty): Quilter<S> = Quilter(
        seam = seam,
        initial = initial,
        valueSerializer = serializer,
        scope = backgroundScope,
        replica = replica,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(replica.value.hashCode()),
    ).also { cleanUp(it, backgroundScope) }

    private fun Quilter<S>.add(text: String) = mutate { Patch(add(it, replica, text)) }
    private fun Quilter<S>.leaveRemains() = mutate { Patch(leaveRemains(it, replica)) }
    private suspend fun InMemoryLoom.phone(run: Int): Seam = weave(Rendezvous.Existing(InMemoryTag("run-$run"), selfId = phoneId))
    private fun TestScope.pass(minutes: Int) = testScheduler.advanceTimeBy(minutes.minutes)

    /** 20 kB a second, one frame after the other. */
    private class SlowLink(private val delegate: Seam) : Seam by delegate {
        private val turn = Mutex()
        override suspend fun broadcast(payload: ByteArray) = turn.withLock {
            delay((payload.size / 20L).milliseconds)
            delegate.broadcast(payload)
        }
    }

    @Test
    fun `a write that only a phone counted does not hold the clean-up up`() = runTest {
        val loom = InMemoryLoom()
        val host = member(loom.host(Pattern("room")), ReplicaId("host"))
        host.add("first")
        host.add("second")
        val link = SlowLink(loom.phone(1))
        val phone = member(link, ReplicaId("phone-1"))
        pass(minutes = 2)
        repeat(12) {
            phone.add("$it".padEnd(20_000, 'x'))
            testScheduler.advanceTimeBy(100.milliseconds)
        }
        fun toldOfMore() = host.cutFrontier.value.frontierMax[phone.replica] > host.deliveredLocal.value[phone.replica]
        repeat(50) { if (!toldOfMore()) testScheduler.advanceTimeBy(100.milliseconds) }
        assertTrue(toldOfMore(), "the fixture: the phone told of more than arrived")
        phone.close()
        link.close()

        pass(minutes = 10) // the phone is evicted
        host.leaveRemains()
        pass(minutes = 1)

        assertEquals(0, remains(host.state.value))
    }

    @Test
    fun `a phone that comes back with its state brings nothing back`() = returns(withState = true)

    @Test
    fun `a phone that comes back empty brings nothing back`() = returns(withState = false)

    private fun returns(withState: Boolean) = runTest {
        val loom = InMemoryLoom()
        val host = member(loom.host(Pattern("room")), ReplicaId("host"))
        val other = member(loom.join(InMemoryTag("other")), ReplicaId("other"))
        host.add("first")
        host.add("second")
        val firstSeam = loom.phone(1)
        val before = member(firstSeam, ReplicaId("phone-1"))
        pass(minutes = 2)
        before.add("from the phone")
        pass(minutes = 1)
        val stored = before.state.value
        assertEquals(read(host.state.value), read(stored), "the fixture: the phone has everything")
        before.close()
        firstSeam.close()

        pass(minutes = 10) // the phone is evicted, and the members clean up without it
        host.leaveRemains()
        pass(minutes = 1)
        assertEquals(0, remains(host.state.value), "the fixture: cleaned up")

        // What the phone did alone, beside what is collected by now, and to the same element.
        val alone = stored.piece(add(stored, before.replica, "alone")).let { it.piece(leaveRemains(it, before.replica)) }
        val expected = if (withState) host.state.value.piece(alone) else host.state.value
        val back = if (withState) member(loom.phone(2), before.replica, alone) else member(loom.phone(2), ReplicaId("phone-2"))
        pass(minutes = 5)

        for (copy in listOf(host, other, back)) {
            assertEquals(read(expected), read(copy.state.value), "$withState, ${copy.replica}")
            assertEquals(0, remains(copy.state.value), "$withState, ${copy.replica}: all of it is collected")
        }
        assertEquals(host.state.value, back.state.value)
    }

    protected companion object {
        fun all(s: Quilted<*>): VersionVector = VersionVector.contiguous(s.causalDots(), s.causalFloor())
    }
}

class RgaCleanUpAfterAPeerLeftTest : CleanUpAfterAPeerLeftTest<Rga<String>>() {
    override val empty: Rga<String> = Rga.empty()
    override val serializer: KSerializer<Rga<String>> = Rga.wireSerializer(String.serializer())
    override fun add(s: Rga<String>, by: ReplicaId, text: String): Rga<String> = empty.apply(s.insertAt(by, s.size, text).second)
    override fun leaveRemains(s: Rga<String>, by: ReplicaId): Rga<String> = empty.apply(checkNotNull(s.removeAt(0)).second)
    override fun cleanUp(q: Quilter<Rga<String>>, scope: CoroutineScope) {
        RgaGcCoordinator(q.state, q.cutFrontier, q::apply, scope = scope)
    }
    override fun remains(s: Rga<String>): Int = s.compact(all(s))?.second?.positions?.size ?: 0
    override fun read(s: Rga<String>): Any = s.toList()
}

class FugueCleanUpAfterAPeerLeftTest : CleanUpAfterAPeerLeftTest<Fugue<String>>() {
    override val empty: Fugue<String> = Fugue.empty()
    override val serializer: KSerializer<Fugue<String>> = Fugue.wireSerializer(String.serializer())
    override fun add(s: Fugue<String>, by: ReplicaId, text: String): Fugue<String> = empty.apply(s.insertAt(by, s.size, text).second)
    override fun leaveRemains(s: Fugue<String>, by: ReplicaId): Fugue<String> = empty.apply(checkNotNull(s.removeAt(0)).second)
    override fun cleanUp(q: Quilter<Fugue<String>>, scope: CoroutineScope) {
        FugueGcCoordinator(q.state, q.cutFrontier, q::apply, scope)
    }
    override fun remains(s: Fugue<String>): Int = s.compact(all(s))?.second?.positions?.size ?: 0
    override fun read(s: Fugue<String>): Any = s.toList()
}

/** The remains of a node are the places where it stood before. */
class MovableTreeCleanUpAfterAPeerLeftTest : CleanUpAfterAPeerLeftTest<MovableTree<String>>() {
    private var time = 0L
    override val empty: MovableTree<String> = MovableTree.empty()
    override val serializer: KSerializer<MovableTree<String>> = MovableTree.serializer(String.serializer())
    override fun add(s: MovableTree<String>, by: ReplicaId, text: String): MovableTree<String> =
        s.addNode(by, ++time, ROOT_ID, text).patch.delta
    override fun leaveRemains(s: MovableTree<String>, by: ReplicaId): MovableTree<String> {
        val nodes = nodesUnder(ROOT_ID, s)
        val (first, second) = nodes.first { it.startsWith("first:") } to nodes.first { it.startsWith("second:") }
        val (one, there) = s.move(by, ++time, first, second)
        val (two, back) = one.move(by, ++time, first, ROOT_ID)
        val (_, again) = two.move(by, ++time, first, second)
        return there.delta.piece(back.delta).piece(again.delta)
    }
    override fun cleanUp(q: Quilter<MovableTree<String>>, scope: CoroutineScope) {
        MovableTreeGcCoordinator(q.state, q.cutFrontier, q.deliveredLocal, q::apply, scope)
    }
    override fun remains(s: MovableTree<String>): Int = all(s).let { s.compact(it, it, it) }?.second?.droppedDots?.size ?: 0
    override fun read(s: MovableTree<String>): Any = nodesUnder(ROOT_ID, s).associateWith(s::parentOf)
    private fun nodesUnder(node: String, s: MovableTree<String>): List<String> =
        s.childrenOf(node).sorted().flatMap { listOf(it) + nodesUnder(it, s) }
}
