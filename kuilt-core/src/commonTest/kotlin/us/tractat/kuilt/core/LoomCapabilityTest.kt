@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** The two looms here that say [FabricAvailability.Available] because it is true by construction, not a guess (#1746). */
class LoomCapabilityTest {

    /** It acquires no OS resource, needs no permission and reaches no remote. */
    @Test
    fun inMemoryLoomStaysAvailableBecauseItsVerdictIsAStaticFact() {
        assertEquals(FabricAvailability.Available, InMemoryLoom().availability())
    }

    /**
     * An **accept-side** loom has no remote to reach and acquires no OS resource when it weaves: it hands out room
     * hubs over a [us.tractat.kuilt.core.fabric.ConnectionSource] the caller already supplied.
     */
    @Test
    fun muxServerLoomStaysAvailableBecauseAnAcceptSideLoomReachesNoRemote() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = MuxServerLoom(
                source = InMemoryConnectionSource(),
                scope = backgroundScope,
                selfId = PeerId("server"),
                authorizer = RoomAuthorizer.AllowAll,
                dispatcher = coroutineContext[ContinuationInterceptor]!!,
                random = Random(0L),
            )

            assertEquals(FabricAvailability.Available, loom.availability())

            loom.close()
        }
}
