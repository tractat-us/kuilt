package us.tractat.kuilt.nw

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Closing a seam hangs up a link that is still opening (#4367). The far end may have it open already, and list us. If the link outlived us,
 * it would go on listing us: a ghost player.
 *
 * A binding also hangs up by itself once it is stopped, which `NwStoppedHangsUpTest` covers for Apple's. That is for a link the seam cannot name.
 * [FakeNwRadio] does the same and keeps a list of them, so a link that the seam should have hung up itself shows there.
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
                { assertEquals(emptyList(), radio.leftToTheBinding, "and by the seam itself") },
                { assertEquals(setOf(stayer.selfId), stayer.peers.value, "the far end must stop listing us") },
            )
        }

    /** The seam closes before it has read that the link opened. It cannot name the link, so the binding hangs up, and later dials are refused. */
    @Test
    fun aLinkTheSeamHasNotHeardOfIsHungUpByTheBinding() =
        nwTest {
            val radio = FakeNwRadio()
            val apiOfLeaver = FakeNwApi(radio, deviceId = "leaver", serviceName = "svc-leaver").apply { holdOpened = { true } }
            val leaver = seam(apiOfLeaver, "leaver")
            FakeNwApi(radio, deviceId = "stayer", serviceName = "svc-stayer")
            val toStayer = NwEndpoint(id = "ep-stayer", serviceName = "svc-stayer")
            val link = radio.connect("leaver", toStayer)
            val wasLive = radio.isLive(link.dialerConnectionId)

            leaver.close()

            assertAll(
                { assertTrue(wasLive, "rig: the link was open") },
                { assertEquals(1, apiOfLeaver.heldOpenedCount, "rig: and the seam was not told") },
                { assertFalse(radio.isLive(link.dialerConnectionId)) },
                { assertEquals(listOf(link.dialerConnectionId), radio.leftToTheBinding) },
            )
            assertFailsWith<NwConnectFailedException> { radio.connect("leaver", toStayer) }
            assertFailsWith<NwConnectFailedException> { radio.connect("stayer", NwEndpoint(id = "ep-leaver", serviceName = "svc-leaver")) }
        }
}
