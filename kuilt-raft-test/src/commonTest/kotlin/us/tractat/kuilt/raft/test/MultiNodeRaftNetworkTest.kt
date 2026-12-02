@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft.test

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MultiNodeRaftNetworkTest {

    /**
     * A sender already parked on a full inbox when its peer goes down wakes and drops its message
     * (#3910). The sim's crash arm cannot reach this: it unregisters the node while its inbox is
     * still empty, so nothing parks. Closing the inbox instead of cancelling it would leave this
     * sender parked, because a close resumes waiting receivers, not waiting senders; and a
     * cancelled send that escaped as a cancellation would end the sender's coroutine.
     */
    @Test
    fun unregister_wakesASenderParkedOnTheFullInbox() = runTest(StandardTestDispatcher()) {
        val network = MultiNodeRaftNetwork()
        val a = NodeId("a")
        val b = NodeId("b")
        val fromA = network.transport(a)
        network.transport(b) // registered, never drained
        val overfill = DeliveryPolicy.DEFAULT_CAPACITY + 1
        var sent = 0
        val sender = launch {
            repeat(overfill) {
                fromA.sendTo(b, byteArrayOf(it.toByte()))
                sent++
            }
        }
        runCurrent()
        assertAll(
            { assertTrue(sender.isActive, "rig: the sender must be parked on b's full inbox") },
            { assertEquals(DeliveryPolicy.DEFAULT_CAPACITY, sent, "rig: the inbox must be full") },
        )

        network.unregister(b)
        runCurrent()

        assertAll(
            { assertTrue(sender.isCompleted, "the parked sender must wake once b is unregistered") },
            { assertFalse(sender.isCancelled, "the dropped send must not cancel the sender") },
            { assertEquals(overfill, sent, "the parked send must return, dropped") },
        )
    }

    /**
     * The drop must not swallow the sender's own cancellation. A sender cancelled while parked on a
     * full inbox stops there: were the catch in `offer` to drop that cancellation too, the loop would
     * carry on past the parked send and through every send after it.
     */
    @Test
    fun cancellingAParkedSender_stopsItAtTheParkedSend() = runTest(StandardTestDispatcher()) {
        val network = MultiNodeRaftNetwork()
        val a = NodeId("a")
        val b = NodeId("b")
        val fromA = network.transport(a)
        network.transport(b) // registered, never drained
        var sent = 0
        val sender = launch {
            repeat(DeliveryPolicy.DEFAULT_CAPACITY + 2) {
                fromA.sendTo(b, byteArrayOf(it.toByte()))
                sent++
            }
        }
        runCurrent()
        assertTrue(sender.isActive, "rig: the sender must be parked on b's full inbox")

        sender.cancel()
        runCurrent()

        assertAll(
            { assertTrue(sender.isCancelled, "the sender's own cancellation must propagate") },
            { assertEquals(DeliveryPolicy.DEFAULT_CAPACITY, sent, "the sender must stop at the parked send") },
        )
    }

    /** Once a node is unregistered, a send to it returns at once, without parking, and goes nowhere. */
    @Test
    fun unregister_dropsLaterSends() = runTest(StandardTestDispatcher()) {
        val network = MultiNodeRaftNetwork()
        val a = NodeId("a")
        val b = NodeId("b")
        val fromA = network.transport(a)
        network.transport(b)
        network.unregister(b)
        val overfill = DeliveryPolicy.DEFAULT_CAPACITY + 1

        val sender = launch { repeat(overfill) { fromA.sendTo(b, byteArrayOf(it.toByte())) } }
        runCurrent()

        assertAll(
            { assertTrue(sender.isCompleted, "more sends than b's inbox holds must all return at once") },
            { assertEquals(overfill.toLong(), network.sendsAttemptedTo(b)) },
        )
    }
}
