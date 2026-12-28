@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.webrtc

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.HelloAbsentException
import us.tractat.kuilt.core.fabric.LinkNotOpenedException
import us.tractat.kuilt.core.fabric.HelloBadMagicException
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** How a weave ends when the far end of an open data channel does not go through with the greeting. Nobody is listed, since there is no seam. */
class WebRTCGreetingTest {
    @Test
    fun aFarEndThatNeverSaysHelloFailsTheWeaveInTime() = runTest {
        val rig = rawFarEnd()
        advanceTimeBy(30.seconds)
        val early = rig.weaving.isCompleted
        runCurrent()
        assertTrue(rig.weaving.isCompleted, "the greeting has as long as the handshake had, 30 s")
        val refusal = rig.weaving.await().exceptionOrNull()
        assertAll(
            { assertFalse(early) },
            { assertIs<HelloAbsentException>(refusal) },
            { assertContains(refusal?.message.orEmpty(), "the far end's Hello") },
        )
        rig.assertAnnLetGo()
    }

    @Test
    fun aFarEndThatSaysHelloLateIsLetIn() = runTest {
        val rig = rawFarEnd()
        advanceTimeBy(29.seconds)
        val seam = rig.greetAsBob()
        advanceTimeBy(60.seconds)
        assertEquals(SeamState.Woven, seam.state.value)
        seam.close()
    }

    /** Before #4572 each end sent its bare id, as text. */
    @Test
    fun aFarEndWithTheOldWireIsRefusedByName() = runTest {
        val rig = rawFarEnd()
        rig.far.sendBytes("peer-abcdefgh".encodeToByteArray())
        assertIs<HelloBadMagicException>(rig.weaving.await().exceptionOrNull())
        rig.assertAnnLetGo()
    }

    @Test
    fun aChannelThatClosesBeforeTheHelloFailsTheWeave() = runTest {
        val rig = rawFarEnd()
        assertEquals(2, rig.ann.dropTransport(), "rig: the channel was open")
        assertIs<HelloAbsentException>(rig.weaving.await().exceptionOrNull())
    }

    @Test
    fun aChannelThatClosesBetweenHelloAndOpenFailsTheWeave() = runTest {
        val rig = rawFarEnd()
        rig.far.sendBytes(BOBS_HELLO)
        runCurrent()
        val waited = !rig.weaving.isCompleted
        assertEquals(2, rig.ann.dropTransport(), "rig: the channel was open")
        val refusal = rig.weaving.await().exceptionOrNull()
        assertAll(
            { assertTrue(waited, "a Hello alone is not enough") },
            { assertIs<LinkNotOpenedException>(refusal) },
            { assertContains(refusal?.message.orEmpty(), "bob") },
        )
    }

    @Test
    fun aWeaveCancelledInTheGreetingClosesTheConnection() = runTest {
        val rig = rawFarEnd()
        rig.weaving.cancel()
        runCurrent()
        rig.assertAnnLetGo()
    }

    @Test
    fun aWeaveThatReturnsHasMetItsPeer() = runTest {
        val seam = rawFarEnd().greetAsBob()
        assertAll(
            { assertEquals(SeamState.Woven, seam.state.value) },
            { assertEquals(setOf(PeerId("ann"), PeerId("bob")), seam.peers.value) },
        )
        seam.close()
    }

    /** The far end sees its channel close, and so gets to the end of what Ann sent. */
    private suspend fun RawFarEnd.assertAnnLetGo() {
        val said = far.incomingBytes.toList()
        assertEquals(1, said.size, "Ann said her Hello and no more")
    }
}
