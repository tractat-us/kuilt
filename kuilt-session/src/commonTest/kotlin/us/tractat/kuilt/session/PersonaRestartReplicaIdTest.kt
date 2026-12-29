@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ORSet
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * A phone that acts as a persona has the same peer id each time its app starts. If it comes back with nothing stored, and writes
 * before the room's data has arrived, that write and the ones from before the restart all have to stand (#4821).
 */
class PersonaRestartReplicaIdTest {

    @Test
    fun `a set keeps what a restarted persona adds first`() = runTest {
        val (host, phone) = restarted(
            ORSet.empty(),
            ORSet.serializer(String.serializer()),
            before = { list -> listOf("milk", "bread").forEach { item -> list.mutate { it.add(list.replica, item) } } },
            after = { list -> list.mutate { it.add(list.replica, "eggs") } },
        )
        assertAll(
            { assertEquals(setOf("milk", "bread", "eggs"), host.elements, "at the host") },
            { assertEquals(setOf("milk", "bread", "eggs"), phone.elements, "on the phone") },
        )
    }

    @Test
    fun `a counter counts what a restarted persona adds first`() = runTest {
        val (host, phone) = restarted(
            GCounter.ZERO,
            GCounter.serializer(),
            before = { tally -> tally.mutate { it.inc(tally.replica, 5L) } },
            after = { tally -> tally.mutate { it.inc(tally.replica, 2L) } },
        )
        assertAll(
            { assertEquals(7L, host.value, "at the host") },
            { assertEquals(7L, phone.value, "on the phone") },
        )
    }

    /** What the host and the phone hold ten minutes after the phone's app was started again and wrote at once. */
    private suspend fun <S : Quilted<S>> TestScope.restarted(
        initial: S,
        serializer: KSerializer<S>,
        before: (Quilter<S>) -> Unit,
        after: (Quilter<S>) -> Unit,
    ): Pair<S, S> {
        val fabric = InMemoryRoomFabric(backgroundScope, requireNotNull(coroutineContext[ContinuationInterceptor]), random = Random(0L))
        val clock = { kotlin.time.Instant.fromEpochMilliseconds(0L) }
        val hostRoom = SeamHostRoomFactory(fabric.serverLoom, backgroundScope, clock, fakeKeyStore(1), actAs = { ActAs.Device })
            .host(Pattern("table"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        val atHost = replicator(hostRoom, initial, serializer, seed = 1)

        // What a phone keeps when its app is started again: its keys and its persona, and here no data.
        val keys = fakeKeyStore(2)
        val medium = InMemoryDurableStore()
        val minted = PersonaStore.open(medium, keys, keys.keyScheme).mint(Random(3))
        suspend fun appStarts(loom: Loom): Room {
            val personas = PersonaStore.open(medium, keys, keys.keyScheme)
            val me = ActAs.Persona(personas.personas().single { it.id == minted.id }, personas)
            return SeamRoomFactory(loom, backgroundScope, clock, keys, actAs = { me }, deviceId = { "phone" })
                .join(InMemoryTag("table"), memberName = "Ann")
        }

        val firstRun = appStarts(fabric.clientLoom(PeerId("run-1"), Random(4)))
        val written = replicator(firstRun, initial, serializer, seed = 5)
        hostRoom.roster.first { it.size == 1 }
        before(written)
        testScheduler.advanceTimeBy(1.minutes)
        assertEquals(written.state.value, atHost.state.value, "rig: the host has what was written before the restart")
        written.close()
        firstRun.leave()
        testScheduler.advanceTimeBy(1.minutes)

        val secondRun = appStarts(fabric.clientLoom(PeerId("run-2"), Random(6)))
        assertEquals(firstRun.selfId, secondRun.selfId, "rig: the persona has the same peer id again")
        val onPhone = replicator(secondRun, initial, serializer, seed = 7)
        after(onPhone)
        testScheduler.advanceTimeBy(10.minutes)
        return atHost.state.value to onPhone.state.value
    }

    private fun <S : Quilted<S>> TestScope.replicator(room: Room, initial: S, serializer: KSerializer<S>, seed: Int): Quilter<S> = RoomReplicator(
        room = room,
        id = "list",
        initial = initial,
        stateSerializer = serializer,
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed),
    )
}
