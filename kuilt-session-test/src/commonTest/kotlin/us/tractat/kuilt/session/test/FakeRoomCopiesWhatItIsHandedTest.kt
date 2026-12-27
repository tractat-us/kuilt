package us.tractat.kuilt.session.test

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * A test that reuses its buffer after a call must not change what [FakeRoom] recorded or delivers
 * (#4621). `FakesCopyWhatTheyAreHandedTest` in `:kuilt-test` says the same of the fake seams.
 */
class FakeRoomCopiesWhatItIsHandedTest {
    private val bob = PeerId("bob")
    private val room = FakeRoom()

    @Test
    fun aRecordedBroadcastIsWhatWasSent() = runTest {
        reusingItsBuffer { room.broadcast(it) }
        assertContentEquals(SENT, room.broadcasts.single())
    }

    @Test
    fun aRecordedSendToIsWhatWasSent() = runTest {
        reusingItsBuffer { room.sendTo(bob, it) }
        assertContentEquals(SENT, room.directed.single().second)
    }

    @Test
    fun aRecordedChannelBroadcastIsWhatWasSent() = runTest {
        reusingItsBuffer { room.channel("chat").broadcast(it) }
        assertContentEquals(SENT, room.broadcasts.single())
    }

    @Test
    fun aRecordedChannelSendToIsWhatWasSent() = runTest {
        reusingItsBuffer { room.channel("chat").sendTo(bob, it) }
        assertContentEquals(SENT, room.directed.single().second)
    }

    @Test
    fun aFrameDeliveredByHandIsWhatWasHandedOver() = runTest {
        reusingItsBuffer { room.deliver(bob, it) }
        assertContentEquals(SENT, room.incoming.first().payload)
    }

    @Test
    fun aChannelFrameDeliveredByHandIsWhatWasHandedOver() = runTest {
        val chat = room.channel("chat") as FakeRoom.FakeChannelSeam
        reusingItsBuffer { chat.deliver(bob, it) }
        assertContentEquals(SENT, chat.incoming.first().toByteArray())
    }

    private suspend fun reusingItsBuffer(send: suspend (ByteArray) -> Unit) {
        val buffer = SENT.copyOf()
        send(buffer)
        buffer.fill(9)
    }

    private companion object {
        val SENT = byteArrayOf(1, 2, 3)
    }
}
