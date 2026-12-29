package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.EmptyRoster
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.assertEquals

/** A sample of the mesh under a radio, used by `@sample` KDoc tags. Compiled and run as part of commonTest. */
@Suppress("unused")
internal fun sampleFabricMesh(): TestResult = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    fun radioIs(availability: FabricAvailability) =
        FabricStanding(setOf(TransportRole.Discovery, TransportRole.Data), availability, watchesPath = Claim.Yes)
    val radio = MutableStateFlow(radioIs(FabricAvailability.Available))
    val (ann, bob) = listOf("ann", "bob").map { fabricMesh(PeerId(it), radio, EmptyRoster.Waits, dispatcher) }
    assertEquals(SeamState.Weaving, ann.state.value)

    // The radio has connected the two phones. Each gives its own end to its mesh, and the answer says what to do next.
    val (mine, theirs) = connectionPair()
    backgroundScope.async { bob.addLink(theirs) }
    assertEquals<AddedLink>(AddedLink.Live(bob.selfId), ann.addLink(mine))
    assertEquals(SeamState.Woven, ann.state.value)

    // Somebody has switched the radio off. The app sees it in the session that it has.
    val off = FabricAvailability.Unavailable("the radio is off")
    radio.value = radioIs(off)
    assertEquals(off, ann.capability.first { it.availability != FabricAvailability.Available }.availability)
    ann.close()
    bob.close()
}
