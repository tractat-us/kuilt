package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals

/** Samples for [LinkMemory] used by `@sample` KDoc tags. Compiled and run as part of commonTest. */

/** What dials: it keeps its memory for as long as it lives, and each dial makes a new session. */
internal class HubDialer(private val dial: suspend () -> Connection, private val dispatcher: CoroutineContext) {
    // Made here, and not in [join]. A memory made for each dial has nothing to say.
    private val memories = LinkMemories()

    suspend fun join(selfId: PeerId): Mesh = peerMesh(memories.of(selfId), listOf(dial()), dispatcher)
}

@Suppress("unused")
internal fun sampleLinkMemory(): TestResult = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val phone = PeerId("phone")
    val hub = hubMesh(LinkMemory(PeerId("hub")), emptyList(), dispatcher)
    val dialer = HubDialer(
        dial = { connectionPair().let { (mine, theirs) -> mine.also { backgroundScope.async { hub.addLink(theirs) } } } },
        dispatcher,
    )

    // The phone lets go, and dials again. The hub hears that this link is the later one.
    dialer.join(phone).close()
    val again = dialer.join(phone)
    assertEquals(setOf(phone, PeerId("hub")), again.peers.value)
}
