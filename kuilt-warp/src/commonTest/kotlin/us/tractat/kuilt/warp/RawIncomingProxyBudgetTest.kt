package us.tractat.kuilt.warp

import kotlinx.coroutines.flow.emptyFlow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.FakeSeam
import kotlin.test.Test
import kotlin.test.assertEquals

/** A node's channels go over this proxy, so a limit it hid would be unknown to all of them (#2642). */
class RawIncomingProxyBudgetTest {
    @Test
    fun theProxyPublishesTheLimitOfTheSeamUnderneath() {
        val limited = object : Seam by FakeSeam(PeerId("node")) {
            override val maxPayloadBytes: Int? get() = 1024
        }
        assertEquals(1024, RawIncomingProxy(limited, emptyFlow()).maxPayloadBytes)
    }
}
