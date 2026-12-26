package us.tractat.kuilt.core.composite

import kotlinx.coroutines.Job
import us.tractat.kuilt.core.PeerId
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The moment between a writer taking a frame and saying which coroutine sends it, which only real threads reach. */
class PlyLinkTest {
    @Test
    fun aFrameWithdrawnBeforeItsSendIsKnownIsStillCancelled() = interrupted { link, copy, wakes -> link.withdraw(copy, wakes) }

    @Test
    fun aLinkThatEndsBeforeItsSendIsKnownStillCancelsIt() = interrupted { link, _, wakes -> link.end(wakes) }

    private fun interrupted(interrupt: (PlyLink, PlyLink.Copy, Wakeups) -> Unit) {
        val link = PlyLink(PeerId("peer"), name = 1, hello = { byteArrayOf(0) })
        val copy = PlyLink.Copy(byteArrayOf(1), number = 1, far = 1, recipient = SendCall().Recipient())
        val send = Job()
        val wakes = Wakeups()
        link.offer(copy, wakes)
        assertSame(copy.bytes, link.next(wakes))
        interrupt(link, copy, wakes)
        link.underWay(send, wakes)
        wakes.run()
        assertTrue(send.isCancelled)
    }
}
