package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A frame comes in pieces, since one receive of a real binding brings 64 KiB at most. All connections share the binding's one stream, so the
 * pieces of one frame have those of other connections between them. `NwConnectionTest` has the pieces of a single connection.
 */
class NwChunkedReceiveTest {

    @Test
    fun piecesOfManyConnectionsAreEachPutTogetherForTheirOwn() = nwTest {
        val radio = FakeNwRadio().also { it.maxChunkBytes = CHUNK }
        val apis = List(3) { FakeNwApi(radio, deviceId = "dev-$it", serviceName = "svc-$it") }
        val (hub, first, late) = apis.mapIndexed { n, api -> NwSeam(PeerId("peer-$n"), api, seamScope(), Random(n)) }
        val pieces = mutableListOf<NwConnectionId>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { apis[0].bytesDeliveredForTest.collect { pieces += it.connectionId } }
        val heard = mutableListOf<Pair<String?, String>>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { hub.incoming.collect { heard += it.sender?.value to it.decodeToString() } }
        testScheduler.runCurrent()
        apis[1].connect(NwEndpoint(id = "ep-dev-0", serviceName = "svc-0"))
        assertTrue(pumpUntil { hub.peers.value.size == 2 }, "the first peer is not in")

        // The late one greets while the first one's frames are on their way.
        val sent = List(20) { "$it ".repeat(30) }
        backgroundScope.launch { sent.forEach { first.broadcast(it.encodeToByteArray()) } }
        backgroundScope.launch { apis[2].connect(NwEndpoint(id = "ep-dev-0", serviceName = "svc-0")) }
        backgroundScope.launch { sent.forEach { late.sendWhenMet(hub.selfId, it) } }
        assertTrue(pumpUntil { heard.size == 2 * sent.size }, "only ${heard.size} frames came")

        assertAll(
            { assertEquals(sent, heard.filter { it.first == "peer-1" }.map { it.second }) },
            { assertEquals(sent, heard.filter { it.first == "peer-2" }.map { it.second }) },
            { assertTrue(pieces.size > 10 * heard.size, "rig: the frames came whole, in ${pieces.size} pieces") },
            { assertTrue(pieces.zipWithNext().count { (one, next) -> one != next } > 10, "rig: the pieces of the two did not mix") },
        )
    }

    private suspend fun NwSeam.sendWhenMet(peer: PeerId, text: String) {
        peers.first { peer in it }
        sendTo(peer, text.encodeToByteArray())
    }

    private companion object {
        /** Less than any frame, and more than a length. */
        const val CHUNK = 8
    }
}
