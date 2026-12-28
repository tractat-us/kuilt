package us.tractat.kuilt.test

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.LinkFeatures

/**
 * What a hand-written test loom says it can do: nothing, unless the test names it.
 *
 * For a fake that is about something else. One that wraps another loom gives the answer of the one it wraps.
 */
public fun testCapability(
    roles: Set<TransportRole> = emptySet(),
    availability: FabricAvailability = FabricAvailability.Unknown(REASON),
    encrypted: Claim = Claim.No(REASON),
    confirmsFlush: Claim = Claim.No(REASON),
    watchesPath: Claim = Claim.No(REASON),
    reach: Reach = Reach.DIRECT,
    features: LinkFeatures = LinkFeatures.none(REASON),
): TransportCapability = TransportCapability(roles, availability, encrypted, confirmsFlush, watchesPath, reach, features)

private const val REASON = "a test fabric, and the test does not say"

/** [testCapability] as a hand-written test seam says it: [capability], never changing. */
public fun testCapabilityFlow(capability: TransportCapability = testCapability()): StateFlow<TransportCapability> =
    MutableStateFlow(capability).asStateFlow()
