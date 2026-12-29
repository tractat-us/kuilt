package us.tractat.kuilt.warp

import kotlinx.coroutines.flow.MutableSharedFlow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.FakeSeam
import kotlin.test.Test
import kotlin.test.assertEquals

/** A view that a heartbeat detector is given has to pass on what the seam knows, or a healthy peer is lost behind a large frame (#3620). */
class WarpSeamViewsTest {
    private val self = PeerId("self")
    private val target = PeerId("target")

    @Test
    fun theViewOfOnePeerPassesOnWhatArrivedAndTheLimit() {
        val under = under()
        val view: Seam = PerPeerSeam(under, target, MutableSharedFlow())
        assertEquals(listOf<Any?>(42L, null, 1_000), listOf(view.arrivedFrom(target), view.arrivedFrom(self), view.maxPayloadBytes))
    }

    @Test
    fun theProxyPassesOnWhatArrivedAndTheLimit() {
        val under = under()
        val view: Seam = RawIncomingProxy(under, MutableSharedFlow())
        assertEquals(listOf<Any?>(42L, null, 1_000), listOf(view.arrivedFrom(target), view.arrivedFrom(self), view.maxPayloadBytes))
    }

    private fun under(): Seam {
        val seam = FakeSeam(self, setOf(self, target))
        seam.setArrived(target, 42)
        return object : Seam by seam {
            override val maxPayloadBytes: Int get() = 1_000
        }
    }
}
