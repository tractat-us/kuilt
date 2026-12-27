@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
        assertEquals(TransportCapability(setOf(TransportRole.WifiLan), FabricAvailability.Available), tiered.capability.value)
        peer.capability.value = DOWN
        runCurrent()

        assertEquals(3, heard.size, "a change that leaves the answer as it was is not repeated: $heard")
        tiered.close()
    }

    private fun scenario(body: suspend TestScope.() -> Unit) =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private class Watching(
        initial: TransportCapability,
        override val capability: MutableStateFlow<TransportCapability> = MutableStateFlow(initial),
    ) : Seam by FakeSeam()

    private companion object {
        val UP = TransportCapability(setOf(TransportRole.WifiLan), FabricAvailability.Available)
        val DOWN = TransportCapability(emptySet(), FabricAvailability.Unavailable("radio off"))
        val UNKNOWN = TransportCapability(emptySet(), FabricAvailability.Unknown("observer gone"))
    }
}
