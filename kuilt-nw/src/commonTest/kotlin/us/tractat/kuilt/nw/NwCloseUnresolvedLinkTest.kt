package us.tractat.kuilt.nw

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Closing a seam hangs up a link that is still opening (#4367). The far end may have it open already, and list us. If the link outlived us,
 * it would go on listing us: a ghost player.
 *
 * [FakeNwRadio] closes a link only when it is told to, so nothing but the seam's own [disconnect][NwApi.disconnect] can turn these green.
 * Apple's binding also hangs up by itself once it is stopped, which `NwStoppedHangsUpTest` covers.
 */
class NwCloseUnresolvedLinkTest {

    private fun TestScope.seam(api: NwApi, name: String): NwSeam = NwSeam(PeerId("peer-$name"), api, seamScope(), Random(1))

    /** Hears the greeting's first frame and no more, so nothing opens here. */
    private class HearsOneChunk(private val api: NwApi) : NwApi by api {
        override val bytesReceived: Flow<NwBytesReceived> = flow {
            var heard = 0
            api.bytesReceived.collect { if (heard++ == 0) emit(it) }
        }
    }

    @Test
    fun aLinkThatIsStillOpeningIsHungUpAndTheFarEndForgetsUs() =
        nwTest {
            val radio = FakeNwRadio()
            val leaver = seam(HearsOneChunk(FakeNwApi(radio, deviceId = "leaver", serviceName = "svc-leaver")), "leaver")
            val stayer = seam(FakeNwApi(radio, deviceId = "stayer", serviceName = "svc-stayer"), "stayer")
            val link = radio.connect("leaver", NwEndpoint(id = "ep-stayer", serviceName = "svc-stayer"))
            pumpUntil { stayer.peers.value.size == 2 }
            val listedByStayer = stayer.peers.value
            val listedByLeaver = leaver.peers.value
            val wasLive = radio.isLive(link.dialerConnectionId)

            leaver.close()
            pumpUntil { stayer.peers.value.size == 1 }

            assertAll(
                { assertTrue(wasLive, "rig: the link was open") },
                { assertEquals(setOf(leaver.selfId), listedByLeaver, "rig: it was still opening here") },
                { assertEquals(setOf(stayer.selfId, leaver.selfId), listedByStayer, "rig: it was open at the far end") },
                { assertFalse(radio.isLive(link.dialerConnectionId), "the link must be hung up") },
                { assertEquals(setOf(stayer.selfId), stayer.peers.value, "the far end must stop listing us") },
            )
        }
}
