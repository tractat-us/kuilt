package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals

/** Samples of dialling again, used by `@sample` KDoc tags. Compiled and run as part of commonTest. */

/** What dials. Each dial makes a new session, and nothing is kept from one to the next. */
internal class HubDialer(private val dial: suspend () -> Connection, private val dispatcher: CoroutineContext) {
    suspend fun join(selfId: PeerId): Mesh = peerMesh(selfId, listOf(dial()), dispatcher)
}

@Suppress("unused")
internal fun sampleDialAgain(): TestResult = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val phone = PeerId("phone")
    val hub = hubMesh(PeerId("hub"), emptyList(), dispatcher)
    val dialer = HubDialer(
        dial = { connectionPair().let { (mine, theirs) -> mine.also { backgroundScope.async { hub.addLink(theirs) } } } },
        dispatcher,
    )

    // The phone lets go, and dials again. It says on this link that it has no other, so the hub takes this one.
    dialer.join(phone).close()
    val again = dialer.join(phone)
    assertEquals(setOf(phone, PeerId("hub")), again.peers.value)
}

@Suppress("unused")
internal fun sampleRedial(): TestResult = runTest {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val (phone, hub) = listOf("phone", "hub").map { hubMesh(PeerId(it), emptyList(), dispatcher) }
    val dial = suspend { connectionPair().let { (mine, theirs) -> mine.also { backgroundScope.async { hub.addLink(theirs) } } } }
    phone.addLink(dial())

    // The app has come back to the front, and `peers` still lists the hub. The link to it may be dead all the same. The new link takes over
    // from it, whether or not it was. The hub never leaves `peers`.
    assertEquals<AddedLink>(AddedLink.Live(hub.selfId), phone.addLink(dial(), redialOf = hub.selfId))
    assertEquals(setOf(phone.selfId, hub.selfId), phone.peers.value)
    phone.close()
    hub.close()
}
