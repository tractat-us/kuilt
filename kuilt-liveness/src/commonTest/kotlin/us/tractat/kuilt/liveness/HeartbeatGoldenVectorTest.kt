package us.tractat.kuilt.liveness

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The bytes of a heartbeat's ping and pong (#4572). A member that did not know a ping would not answer it, and the others
 * would take it for gone. So a change to these bytes raises the floor: the oldest release that a room lets in.
 */
class HeartbeatGoldenVectorTest {

    @Test
    fun pingAndPongAreTheirCommittedBytesBothWays() = assertAll(
        { assertEquals(PING, HeartbeatPartitionDetector.pingPayload().toHexString()) },
        { assertEquals(PONG, HeartbeatPartitionDetector.pongPayload().toHexString()) },
        { assertTrue(HeartbeatPartitionDetector.isHeartbeatFrame(PING.hexToByteArray())) },
        { assertTrue(HeartbeatPartitionDetector.isHeartbeatFrame(PONG.hexToByteArray())) },
    )

    private companion object {
        // wire vectors: the heartbeat
        const val PING = "6b75696c742e6865617274626561742e70696e67"
        const val PONG = "6b75696c742e6865617274626561742e706f6e67"
        // end of wire vectors
    }
}
