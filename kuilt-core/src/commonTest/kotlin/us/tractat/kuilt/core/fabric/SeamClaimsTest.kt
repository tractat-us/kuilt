@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A seam claims what its links do, as [us.tractat.kuilt.core.Seam.capability]. */
class SeamClaimsTest {

    @Test
    fun aTwoPeerSeamClaimsWhatItsLinkDoes() = scenario {
        val (all, _) = link(
            testLinkTraits(encrypted = Claim.Yes, flush = Flush.Confirms { FlushOutcome.Drained }, path = Path.Watched(MutableStateFlow(FabricAvailability.Available))),
        )
        val yes = over(all).capability.value
        assertEquals(listOf(Claim.Yes, Claim.Yes, Claim.Yes), listOf(yes.encrypted, yes.confirmsFlush, yes.watchesPath))
        assertEquals(Reach.DIRECT, yes.reach)

        val (none, _) = link(
            testLinkTraits(encrypted = Claim.No("plain"), flush = Flush.No("queued"), path = Path.No("deaf")),
        )
        val no = over(none).capability.value
        assertEquals(
            listOf<Claim>(Claim.No("plain"), Claim.No("queued"), Claim.No("deaf")),
            listOf(no.encrypted, no.confirmsFlush, no.watchesPath),
        )
        assertIs<FabricAvailability.Unknown>(no.availability)
    }

    @Test
    fun aTwoPeerSeamFollowsThePathItsLinkWatches() = scenario {
        val bars = MutableStateFlow<Int?>(null)
        val (link, _) = link(
            testLinkTraits(
                path = Path.Watched.over(bars) {
                    when (it) {
                        null -> FabricAvailability.Unknown("not looked yet")
                        0 -> FabricAvailability.Unavailable("no signal")
                        else -> FabricAvailability.Available
                    }
                },
            ),
        )
        val seam = over(link)
        val said = mutableListOf<FabricAvailability>()
        val watching = launch { seam.capability.collect { said += it.availability } }
        listOf(3, 4, 0, null).forEach { bars.value = it }
        assertEquals(
            listOf(
                FabricAvailability.Unknown("not looked yet"),
                FabricAvailability.Available,
                FabricAvailability.Unavailable("no signal"),
                FabricAvailability.Unknown("not looked yet"),
            ),
            said,
            "each reading as the link gave it, and one that says the same only once",
        )
        assertEquals(said.last(), seam.capability.value.availability)
        watching.cancel()
    }

    @Test
    fun aMeshIsEncryptedOnlyWhileEveryLinkIs() = scenario {
        val (secret, secretFarEnd) = link(testLinkTraits(encrypted = Claim.Yes))
        val (plain, plainFarEnd) = link(testLinkTraits(encrypted = Claim.No("plain")))
        val mesh = async { hubMesh(LinkMemory(PeerId("self")), listOf(secret, plain), UnconfinedTestDispatcher(testScheduler), random = Random(0)) }
        listOf(secretFarEnd, plainFarEnd).mapIndexed { i, end ->
            async {
                end.greetMesh(PeerId("peer-$i"), meshNonce(i.toByte()))
                end.incoming.first()
            }
        }.awaitAll()
        val seam = mesh.await()
        assertEquals(Claim.No("plain"), seam.capability.value.encrypted)

        plainFarEnd.close()
        runCurrent()
        assertEquals(setOf(PeerId("self"), PeerId("peer-0")), seam.peers.value, "rig: the plain link is gone")
        assertEquals(Claim.Yes, seam.capability.value.encrypted)
        seam.close()
        assertEquals(Claim.No("there is no link"), seam.capability.value.encrypted, "a closed mesh has no link")
    }

    @Test
    fun aMeshWithNoLinkClaimsNothing() = scenario {
        val seam = hubMesh(LinkMemory(PeerId("self")), emptyList(), UnconfinedTestDispatcher(testScheduler), random = Random(0))
        assertEquals(Claim.No("there is no link"), seam.capability.value.encrypted)
        seam.close()
    }

    private fun scenario(body: suspend TestScope.() -> Unit) =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    /** A link whose near end says [traits], and its far end. */
    private fun link(traits: LinkTraits): Pair<Connection, Connection> {
        val (near, far) = connectionPair()
        return object : Connection by near {
            override val traits: LinkTraits = traits
        } to far
    }

    private fun TestScope.over(link: Connection): Seam =
        identified(link, PeerId("self"), PeerId("remote"), UnconfinedTestDispatcher(testScheduler))
}
