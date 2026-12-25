package us.tractat.kuilt.session

import kotlinx.coroutines.flow.MutableSharedFlow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.FakeSeam
import kotlin.test.Test
import kotlin.test.assertEquals

/** A view that kept the default would hide a relay from `CompositeLoom`, which must refuse one (#4518). */
class PerPeerSeamRelayTest {
    @Test
    fun aViewOfOnePeerSaysWhetherTheSeamUnderItRelays() {
        for (relays in listOf(true, false)) {
            val base = object : Seam by FakeSeam() {
                override val relaysBroadcasts: Boolean get() = relays
            }
            assertEquals(relays, PerPeerSeam(SendOnlySeam(base), PeerId("peer"), MutableSharedFlow()).relaysBroadcasts)
        }
    }
}
