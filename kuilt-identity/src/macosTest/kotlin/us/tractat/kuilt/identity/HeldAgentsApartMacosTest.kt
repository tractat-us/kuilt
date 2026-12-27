package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** [heldAgentMixes] over macOS's key files: two names in one Application Support directory. */
class HeldAgentsApartMacosTest {
    @Test
    fun twoNamesInOneDirectoryStayApart() = runTest {
        val support = freshDirectory("kuilt-held-agents")
        fun named(appId: String) = macosDeviceKeyStore(appId, support) {}
        assertEquals(emptySet(), heldAgentMixes({ named("board") }, { named("board-agents") }))
    }
}
