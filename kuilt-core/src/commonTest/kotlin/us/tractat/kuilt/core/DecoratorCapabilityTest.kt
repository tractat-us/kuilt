@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.composite.CompositeLoom
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.testCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A seam over other seams passes on what they say of themselves, as it changes. */
class DecoratorCapabilityTest {

    @Test
    fun aMuxChannelSaysWhatItsBaseSays() = scenario {
        val base = Watching(UP)
        val channel = MuxSeam(base, backgroundScope).channel(1)
        assertEquals(UP, channel.capability.value)
        base.capability.value = DOWN
        assertEquals(DOWN, channel.capability.value)
    }

    @Test
    fun aResumableChannelFollowsItsBaseThroughAHeal() = scenario {
        val first = Watching(UP)
        val second = Watching(UNKNOWN)
        val bases = ArrayDeque(listOf(first, second))
        val loom = object : Loom {
            override fun capability(): TransportCapability = testCapability()

            override suspend fun weave(rendezvous: Rendezvous): Seam = bases.removeFirst()
        }
        val client = MuxClientLoom(loom, Rendezvous.New(Pattern("base")), backgroundScope) { "table" }
        val handle = client.join(InMemoryTag("table"))
        val heard = mutableListOf<TransportCapability>()
        backgroundScope.launch { handle.capability.collect { heard += it } }

        first.capability.value = DOWN
        first.close()
        client.join(InMemoryTag("table"))
        second.capability.value = UP
        runCurrent()

        assertEquals(listOf(UP, DOWN, UNKNOWN, UP), heard)
    }

    @Test
    fun aTieredSeamSaysTheBetterOfItsTiers() = scenario {
        val local = Watching(DOWN)
        val peer = Watching(DOWN)
        val tiered = tieredSeam(local, peer, backgroundScope)
        assertIs<FabricAvailability.Unavailable>(tiered.capability.value.availability, "neither tier is usable")

        val heard = mutableListOf<TransportCapability>()
        backgroundScope.launch { tiered.capability.collect { heard += it } }
        peer.capability.value = UNKNOWN
        assertIs<FabricAvailability.Unknown>(tiered.capability.value.availability, "one tier cannot tell")
        local.capability.value = UP
        assertEquals(testCapability(setOf(TransportRole.WifiLan), FabricAvailability.Available), tiered.capability.value)
        peer.capability.value = DOWN
        runCurrent()

        assertEquals(3, heard.size, "a change that leaves the answer as it was is not repeated: $heard")
        tiered.close()
    }

    @Test
    fun aTieredSeamClaimsNoMoreThanEitherTier() = scenario {
        val all = testCapability(encrypted = Claim.Yes, confirmsFlush = Claim.Yes, watchesPath = Claim.Yes)
        val less = all.copy(encrypted = Claim.No("plain"), reach = Reach.ROUTED)
        for ((local, peer) in listOf(all to less, less to all)) {
            val tiered = tieredSeam(Watching(local), Watching(peer), backgroundScope)
            assertEquals(less, tiered.capability.value.copy(availability = less.availability))
            tiered.close()
        }
    }

    @Test
    fun aTieredSeamLeavesOutATierThatIsTorn() = scenario {
        val all = testCapability(encrypted = Claim.Yes, confirmsFlush = Claim.Yes, watchesPath = Claim.Yes)
        val gone = Watching(testCapability(availability = FabricAvailability.Available, reach = Reach.ROUTED))
        val left = Watching(all.copy(availability = FabricAvailability.Unavailable("radio off")))
        val tiered = tieredSeam(gone, left, backgroundScope)
        assertEquals(Reach.ROUTED, tiered.capability.value.reach)

        gone.close()
        assertIs<FabricAvailability.Unavailable>(tiered.capability.value.availability, "the tier that is left is not usable")
        assertEquals(all, tiered.capability.value.copy(availability = all.availability))

        left.close()
        assertEquals(Claim.No("neither tier is up"), tiered.capability.value.encrypted)
        tiered.close()
    }

    @Test
    fun aCompositeConfirmsNoFlushWhileAPlyItAsksCannot() = scenario {
        val all = testCapability(encrypted = Claim.Yes, confirmsFlush = Claim.Yes, watchesPath = Claim.Yes)
        val weaving = Watching(all.copy(encrypted = Claim.No("plain"), confirmsFlush = Claim.No("queued")), SeamState.Weaving)
        val composite = CompositeLoom(
            listOf(Watching(all), weaving).mapIndexed { i, seam -> PlyId("ply-$i") to Weaving(seam) },
            UnconfinedTestDispatcher(testScheduler),
        ).host(Pattern("flush"))
        runCurrent()
        assertEquals(Claim.No("queued"), composite.capability.value.confirmsFlush, "flush asks a ply that is still weaving")
        assertEquals(Claim.Yes, composite.capability.value.encrypted, "nothing is sent over it yet")

        weaving.close()
        runCurrent()
        assertEquals(Claim.Yes, composite.capability.value.confirmsFlush, "flush asks no torn ply")
        composite.close()
    }

    @Test
    fun aCompositeClaimsNoMoreThanAnyPlyAndReachesByItself() = scenario {
        val all = testCapability(encrypted = Claim.Yes, confirmsFlush = Claim.Yes, watchesPath = Claim.Yes)
        val loose = Watching(all.copy(encrypted = Claim.No("plain"), reach = Reach.ROUTED))
        val composite = CompositeLoom(
            listOf(Watching(all), loose).mapIndexed { i, seam -> PlyId("ply-$i") to Weaving(seam) },
            UnconfinedTestDispatcher(testScheduler),
        ).host(Pattern("claims"))
        runCurrent()
        assertEquals(all.copy(encrypted = Claim.No("plain")), composite.capability.value.copy(availability = all.availability))

        loose.capability.value = all
        runCurrent()
        assertEquals(all, composite.capability.value.copy(availability = all.availability), "a ply's claims are followed")
        composite.close()
    }

    @Test
    fun aMappedCapabilityFollowsItsSourceAndRepeatsNothing() = scenario {
        val source = MutableStateFlow(UP)
        val mapped = source.mapCapability { it.copy(roles = emptySet()) }
        val heard = mutableListOf<TransportCapability>()
        backgroundScope.launch { mapped.collect { heard += it } }
        source.value = UP.copy(roles = setOf(TransportRole.Data))
        source.value = DOWN
        assertEquals(DOWN, mapped.value)
        assertEquals(listOf(UP.copy(roles = emptySet()), DOWN), heard)
    }

    private class Weaving(private val seam: Seam) : Loom {
        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
    }

    private fun scenario(body: suspend TestScope.() -> Unit) =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private class Watching(
        initial: TransportCapability,
        state: SeamState = SeamState.Woven,
        override val capability: MutableStateFlow<TransportCapability> = MutableStateFlow(initial),
    ) : Seam by FakeSeam(initialState = state)

    private companion object {
        val UP = testCapability(setOf(TransportRole.WifiLan), FabricAvailability.Available)
        val DOWN = testCapability(emptySet(), FabricAvailability.Unavailable("radio off"))
        val UNKNOWN = testCapability(emptySet(), FabricAvailability.Unknown("observer gone"))
    }
}
