@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryRoomFabric
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * A stored persona in two rooms on one hub, through one `MuxClientLoom`: over a hub link declared per
 * hub it presents one id in both, so the mux weaves one base for both (#4283). Over a link that is not,
 * the control, it presents two and the mux weaves two.
 */
class PerHubPersonaRoomsTest {
    private val clock = { Instant.fromEpochMilliseconds(0L) }
    private val open get() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    private fun TestScope.fabric(): InMemoryRoomFabric {
        val dispatcher = requireNotNull(coroutineContext[ContinuationInterceptor]) { "no dispatcher in the test context" }
        return InMemoryRoomFabric(backgroundScope, dispatcher, random = Random(0L))
    }

    /** One hub link per weave, counted, as a hub link loom dials one socket per weave. */
    private class Link(private val fabric: InMemoryRoomFabric) : Loom {
        var weaves = 0
            private set
        private var seed = 1L

        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            weaves++
            return fabric.clientSeam(rendezvous.selfId ?: PeerId("device"), Random(seed++))
        }
    }

    private fun TestScope.mux(base: Loom): MuxClientLoom =
        MuxClientLoom(base, Rendezvous.Existing(InMemoryTag("hub")), backgroundScope) { rv ->
            when (rv) {
                is Rendezvous.New -> rv.pattern.sessionName
                is Rendezvous.Existing -> rv.tag.sessionName
            }
        }

    private fun TestScope.pump() {
        repeat(100) {
            runCurrent()
            advanceTimeBy(50.milliseconds)
        }
        runCurrent()
    }

    /** Two rooms on one per-hub link as one persona: one id, one base, both admitted. */
    @Test
    fun twoRoomsOnOneHubAsOnePersonaShareOneIdAndOneBase() = runTest {
        val fabric = fabric()
        val hosts = listOf("table-a", "table-b").map {
            SeamHostRoomFactory(fabric.serverLoom, backgroundScope, clock, fakeKeyStore(1), actAs = { ActAs.Device }).host(Pattern(it), admission = open)
        }
        val store = fakeKeyStore(2)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val me = ActAs.Persona(personas.mint(Random(5)), personas)
        val link = Link(fabric)
        val factory = SeamRoomFactory(mux(PerHubLoom(link, "hub-1")), backgroundScope, clock, store, actAs = { me }, deviceId = { "the-phone" })

        val a = factory.join(InMemoryTag("table-a"))
        val b = factory.join(InMemoryTag("table-b"))
        pump()

        assertAll(
            { assertEquals(listOf(listOf(a.selfId), listOf(b.selfId)), hosts.map { host -> host.roster.value.map { it.id } }, "rig: each host admitted its room's member") },
            { assertEquals(a.selfId, b.selfId, "one persona, one hub, one id") },
            { assertEquals(1, link.weaves, "one base carries both rooms") },
        )
        a.leave()
        b.leave()
        hosts.forEach { it.leave() }
    }

    /** The control: the same persona over a link that is not per hub presents two ids, on two bases. */
    @Test
    fun overALinkNotPerHubThePersonaPresentsAnIdPerRoom() = runTest {
        val fabric = fabric()
        val hosts = listOf("table-a", "table-b").map {
            SeamHostRoomFactory(fabric.serverLoom, backgroundScope, clock, fakeKeyStore(1), actAs = { ActAs.Device }).host(Pattern(it), admission = open)
        }
        val store = fakeKeyStore(3)
        val personas = PersonaStore.open(InMemoryDurableStore(), store, store.keyScheme)
        val me = ActAs.Persona(personas.mint(Random(6)), personas)
        val link = Link(fabric)
        val factory = SeamRoomFactory(mux(link), backgroundScope, clock, store, actAs = { me }, deviceId = { "the-phone" })

        val a = factory.join(InMemoryTag("table-a"))
        val b = factory.join(InMemoryTag("table-b"))
        pump()

        assertAll(
            { assertEquals(listOf(listOf(a.selfId), listOf(b.selfId)), hosts.map { host -> host.roster.value.map { it.id } }, "rig: each host admitted its room's member") },
            { assertNotEquals(a.selfId, b.selfId, "per room, two ids") },
            { assertEquals(2, link.weaves, "two bases") },
        )
        a.leave()
        b.leave()
        hosts.forEach { it.leave() }
    }
}
