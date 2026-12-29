package us.tractat.kuilt.nw

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.lang.ref.Reference.reachabilityFence
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The dylib reports a link's opening, its bytes and its state through three forwarders, and nothing orders them (#4498). What the state has said must not be
 * undone by an opening or by bytes that come after it.
 */
class BridgeNwApiCallbackOrderTest {
    private val us = FakeNwNativeLib.HOST

    @Test
    fun whatIsKnownOfALinkOutlivesItsLateOpeningAndBytes() = runTest {
        val fake = FakeNwNativeLib()
        val api = BridgeNwApi(fake, us, StandardTestDispatcher(testScheduler))

        fake.fireViability(us, FIRST, viable = false)
        fake.fireClosedState(us, SECOND)
        for (link in listOf(FIRST, SECOND)) {
            fake.fireOpened(us, link)
            fake.fireBytes(us, link, byteArrayOf(1))
        }

        assertEquals(
            mapOf(NwConnectionId(FIRST) to NwConnState.PathLost, NwConnectionId(SECOND) to NwConnState.Closed(null)),
            api.connectionStates.value,
        )
        api.close()
        reachabilityFence(api)
    }

    private companion object {
        const val FIRST = "conn-1"
        const val SECOND = "conn-2"
    }
}
