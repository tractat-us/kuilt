package us.tractat.kuilt.test

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Seam
import kotlin.test.Test
import kotlin.test.assertEquals

class DecoratorRelayTest {
    @Test
    fun aDecoratorSaysWhetherTheSeamUnderItRelays() = runTest {
        for (relays in listOf(true, false)) {
            val base = object : Seam by FakeSeam() {
                override val relaysBroadcasts: Boolean get() = relays
            }
            assertEquals(relays, FaultySeam(base, backgroundScope).relaysBroadcasts)
            assertEquals(relays, FlakyLifecycleSeam(base, backgroundScope).relaysBroadcasts)
        }
    }
}
