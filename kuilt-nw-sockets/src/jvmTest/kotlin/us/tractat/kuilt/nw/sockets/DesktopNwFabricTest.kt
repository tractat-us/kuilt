package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.FabricAvailability
import kotlin.test.Test
import kotlin.test.assertIs

/** The desktop's loom as an app makes it. [NwFabricTest] has the rest, and [DesktopBonjourTest] a real network. */
class DesktopNwFabricTest {
    @Test
    fun aLoomThatNeverWoveCanBeClosedToo() = runBlocking {
        val others = socketThreads()
        val loom = desktopNwLoom(SERVICE_TYPE, ROOM_KEY)
        val ours = socketThreads() - others
        assertIs<FabricAvailability.Unknown>(loom.availability())
        loom.close()
        assertIs<FabricAvailability.Unavailable>(loom.availability())
        awaitEnd(ours)
    }
}
