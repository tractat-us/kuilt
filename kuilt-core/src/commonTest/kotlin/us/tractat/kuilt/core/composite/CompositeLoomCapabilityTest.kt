package us.tractat.kuilt.core.composite

import kotlinx.coroutines.flow.MutableStateFlow
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CompositeLoomCapabilityTest {
    private fun loomWith(vararg roles: TransportRole) = object : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = error("not woven in this test")
        override fun capability() = TransportCapability(roles.toSet(), FabricAvailability.Available)
    }

    private fun loomWithAvailability(availability: FabricAvailability) = object : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = error("not woven in this test")
        override fun capability() = TransportCapability(setOf(TransportRole.Data), availability)
    }

    @Test
    fun compositeUnionsPlyRoles() {
        val composite = CompositeLoom(
            listOf(
                PlyId("a") to loomWith(TransportRole.Discovery),
                PlyId("b") to loomWith(TransportRole.Data, TransportRole.Bluetooth),
            ),
        )
        assertEquals(
            setOf(TransportRole.Discovery, TransportRole.Data, TransportRole.Bluetooth),
            composite.capability().roles,
        )
    }

    @Test
    fun anyAvailablePlyMakesCompositeAvailable() {
        val composite = CompositeLoom(
            listOf(
                PlyId("a") to loomWithAvailability(FabricAvailability.Unavailable("x")),
                PlyId("b") to loomWithAvailability(FabricAvailability.Available),
                PlyId("c") to loomWithAvailability(FabricAvailability.Unknown("y")),
            ),
        )
        assertIs<FabricAvailability.Available>(composite.capability().availability)
    }

    @Test
    fun allUnknownPliesMakeCompositeUnknown() {
        val composite = CompositeLoom(
            listOf(
                PlyId("a") to loomWithAvailability(FabricAvailability.Unknown("x")),
                PlyId("b") to loomWithAvailability(FabricAvailability.Unavailable("z")),
            ),
        )
        // No ply is Available, but one is Unknown → best-effort Unknown, not Unavailable.
        assertIs<FabricAvailability.Unknown>(composite.capability().availability)
    }

    @Test
    fun allUnavailablePliesMakeCompositeUnavailable() {
        val composite = CompositeLoom(
            listOf(
                PlyId("a") to loomWithAvailability(FabricAvailability.Unavailable("x")),
                PlyId("b") to loomWithAvailability(FabricAvailability.Unavailable("y")),
            ),
        )
        assertIs<FabricAvailability.Unavailable>(composite.capability().availability)
    }

    private fun loomKeyed(keyed: Boolean) = object : Loom {
        override suspend fun weave(rendezvous: Rendezvous): Seam = error("not woven in this test")
        override fun capability() = TransportCapability(setOf(TransportRole.Data), FabricAvailability.Available, keyedPeerIds = keyed)
    }

    /** A ply's id is the composite's id and the ply's, so it stays under the composite's key: any keyed ply keys them all. */
    @Test
    fun anyKeyedPlyMakesCompositeKeyed() {
        val mixed = CompositeLoom(listOf(PlyId("a") to loomKeyed(true), PlyId("b") to loomKeyed(false)))
        assertTrue(mixed.capability().keyedPeerIds)
    }

    @Test
    fun noKeyedPlyLeavesCompositeUnkeyed() {
        val plain = CompositeLoom(listOf(PlyId("a") to loomKeyed(false), PlyId("b") to loomKeyed(false)))
        assertFalse(plain.capability().keyedPeerIds)
    }

    /** The flag follows the current ply set, as roles and availability do. */
    @Test
    fun keyedIdsFollowThePlySet() {
        val plies = MutableStateFlow(listOf(PlyId("a") to loomKeyed(true), PlyId("b") to loomKeyed(false)))
        val composite = CompositeLoom(plies)
        val before = composite.capability().keyedPeerIds
        plies.value = listOf(PlyId("b") to loomKeyed(false))
        val after = composite.capability().keyedPeerIds
        assertEquals(true to false, before to after, "keyed while the keyed ply is in the set, plain once it leaves")
    }
}
