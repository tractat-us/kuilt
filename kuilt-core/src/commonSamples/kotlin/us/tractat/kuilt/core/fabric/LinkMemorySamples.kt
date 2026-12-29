package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals

/** Samples for [LinkMemory] and [Mesh.addLink] used by `@sample` KDoc tags. Compiled and run as part of commonTest. */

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

/** The app has come back to the front, and [Mesh.peers] still lists [hub]. The link to it may be dead all the same. */
internal suspend fun Mesh.dialAgain(hub: PeerId, dial: suspend () -> Connection): AddedLink {
    val answer = addLink(dial(), redialOf = hub)
    // The hub may have started again meanwhile. It was told on this link what it had forgotten, so the second one wins.
    return if (answer is AddedLink.Duplicate) addLink(dial(), redialOf = hub) else answer
}

@Suppress("unused")
internal fun sampleRedial(): TestResult = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val (phone, hub) = listOf("phone", "hub").map { hubMesh(LinkMemory(PeerId(it)), emptyList(), dispatcher) }
    val dial = suspend { connectionPair().let { (mine, theirs) -> mine.also { backgroundScope.async { hub.addLink(theirs) } } } }
    phone.addLink(dial())

    // The new link takes over from the old one, whether or not that was dead. The hub never leaves `peers`.
    assertEquals<AddedLink>(AddedLink.Live(hub.selfId), phone.dialAgain(hub.selfId, dial))
    assertEquals(setOf(phone.selfId, hub.selfId), phone.peers.value)
    phone.close()
    hub.close()
}
