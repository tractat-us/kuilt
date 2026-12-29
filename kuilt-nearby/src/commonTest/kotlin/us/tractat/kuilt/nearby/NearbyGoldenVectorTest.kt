package us.tractat.kuilt.nearby

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The service two phones look for (#4572). No serializer has it. What they say once they are connected is the mesh's, and is pinned in
 * `:kuilt-core`.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. Two phones that differ here never find each other.
 */
class NearbyGoldenVectorTest {

    // wire vectors: what Nearby sends
    @Test
    fun theService() = assertEquals("us.tractat.kuilt.nearby", NearbyLoom.DEFAULT_SERVICE_ID)
    // end of wire vectors
}
