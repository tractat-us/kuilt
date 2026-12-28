package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals

/** [heldAgentMixes] over the desktop JVM's key files: two names in one directory, as a server keeps them. */
class HeldAgentsApartFileTest {
    @Test
    fun twoNamesInOneDirectoryStayApart() = runTest {
        val directory = createTempDirectory("kuilt-held-agents")
        val mixes = heldAgentMixes({ DeviceKeyStore.platform("board", directory) }, { DeviceKeyStore.platform("board-agents", directory) })
        assertEquals(emptySet(), mixes)
    }
}
