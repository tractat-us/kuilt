package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Closing a seam hangs up a link whose hello has not arrived (#4367).
 *
 * We say hello as soon as a link opens, so the far end may already list us. If the link outlived us, it would
 * go on listing us: a ghost player.
 *
 * [FakeNwRadio] closes a link only when it is told to, so nothing but the seam's own
 * [disconnect][NwApi.disconnect] can turn these green. Apple's binding also hangs up by itself once it is
 * stopped, which `NwStoppedHangsUpTest` covers.
 */
class NwCloseUnresolvedLinkTest {

    private fun TestScope.seam(radio: FakeNwRadio, name: String): NwSeam = NwSeam(
        PeerId("peer-$name"),
        FakeNwApi(radio, deviceId = name, serviceName = "svc-$name"),
        CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job])),
        Random(1),
    )

    /** Drain the current virtual instant. Never advances time, so no timer can be what closes a link. */
    private fun TestScope.pump() = repeat(40) { testScheduler.runCurrent() }

    @Test
    fun aLinkWhoseHelloHasNotArrivedIsHungUpAndTheFarEndForgetsUs() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val leaver = seam(radio, "leaver")
            val stayer = seam(radio, "stayer")
            val link = radio.connect("leaver", NwEndpoint(id = "ep-stayer", serviceName = "svc-stayer"))
            radio.holdSends(link.accepterConnectionId)
            pump()
            val listedByStayer = stayer.peers.value
            val listedByLeaver = leaver.peers.value
            val wasLive = radio.isLive(link.dialerConnectionId)
            val held = radio.inFlightOn(link.accepterConnectionId).size

            leaver.close()
            pump()

            assertAll(
                { assertTrue(wasLive, "rig: the link was open") },
                { assertEquals(setOf(leaver.selfId), listedByLeaver, "rig: the stayer's hello had not arrived") },
                { assertEquals(setOf(stayer.selfId, leaver.selfId), listedByStayer, "rig: ours had") },
                { assertEquals(1, held, "rig: that hello was held") },
                { assertFalse(radio.isLive(link.dialerConnectionId), "the link must be hung up") },
                { assertEquals(setOf(stayer.selfId), stayer.peers.value, "the far end must stop listing us") },
            )
        }
}
