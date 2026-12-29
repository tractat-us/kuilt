@file:OptIn(ExperimentalSerializationApi::class, ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.ElementGoneException
import us.tractat.kuilt.crdt.JsonContent
import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.JsonPath
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * One document on several devices, over a real [Quilter]: messages are lost, doubled and mixed up, people join late, and one goes
 * away and comes back with what they had stored. `:kuilt-crdt` plays every short history without a [Quilter] (#3126).
 */
class QuilterJsonCrdtTest {
    private val poll = JsonPath("poll")
    private val votes = poll / "votes"

    /** A device in the room. */
    private inner class Device(val name: String, val seam: ChaosSeam, stored: JsonCrdt, scope: TestScope) {
        val id = ReplicaId(name)
        val quilter = Quilter(
            seam = seam,
            initial = stored,
            valueSerializer = JsonCrdt.serializer(),
            scope = scope.backgroundScope,
            replica = id,
            config = QuilterConfig(expectVirtualTime = true),
            clock = { scope.testScheduler.currentTime },
            random = Random(name.hashCode()),
        )
        val doc: JsonCrdt get() = quilter.state.value
        val bytes: String get() = Cbor.encodeToByteArray(JsonCrdt.serializer(), doc).toHexString()

        /** A list that nobody else writes, so what has to be in it is known. */
        val diary = JsonPath("diaries") / name
        var written = 0

        fun write() = quilter.mutate { it.edit(id) { insert(diary, elements(diary).lastOrNull(), JsonContent.Value(++written)) } }
    }

    private inner class Room(private val scope: TestScope, private val chaos: ChaosConfig) {
        private val loom = InMemoryLoom()
        private var joined = 0
        val devices = mutableListOf<Device>()

        suspend fun join(name: String, stored: JsonCrdt = JsonCrdt.empty()): Device {
            val seam: Seam = if (joined++ == 0) loom.host(Pattern("doc")) else loom.join(InMemoryTag("$name$joined"))
            return Device(name, ChaosSeam(seam, chaos, scope.backgroundScope, seed = joined.toLong()), stored, scope).also { devices += it }
        }

        /**
         * Lets everything arrive. A lost message shows only when a later one comes, so each device writes a few more. A device
         * asks for a lost one again after half a minute at the earliest, so that has to pass.
         */
        suspend fun settle() = repeat(4) { round ->
            scope.testScheduler.advanceTimeBy(40_000)
            devices.forEach { it.seam.dropsBroadcasts = round < 2 }
            devices.forEach { it.seam.flushReorderBuffer() }
            devices.forEach { it.write() }
            devices.forEach { it.seam.flushReorderBuffer() }
            scope.advanceUntilIdle()
        }
    }

    /** The first case of #3126. Ann starts the poll again with a vote of 5, while Bob votes 4 in the old one. Carol comes later. */
    @Test
    fun aVoteOnARestartedPollReachesEverybody() = runTest(UnconfinedTestDispatcher()) {
        var apart = false
        val room = Room(this, ChaosConfig(partitioned = { apart }))
        val ann = room.join("Ann")
        val bob = room.join("Bob")
        ann.quilter.mutate { it.edit(ann.id) { set(votes, JsonContent.Value(3)) } }
        advanceUntilIdle()
        val seenByBob = bob.doc[votes]
        apart = true
        ann.quilter.mutate { it.edit(ann.id) { remove(poll) } }
        ann.quilter.mutate { it.edit(ann.id) { set(votes, JsonContent.Value(5)) } }
        bob.quilter.mutate { it.edit(bob.id) { set(votes, JsonContent.Value(4)) } }
        advanceUntilIdle()
        apart = false
        room.settle()
        val carol = room.join("Carol")
        room.settle()
        val both = JsonContent.Object("votes" to JsonContent.Value(setOf(4, 5).flatMapTo(mutableSetOf()) { JsonContent.Value(it).candidates }))
        assertAll(
            { assertEquals(JsonContent.Value(3), seenByBob, "Bob has to have seen the old vote") },
            { assertEquals(List(3) { both }, listOf(ann, bob, carol).map { it.doc["poll"] }) },
            { assertEquals(1, room.devices.map { it.bytes }.toSet().size, "all have the same bytes") },
        )
    }

    /**
     * Everybody changes one poll and one list, and removes both now and then. Two join while that goes on, and Bob goes away and
     * comes back with what he had stored. In the end all have the same bytes, and nobody's diary misses a line.
     */
    @Test
    fun aBusyDocumentWithLateJoinersEndsTheSameForAll() = runTest(UnconfinedTestDispatcher()) {
        val removals = (1..6).sumOf { seed -> busyRoom(seed) }
        assertTrue(removals > 20, "only $removals removals")
    }

    private suspend fun TestScope.busyRoom(seed: Int): Int {
        val random = Random(seed)
        val room = Room(this, ChaosConfig(dropProbability = 0.2, duplicateProbability = 0.2, reorderWindow = 3))
        room.join("Ann")
        val bob = room.join("Bob")
        room.join("Carol")
        var removals = 0
        fun edits(count: Int) = repeat(count) {
            val device = room.devices[random.nextInt(room.devices.size)]
            if (random.nextInt(3) == 0) device.write() else if (device.edits(random)) removals++
            if (random.nextInt(4) == 0) testScheduler.advanceTimeBy(random.nextLong(1, 400))
        }
        edits(25)
        room.join("Dan")
        edits(25)

        // Bob's app stops, and what he has not sent yet is only in his store.
        val stored = Cbor.encodeToByteArray(JsonCrdt.serializer(), bob.doc)
        bob.quilter.close()
        bob.seam.close()
        room.devices -= bob
        edits(20)
        room.join("Eve")
        val back = room.join("Bob", Cbor.decodeFromByteArray(JsonCrdt.serializer(), stored)).also { it.written = bob.written }
        edits(25)
        room.settle()
        assertAll(
            { assertEquals(1, room.devices.map { it.bytes }.toSet().size, "seed $seed: all have the same bytes") },
            { assertTrue(back.written > bob.written, "seed $seed: Bob wrote after he came back") },
            *room.devices.map { device ->
                { assertEquals(JsonContent.List((1..device.written).map { JsonContent.Value(it) }), room.devices.first().doc[device.diary], "seed $seed: ${device.name}") }
            }.toTypedArray(),
        )
        return removals
    }

    /** One change to what all share. Says whether it was a removal of something. */
    private fun Device.edits(random: Random): Boolean {
        val list = poll / "venues"
        val venue = doc.elements(list).let { if (it.isEmpty()) null else it[random.nextInt(it.size)] }
        val value = JsonContent.Value(random.nextInt(1000))
        val before = doc
        when (random.nextInt(8)) {
            0 -> quilter.mutate { it.edit(id) { remove(poll) } }
            1 -> venue?.let { gone -> quilter.mutate { it.edit(id) { remove(list / gone) } } }
            2 -> venue?.let { place -> quilter.mutate { it.edit(id) { set(list / place / "price", value) } } }
            3, 4 -> quilter.mutate { it.edit(id) { insert(list, venue, JsonContent.Object("name" to value)) } }
            5 -> quilter.mutate { it.edit(id) { set(poll, JsonContent.Object("votes" to value)) } }
            else -> quilter.mutate { it.edit(id) { set(votes / name, value) } }
        }
        return doc[poll] == null && before[poll] != null || doc.elements(list).size < before.elements(list).size
    }

    /** Ann's remove arrives before Bob's tap. His write is refused, nothing is sent, and he can go on. */
    @Test
    fun aRefusedWriteLeavesTheQuilterAsItWas() = runTest(UnconfinedTestDispatcher()) {
        val room = Room(this, ChaosConfig())
        val ann = room.join("Ann")
        val bob = room.join("Bob")
        val venues = JsonPath("venues")
        ann.quilter.mutate { it.edit(ann.id) { set(venues, JsonContent.List(JsonContent.Value("bar"), JsonContent.Value("park"))) } }
        advanceUntilIdle()
        val bar = bob.doc.elements(venues).first()
        ann.quilter.mutate { it.edit(ann.id) { remove(venues / bar) } }
        advanceUntilIdle()
        val before = bob.doc
        assertFailsWith<ElementGoneException> { bob.quilter.mutate { it.edit(bob.id) { set(venues / bar, JsonContent.Value("pub")) } } }
        val after = bob.doc
        bob.quilter.mutate { it.edit(bob.id) { insert(venues, bar, JsonContent.Value("pub")) } }
        advanceUntilIdle()
        assertAll(
            { assertEquals(before, after) },
            { assertEquals(JsonContent.List(JsonContent.Value("pub"), JsonContent.Value("park")), ann.doc["venues"]) },
            { assertEquals(ann.bytes, bob.bytes) },
        )
    }

    /** Bob never sees the new name with the old price, also for a moment. */
    @Test
    fun oneEditArrivesAsOneChange() = runTest(UnconfinedTestDispatcher()) {
        val room = Room(this, ChaosConfig())
        val ann = room.join("Ann")
        val bob = room.join("Bob")
        val name = JsonPath("name")
        val price = JsonPath("price")
        val seen = mutableListOf<JsonContent.Object>()
        backgroundScope.launch { bob.quilter.state.collect { seen += it.content } }
        fun write(called: String, costs: Int) = ann.quilter.mutate {
            it.edit(ann.id) {
                set(name, JsonContent.Value(called))
                set(price, JsonContent.Value(costs))
            }
        }
        write("bar", 40)
        advanceUntilIdle()
        write("pub", 30)
        advanceUntilIdle()
        fun both(called: String, costs: Int) = JsonContent.Object("name" to JsonContent.Value(called), "price" to JsonContent.Value(costs))
        assertEquals(listOf(JsonContent.Object(), both("bar", 40), both("pub", 30)), seen)
    }
}
