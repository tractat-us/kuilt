@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** [NamedMux.loom]: a loom whose every weave is a channel of a seam already woven (#4386). */
class NamedMuxLoomTest {

    private val byName: (Rendezvous) -> String = { rendezvous ->
        when (rendezvous) {
            is Rendezvous.New -> rendezvous.pattern.sessionName
            is Rendezvous.Existing -> rendezvous.tag.sessionName
        }
    }

    @Test
    fun `weaving a name again hands back the open channel`() = runTest(UnconfinedTestDispatcher()) {
        val mux = NamedMux(InMemoryLoom().host(Pattern("lobby")), backgroundScope)
        val loom = mux.loom(byName)
        val hosted = loom.host(Pattern("table/7"))
        val joined = loom.join(InMemoryTag("table/7"))
        val other = loom.host(Pattern("table/8"))
        assertAll(
            { assertSame(hosted, joined, "a join of the same name is the same channel") },
            { assertSame(hosted, mux.channel("table/7"), "the channel is the mux's own view of that name") },
            { assertNotSame(hosted, other, "another name is another channel") },
        )
    }

    @Test
    fun `a closed channel opens afresh and a stale close leaves the fresh one live`() = runTest(UnconfinedTestDispatcher()) {
        val mesh = InMemoryLoom()
        val muxA = NamedMux(mesh.host(Pattern("lobby")), backgroundScope)
        val muxB = NamedMux(mesh.join(InMemoryTag("lobby")), backgroundScope)
        val loomA = muxA.loom(byName)
        val first = loomA.host(Pattern("table/7"))
        first.close()
        val fresh = loomA.host(Pattern("table/7"))
        first.close()

        val received = async { fresh.incoming.first() }
        muxB.channel("table/7").broadcast(byteArrayOf(7))
        val carried = received.await().toByteArray().toList()
        assertAll(
            { assertIs<SeamState.Torn>(first.state.value, "precondition: the first sitting's channel is closed") },
            { assertNotSame(first, fresh, "a weave after a close opens a fresh channel, not the closed one") },
            { assertIs<SeamState.Woven>(fresh.state.value, "the fresh channel is live, and the stale close did not reach it") },
            { assertEquals(listOf<Byte>(7), carried, "the fresh channel carries the name's frames") },
        )
    }

    @Test
    fun `a channel torn with its seam is handed back torn`() = runTest(UnconfinedTestDispatcher()) {
        val mux = NamedMux(InMemoryLoom().host(Pattern("lobby")), backgroundScope)
        val loom = mux.loom(byName)
        val hosted = loom.host(Pattern("table/7"))
        mux.closeBase()
        val again = loom.join(InMemoryTag("table/7"))
        assertAll(
            { assertSame(hosted, again, "nothing fresh can open on a dead seam, so the weave is the channel it had") },
            { assertIs<SeamState.Torn>(again.state.value, "and it reads torn") },
        )
    }

    @Test
    fun `a weave presents the seam's own id and refuses any other`() = runTest(UnconfinedTestDispatcher()) {
        val seam = InMemoryLoom().host(Pattern("lobby"))
        val loom = NamedMux(seam, backgroundScope).loom(byName)
        val asItself = loom.weave(Rendezvous.Existing(InMemoryTag("table/7"), seam.selfId))
        val refused = try {
            loom.weave(Rendezvous.Existing(InMemoryTag("table/7"), PeerId("someone-else")))
            null
        } catch (refusal: IllegalArgumentException) {
            refusal
        }
        assertAll(
            { assertEquals(seam.selfId, asItself.selfId, "naming the seam's own id is allowed, and presents it") },
            {
                assertIs<IllegalArgumentException>(refused, "a channel cannot present an id its seam does not have")
            },
        )
    }

    @Test
    fun `the loom's capability is its seam's`() = runTest(UnconfinedTestDispatcher()) {
        val seam = InMemoryLoom().host(Pattern("lobby"))
        assertEquals(seam.capability.value, NamedMux(seam, backgroundScope).loom(byName).capability())
    }

    /**
     * A closed channel stops reading: its reader and its two pumps end with it, so a name sat at and
     * left many times leaves nothing running behind. Counted as the coroutines under the mux's scope,
     * since every view's work is a child of it.
     */
    @Test
    fun `a closed channel leaves nothing running`() = runTest(UnconfinedTestDispatcher()) {
        val mux = NamedMux(InMemoryLoom().host(Pattern("lobby")), backgroundScope)
        val loom = mux.loom(byName)
        val scopeJob = backgroundScope.coroutineContext.job
        runCurrent()
        val before = scopeJob.children.count()
        val sitting = loom.host(Pattern("table/7"))
        runCurrent()
        val open = scopeJob.children.count()
        sitting.close()
        runCurrent()
        val after = scopeJob.children.count()
        assertAll(
            { assertTrue(open > before, "precondition: an open channel runs work under the mux's scope, $before then $open") },
            { assertEquals(before, after, "a closed channel's work has ended, $open while open") },
        )
    }
}
