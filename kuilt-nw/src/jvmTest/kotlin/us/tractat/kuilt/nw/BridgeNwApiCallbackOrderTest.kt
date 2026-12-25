package us.tractat.kuilt.nw

import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import java.lang.ref.Reference.reachabilityFence
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The dylib reports a link's opening, its bytes and its state through three forwarders, and nothing orders them
 * (#4498). [NwSeam] needs the state first: when it loses a peer it refuses every link the state already names,
 * and one it has not been told of brings the peer back for a moment.
 */
class BridgeNwApiCallbackOrderTest {
    private val us = FakeNwNativeLib.HOST

    @Test
    fun aPeerThatHasGoneDoesNotComeBackOnALinkWhoseStateIsLateButHasOpened() =
        aPeerThatHasGoneStaysGone { fireOpened(us, SECOND) }

    @Test
    fun aPeerThatHasGoneDoesNotComeBackOnALinkWhoseStateIsLateButHasSpoken() =
        aPeerThatHasGoneStaysGone { fireBytes(us, SECOND, hello(nonce = 2)) }

    @Test
    fun whatIsKnownOfALinkOutlivesItsLateOpeningAndBytes() = runTest {
        val fake = FakeNwNativeLib()
        val api = BridgeNwApi(fake, us, StandardTestDispatcher(testScheduler))

        fake.fireViability(us, FIRST, viable = false)
        fake.fireClosedState(us, SECOND)
        for (link in listOf(FIRST, SECOND)) {
            fake.fireOpened(us, link)
            fake.fireBytes(us, link, hello(nonce = 1))
        }

        assertEquals(
            mapOf(NwConnectionId(FIRST) to NwConnState.PathLost, NwConnectionId(SECOND) to NwConnState.Closed(null)),
            api.connectionStates.value,
        )
        api.close()
        reachabilityFence(api)
    }

    /** [mentioned] is all the bridge hears of the second link before it hears that the first is lost. */
    private fun aPeerThatHasGoneStaysGone(mentioned: FakeNwNativeLib.() -> Unit) = runTest {
        val fake = FakeNwNativeLib()
        val refused = mutableListOf<String>()
        val watched = object : NwNativeLib by fake {
            override fun nw_disconnect(handle: Pointer?, connectionId: String): Int = 0.also { refused += connectionId }
        }
        val api = BridgeNwApi(watched, us, StandardTestDispatcher(testScheduler))
        val seam = seamOn(api)
        val rosters = mutableListOf<Set<PeerId>>()
        seam.peers.onEach { rosters += it }.launchIn(backgroundScope)
        testScheduler.runCurrent()

        fake.fireViability(us, FIRST, viable = true)
        fake.fireOpened(us, FIRST)
        fake.fireBytes(us, FIRST, hello(nonce = 1))
        testScheduler.runCurrent()

        fake.mentioned()
        fake.fireClosedState(us, FIRST)
        testScheduler.runCurrent()
        fake.fireViability(us, SECOND, viable = true)
        fake.fireOpened(us, SECOND)
        fake.fireBytes(us, SECOND, hello(nonce = 2))
        testScheduler.runCurrent()

        val alone = setOf(seam.selfId)
        assertAll(
            { assertEquals(listOf(alone, alone + THEM, alone), rosters, "the peer came, left, and must not come back") },
            { assertEquals(listOf(SECOND), refused.distinct(), "the link it had open all along is refused") },
        )
        api.close()
        reachabilityFence(api)
    }

    private fun TestScope.seamOn(api: NwApi): NwSeam =
        NwSeam(
            PeerId("us"),
            api,
            CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job)),
            Random(0),
            nowMillis = { testScheduler.currentTime },
        )

    private fun hello(nonce: Byte): ByteArray = encodeFrame(NwWire.encodeHello(THEM, ByteArray(NONCE_BYTES) { nonce }))

    private companion object {
        const val FIRST = "conn-1"
        const val SECOND = "conn-2"
        val THEM = PeerId("them")
    }
}
