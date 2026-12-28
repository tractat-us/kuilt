package us.tractat.kuilt.webrtc

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.webrtc.internal.DataChannelConnection
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import us.tractat.kuilt.webrtc.internal.maxMessageBytesOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class DataChannelConnectionTest {
    @Test
    fun itSaysWhatTheBrowserSays() {
        val named = traitsWith(maxMessageBytes = 262_144)
        val unnamed = traitsWith(maxMessageBytes = null)
        assertAll(
            { assertEquals<FrameLimit>(FrameLimit.AtMost(262_144), named.sends) },
            { assertIs<FrameLimit.Unknown>(unnamed.sends) },
            { assertIs<FrameLimit.Unknown>(named.receives) },
            { assertEquals<Claim>(Claim.Yes, named.encrypted) },
            { assertIs<Flush.No>(named.flush) },
            { assertIs<Path.Watched>(named.path) },
            { assertEquals(emptySet(), named.native) },
        )
    }

    @Test
    fun aBrowsersLargestMessageIsALimitOnlyWhereItIsOne() = assertAll(
        { assertEquals(262_144, maxMessageBytesOf(262_144.0)) },
        { assertEquals(1_073_741_823, maxMessageBytesOf(1_073_741_823.0), "Firefox") },
        { assertNull(maxMessageBytesOf(0.0), "the browser does not say") },
        { assertNull(maxMessageBytesOf(Double.POSITIVE_INFINITY), "any size") },
        { assertNull(maxMessageBytesOf(4e9), "more than an array holds") },
    )

    /** A `JsException` is a `Throwable` and no `Exception`, and so is this `Error`. A caller's `catch` misses both. */
    @Test
    fun aSendTheBrowserRefusesIsAnOrdinaryFailure() = runTest {
        val refusal = Error("the browser's own")
        val facade = PairedFacadeFactory.pair().first.create(IceConfig.NoServers, hostInitiated = true)
        val refusing = object : RtcPeerConnectionFacade by facade {
            override suspend fun sendBytes(bytes: ByteArray) = throw refusal
        }
        val thrown = assertFailsWith<IllegalStateException> { DataChannelConnection(refusing).send(byteArrayOf(1)) }
        assertSame<Throwable?>(refusal, thrown.cause)
    }

    private fun traitsWith(maxMessageBytes: Int?) =
        DataChannelConnection(PairedFacadeFactory.pair(maxMessageBytes).first.create(IceConfig.NoServers, hostInitiated = true)).traits
}
