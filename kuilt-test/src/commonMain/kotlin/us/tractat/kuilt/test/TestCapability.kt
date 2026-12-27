package us.tractat.kuilt.test

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole

/**
 * What a hand-written test loom says it can do: nothing, unless the test names it.
 *
 * For a fake that is about something else. One that wraps another loom gives the answer of the one it wraps.
 */
public fun testCapability(
    roles: Set<TransportRole> = emptySet(),
    availability: FabricAvailability = FabricAvailability.Unknown("a test fabric, and the test does not say"),
): TransportCapability = TransportCapability(roles, availability)

/** [testCapability] as a hand-written test seam says it: [capability], never changing. */
public fun testCapabilityFlow(capability: TransportCapability = testCapability()): StateFlow<TransportCapability> =
    MutableStateFlow(capability).asStateFlow()
