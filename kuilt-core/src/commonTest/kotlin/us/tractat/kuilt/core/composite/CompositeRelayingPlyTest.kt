package us.tractat.kuilt.core.composite

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.MuxClientLoom
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.tieredSeam
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.testCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import us.tractat.kuilt.test.testCapabilityFlow

/** A composite sends every frame by `sendTo`, so it refuses a ply whose reach depends on relayed broadcasts (#4518). */
@OptIn(ExperimentalCoroutinesApi::class)
class CompositeRelayingPlyTest {
    @Test
    fun weaveRefusesARelayingPlyAndClosesEveryPlyItWove(): TestResult = test {
        val (plain, relay) = FakeSeam() to Relay()
        val loom = CompositeLoom(listOf(PLAIN to given(plain), RELAY to given(relay)), StandardTestDispatcher(testScheduler))
        assertFailsWith<IllegalArgumentException> { loom.host(Pattern("room")) }
        assertAll(
            { assertIs<SeamState.Torn>(plain.state.value) },
            { assertIs<SeamState.Torn>(relay.state.value) },
        )
    }

    @Test
    fun aRelayingPlyAddedLaterIsReportedAndClosedAndTheRestGoesOn(): TestResult = test {
        val (plain, relay) = FakeSeam() to Relay()
        val plies = MutableStateFlow(listOf(PLAIN to given(plain)))
        val raised = mutableListOf<PlyReconcileException>()
        val composite = CompositeLoom(plies, StandardTestDispatcher(testScheduler)) { raised += it }.host(Pattern("room"))
        plies.value += RELAY to given(relay)
        runCurrent()
        assertAll(
            { assertEquals(listOf(RELAY to PlyReconcileException.Phase.ATTACH), raised.map { it.plyId to it.phase }) },
            { assertIs<IllegalArgumentException>(raised.single().cause) },
            { assertIs<SeamState.Torn>(relay.state.value) },
            { assertEquals(setOf(PLAIN), composite.plies.value.keys) },
        )
        composite.close()
    }

    /** A view that said another reach would get a relay past the check. */
    @Test
    fun aViewOfARelaySaysThatItRelaysAndAViewOfAnythingElseDoesNot(): TestResult = test {
        for (base in listOf<() -> Seam>({ Relay() }, { FakeSeam() })) {
            val reach = base().capability.value.reach
            val resuming = muxClientChannelOver(base())
            assertAll(
                { assertEquals(reach, MuxSeam(base(), backgroundScope).channel(1).capability.value.reach, "a mux channel") },
                { assertEquals(reach, NamedMux(base(), backgroundScope).channel("c").capability.value.reach, "a named channel") },
                { assertEquals(reach, tieredSeam(base(), FakeSeam(), backgroundScope).capability.value.reach, "a local tier") },
                { assertEquals(reach, tieredSeam(FakeSeam(), base(), backgroundScope).capability.value.reach, "a peer tier") },
                { assertEquals(reach, resuming.capability.value.reach, "a channel that resumes") },
            )
        }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private suspend fun TestScope.muxClientChannelOver(base: Seam): Seam =
        MuxClientLoom(given(base), Rendezvous.New(Pattern("base")), backgroundScope) { "channel" }.host(Pattern("channel"))

    private class Relay(private val inner: Seam = FakeSeam()) : Seam by inner {
        override val capability: StateFlow<TransportCapability> = testCapabilityFlow(testCapability(reach = Reach.FLOODED))
    }

    private fun given(seam: Seam): Loom = object : Loom {
        override fun capability(): TransportCapability = testCapability()

        override suspend fun weave(rendezvous: Rendezvous): Seam = seam
    }

    private companion object {
        val PLAIN = PlyId("plain")
        val RELAY = PlyId("relay")
    }
}
