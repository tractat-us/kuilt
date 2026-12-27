@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.testCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What a [Rendezvous.selfId] does inside `:kuilt-core`'s own looms, past what
 * `SeamConformanceSuite.chosenSelfIdIsHonouredAtBothEnds` can see: that suite weaves one host and
 * one joiner, so it cannot tell "one base per identity" from "the first id wins", and never
 * attaches a ply after the weave (#3954).
 */
class ChosenSelfIdTest {

    @Test
    fun aBlankChosenIdIsNoRendezvous() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { Rendezvous.New(Pattern("room"), ChosenHostId(PeerId(" "), ChosenHostId.OldClients.TellNothing)) } },
            { assertFailsWith<IllegalArgumentException> { Rendezvous.Existing(InMemoryTag("room"), selfId = PeerId("")) } },
        )
    }

    @Test
    fun aChosenIdAlreadyLiveOnTheMeshIsRefused() = runTest {
        val mesh = InMemoryLoom()
        mesh.weave(Rendezvous.New(Pattern("room"), ChosenHostId(PeerId("kp-a"), ChosenHostId.OldClients.TellNothing)))

        assertFailsWith<IllegalStateException> {
            mesh.weave(Rendezvous.Existing(InMemoryTag("room"), selfId = PeerId("kp-a")))
        }
    }

    @Test
    fun aMintedOrdinalSkipsAnIdAlreadyChosen() = runTest {
        val mesh = InMemoryLoom()
        val chosen = mesh.weave(Rendezvous.New(Pattern("room"), ChosenHostId(PeerId("peer-2"), ChosenHostId.OldClients.TellNothing)))
        val first = mesh.join(InMemoryTag("room"))
        val second = mesh.join(InMemoryTag("room"))

        assertAll(
            { assertEquals(PeerId("peer-2"), chosen.selfId) },
            { assertEquals(PeerId("peer-1"), first.selfId) },
            { assertEquals(PeerId("peer-3"), second.selfId, "the counter must not mint an id already live") },
        )
    }

    @Test
    fun aMuxClientLoomWeavesOneBasePerIdentity() = runTest(UnconfinedTestDispatcher()) {
        val mesh = InMemoryLoom()
        val server = mesh.host(Pattern("server"))
        val client = MuxClientLoom(
            base = mesh,
            baseRendezvous = Rendezvous.Existing(InMemoryTag("base")),
            scope = backgroundScope,
            nameOf = { "room" },
        )

        val asA = client.weave(Rendezvous.Existing(InMemoryTag("room"), selfId = PeerId("kp-a")))
        val asB = client.weave(Rendezvous.Existing(InMemoryTag("room"), selfId = PeerId("kp-b")))
        val asAAgain = client.weave(Rendezvous.Existing(InMemoryTag("room"), selfId = PeerId("kp-a")))

        assertAll(
            { assertEquals(PeerId("kp-a"), asA.selfId) },
            { assertEquals(PeerId("kp-b"), asB.selfId, "a second identity must not ride the first one's base") },
            { assertEquals(asA, asAAgain, "a second weave as one identity returns that identity's handle") },
            {
                assertEquals(
                    setOf(server.selfId, PeerId("kp-a"), PeerId("kp-b")),
                    mesh.peers.value,
                    "each identity is its own base on the mesh, and there is one each",
                )
            },
        )
    }

    /**
     * A hosting base woven as a chosen identity tells old clients nothing: a base is a link, never a
     * hub room (#3954, 5b). A weave choosing no id weaves the base rendezvous as it stands.
     */
    @Test
    fun aHostingMuxBaseWovenAsAChosenIdTellsOldClientsNothing() = runTest(UnconfinedTestDispatcher()) {
        val base = RecordingLoom()
        val client = MuxClientLoom(
            base = base,
            baseRendezvous = Rendezvous.New(Pattern("base")),
            scope = backgroundScope,
            nameOf = { "room" },
        )

        client.weave(Rendezvous.Existing(InMemoryTag("room")))
        client.weave(Rendezvous.Existing(InMemoryTag("room"), selfId = PeerId("kp-a")))

        assertEquals(
            listOf<Rendezvous>(
                Rendezvous.New(Pattern("base")),
                Rendezvous.New(Pattern("base"), ChosenHostId(PeerId("kp-a"), ChosenHostId.OldClients.TellNothing)),
            ),
            base.woven,
        )
    }

    /** A composite's plies are woven as ids derived from the host's, each keeping its word to old clients. */
    @Test
    fun aPlyKeepsTheHostsWordToOldClients() = runTest {
        val ply = RecordingLoom()
        val composite = CompositeLoom(MutableStateFlow(listOf(PlyId("a") to ply as Loom)), UnconfinedTestDispatcher(testScheduler))
        val refuse = ChosenHostId.OldClients.Refuse(byteArrayOf(1, 2, 3))

        composite.weave(Rendezvous.New(Pattern("room"), ChosenHostId(PeerId("kp-x"), refuse)))

        assertEquals(
            listOf<Rendezvous>(Rendezvous.New(Pattern("room"), ChosenHostId(PeerId("kp-x.a"), refuse))),
            ply.woven,
        )
    }

    /** A loom that records every rendezvous it weaves, then weaves it on a fresh in-memory mesh of its own. */
    private class RecordingLoom : Loom {
        val woven = mutableListOf<Rendezvous>()

        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam {
            woven += rendezvous
            return InMemoryLoom().weave(rendezvous)
        }
    }

    @Test
    fun closingAnIdentitysLastChannelClosesItsBase() = runTest(UnconfinedTestDispatcher()) {
        val mesh = InMemoryLoom()
        val server = mesh.host(Pattern("server"))
        val client = MuxClientLoom(
            base = mesh,
            baseRendezvous = Rendezvous.Existing(InMemoryTag("base")),
            scope = backgroundScope,
            nameOf = { rendezvous ->
                when (rendezvous) {
                    is Rendezvous.New -> rendezvous.pattern.sessionName
                    is Rendezvous.Existing -> rendezvous.tag.sessionName
                }
            },
        )
        client.weave(Rendezvous.Existing(InMemoryTag("room-1"), selfId = PeerId("kp-a")))
        val bInRoom1 = client.weave(Rendezvous.Existing(InMemoryTag("room-1"), selfId = PeerId("kp-b")))
        val bInRoom2 = client.weave(Rendezvous.Existing(InMemoryTag("room-2"), selfId = PeerId("kp-b")))
        val rig = mesh.peers.value

        bInRoom1.close()
        val afterOne = mesh.peers.value
        bInRoom2.close()

        assertAll(
            { assertEquals(setOf(server.selfId, PeerId("kp-a"), PeerId("kp-b")), rig, "rig: both bases are up") },
            { assertEquals(rig, afterOne, "kp-b still has a channel open, so its base stays") },
            {
                assertEquals(
                    setOf(server.selfId, PeerId("kp-a")),
                    mesh.peers.value,
                    "closing kp-b's last channel closes kp-b's base and leaves kp-a's",
                )
            },
        )
    }

    @Test
    fun aPlyAttachedAfterTheWeaveIsWovenAsTheDerivedId() = runTest {
        val first = InMemoryLoom()
        val late = InMemoryLoom()
        val desired = MutableStateFlow(listOf(PlyId("a") to first as Loom))
        val composite = CompositeLoom(desired, UnconfinedTestDispatcher(testScheduler))

        val seam = composite.weave(Rendezvous.New(Pattern("room"), ChosenHostId(PeerId("kp-x"), ChosenHostId.OldClients.TellNothing)))
        desired.value = listOf(PlyId("a") to first, PlyId("b") to late)
        late.peers.first { it.isNotEmpty() }

        assertAll(
            { assertEquals(PeerId("kp-x"), seam.selfId) },
            { assertEquals(setOf(PeerId("kp-x.a")), first.peers.value, "the initial ply weaves as <id>.<ply>") },
            { assertEquals(setOf(PeerId("kp-x.b")), late.peers.value, "a ply attached later weaves as <id>.<ply> too") },
        )
        seam.close()
    }
}
