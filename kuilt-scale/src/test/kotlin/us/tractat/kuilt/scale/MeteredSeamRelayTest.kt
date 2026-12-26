package us.tractat.kuilt.scale

import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.FakeSeam
import kotlin.test.Test
import kotlin.test.assertEquals

class MeteredSeamRelayTest {
    @Test
    fun aMeteredSeamSaysWhetherTheSeamUnderItRelays() {
        for (relays in listOf(true, false)) {
            val base = object : Seam by FakeSeam() {
                override val relaysBroadcasts: Boolean get() = relays
            }
            assertEquals(relays, MeteredSeam(base).relaysBroadcasts)
        }
    }
}
