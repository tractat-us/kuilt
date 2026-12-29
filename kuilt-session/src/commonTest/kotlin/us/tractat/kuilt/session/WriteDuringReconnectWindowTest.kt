@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.quilter.WriteTooLarge
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A member whose link dropped stays in the room's `peers` for its reconnect window, and the room has no limit to tell then.
 * So a `null` with somebody listed is no sign that every write fits (#4864). If [Quilter] took it for one, it would accept a
 * write here that the link does not carry when it is back, and nothing that this author writes afterwards would arrive.
 */
class WriteDuringReconnectWindowTest {

    @Test
    fun `a write that is too large is refused in the window and the ones around it arrive`() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val network = Network(this)
        val host = factory(network.server, device = 0)
            .host(Pattern(TABLE), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
        val guest = factory(network.client, device = 1).join(InMemoryTag(TABLE))
        val channels = mapOf("host" to host.channel("notes"), "guest" to guest.channel("notes"))
        val notes = channels.mapValues { (_, channel) -> notes(channel) }
        delay(2.seconds)
        channels.forEach { (name, channel) -> assertNotNull(channel.maxPayloadBytes, "rig: $name has a limit") }

        network.drop()
        delay(5.seconds)
        channels.forEach { (name, channel) ->
            assertAll(
                { assertEquals(2, channel.peers.value.size, "rig: $name still lists the other one") },
                { assertEquals(null, channel.maxPayloadBytes, "rig: $name has no limit to tell") },
            )
        }
        // The first makes Quilter ask for the limit, which is null now.
        notes.forEach { (name, it) -> it.write("$name in the window") }
        delay(1.seconds)
        notes.forEach { (name, it) -> assertFailsWith<WriteTooLarge>(name) { it.write("x".repeat(2 * LINK_LIMIT)) } }

        network.back()
        delay(20.seconds)
        channels.forEach { (name, channel) -> assertNotNull(channel.maxPayloadBytes, "rig: $name has its link again") }
        notes.forEach { (name, it) -> it.write("$name after it") }
        delay(5.minutes)

        val all = setOf("host in the window", "guest in the window", "host after it", "guest after it")
        assertAll(*notes.map { (name, it) -> { assertEquals(all, it.state.value.elements, name) } }.toTypedArray())
        guest.leave()
        host.leave()
    }

    /** A hub, and one guest whose link can be cut. It dials again by itself, and gets through once [back] was called. */
    private class Network(test: TestScope) {
        private val dispatcher = requireNotNull(test.coroutineContext[ContinuationInterceptor])
        private val source = InMemoryConnectionSource()
        private val memory = LinkMemory(PeerId("guest"))
        private var up = CompletableDeferred(Unit)
        private var seed = 1

        val server = MuxServerLoom(source, test.backgroundScope, PeerId("host"), RoomAuthorizer.AllowAll, dispatcher, Random(13))
        val client = MuxClientLoom(
            base = object : Loom {
                override fun capability(): TransportCapability = testCapability()

                override suspend fun weave(rendezvous: Rendezvous): Seam {
                    up.await()
                    val (serverEnd, clientEnd) = connectionPair(maxFrameBytes = LINK_LIMIT, enforcesFrameCeiling = true)
                    source.offer(serverEnd)
                    return peerMesh(memory, listOf(clientEnd), dispatcher, Random(seed++))
                }
            },
            baseRendezvous = Rendezvous.New(Pattern("base")),
            scope = test.backgroundScope,
            nameOf = { TABLE },
        )

        suspend fun drop() {
            up = CompletableDeferred()
            client.closeBase()
        }

        fun back() {
            up.complete(Unit)
        }
    }

    private fun Quilter<GSet<String>>.write(note: String) = apply(Patch(GSet.of(note)))

    private fun TestScope.factory(loom: Loom, device: Int) = SeamRoomFactory(
        loom = loom,
        scope = backgroundScope,
        clock = virtualClock(),
        deviceKeyStore = fakeKeyStore(device),
        actAs = { ActAs.Device },
        deviceId = { "device-$device" },
    )

    private fun TestScope.notes(seam: Seam) = Quilter(
        seam = seam,
        initial = GSet.empty(),
        valueSerializer = GSet.serializer(String.serializer()),
        scope = backgroundScope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(1),
    )

    private companion object {
        const val TABLE = "table"
        const val LINK_LIMIT = 4_000
    }
}
