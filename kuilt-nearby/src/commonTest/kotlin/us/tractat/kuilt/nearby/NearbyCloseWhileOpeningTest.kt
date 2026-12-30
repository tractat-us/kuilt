@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A session that ends while a connection is opening leaves nothing up on the radio (#4572).
 *
 * Nothing connects over Nearby unless this end has asked for it or accepted it, by name. So whatever was asked for or accepted has to be hung
 * up, and nobody else will: the radio has no stop that takes its connections down with it.
 */
class NearbyCloseWhileOpeningTest {

    /** How far a connection has come when the session ends. */
    private enum class Stage { ASKED_FOR, CONNECTED, GREETING }

    private suspend fun OpeningApi.bringTo(stage: Stage, endpoint: String, test: TestScope) {
        test.runCurrent()
        if (stage >= Stage.CONNECTED) results.emit(ConnectionResult(endpoint, success = true))
        test.runCurrent()
        if (stage < Stage.GREETING) return
        val phone = FarPhone(endpoint, PeerId("far"), test.backgroundScope, toUs = { payloads.emit(PayloadReceived(endpoint, it)) })
        phone.isHeld = true
        phone.greet()
        test.runCurrent()
        payloads.emit(PayloadReceived(endpoint, phone.said.first())) // its Hello, and not that it lets us in
        test.runCurrent()
    }

    @Test
    fun aHostThatClosesHangsUpOnWhomeverItWasLettingIn() = nearbyTest {
        val left = Stage.entries.associateWith { stage ->
            val api = OpeningApi()
            val host = NearbyLoom(api).host(Pattern("room"))
            api.initiated.emit(ConnectionInitiated(ENDPOINT, "joiner"))
            api.bringTo(stage, ENDPOINT, this)
            assertEquals(setOf(ENDPOINT), api.open, "rig: $stage")
            assertEquals(1, host.peers.value.size, "rig: $stage is before anybody is there")

            host.close()
            api.open.toSet()
        }

        assertEquals(Stage.entries.associateWith { emptySet() }, left)
    }

    @Test
    fun aJoinThatIsCancelledHangsUpOnTheHostItWasDialling() = nearbyTest {
        val left = Stage.entries.associateWith { stage ->
            val api = OpeningApi()
            val joining = backgroundScope.launch { NearbyLoom(api).join(NearbyTag("room", ENDPOINT)) }
            runCurrent()
            api.found.emit(EndpointFound(ENDPOINT, "host"))
            runCurrent()
            api.initiated.emit(ConnectionInitiated(ENDPOINT, "host"))
            api.bringTo(stage, ENDPOINT, this)
            assertEquals(setOf(ENDPOINT), api.open, "rig: $stage")
            assertFalse(joining.isCompleted, "rig: $stage")

            joining.cancelAndJoin()
            api.open.toSet()
        }

        assertEquals(Stage.entries.associateWith { emptySet() }, left)
    }

    /** An accept that is under way as the session ends can take effect after that. So the hanging up waits for it. */
    @Test
    fun anAcceptThatIsUnderWayIsHungUpOnceItIsThrough() = nearbyTest {
        val api = OpeningApi()
        val underWay = CompletableDeferred<Unit>()
        api.accepting = underWay
        val host = NearbyLoom(api).host(Pattern("room"))
        api.initiated.emit(ConnectionInitiated(ENDPOINT, "joiner"))
        runCurrent()
        assertEquals(emptySet(), api.open, "rig: it is not through yet")

        val closing = launch { host.close() }
        runCurrent()
        underWay.complete(Unit)
        closing.join()
        runCurrent()

        assertAll(
            { assertEquals(listOf("accepted", "hung up"), api.log) },
            { assertEquals(emptySet(), api.open) },
        )
    }

    /** Nothing holds a link to its window yet, so only the greeting's own limit can end it (#4951). */
    @Test
    fun aGreetingWhoseSendNeverReturnsEndsAtItsLimit() = nearbyTest {
        val api = OpeningApi()
        api.sending = CompletableDeferred()
        val host = NearbyLoom(api, handshakeTimeout = 1.minutes).host(Pattern("room"))
        api.initiated.emit(ConnectionInitiated(ENDPOINT, "joiner"))
        api.bringTo(Stage.CONNECTED, ENDPOINT, this)
        assertEquals(1, api.waiting, "rig: the greeting is with the radio")

        advanceTimeBy(9.9.seconds)
        runCurrent()
        val before = api.open.toSet()
        advanceTimeBy(200.milliseconds)
        runCurrent()

        assertAll(
            { assertEquals(setOf(ENDPOINT), before, "9.9 s in") },
            { assertEquals(emptySet(), api.open, "10.1 s in") },
            { assertEquals(0, api.waiting, "no send is left behind") },
        )
        host.close()
    }

    /** A radio that knows which connections this end has asked for or accepted, and not hung up on. */
    private class OpeningApi : SilentNearbyApi() {
        val found = MutableSharedFlow<EndpointFound>(extraBufferCapacity = 16)
        val initiated = MutableSharedFlow<ConnectionInitiated>(extraBufferCapacity = 16)
        val results = MutableSharedFlow<ConnectionResult>(extraBufferCapacity = 16)
        val payloads = MutableSharedFlow<PayloadReceived>(extraBufferCapacity = 16)
        override val endpointFound: Flow<EndpointFound> = found
        override val connectionInitiated: Flow<ConnectionInitiated> = initiated
        override val connectionResult: Flow<ConnectionResult> = results
        override val payloadReceived: Flow<PayloadReceived> = payloads

        val open = mutableSetOf<String>()
        val log = mutableListOf<String>()

        /** When set, an accept is through once the test completes this, whoever has been cancelled by then. */
        var accepting: CompletableDeferred<Unit>? = null

        /** When set, a send returns once the test completes this. */
        var sending: CompletableDeferred<Unit>? = null

        /** How many sends have not returned. */
        var waiting = 0

        override suspend fun sendBytesPayload(endpointId: String, bytes: ByteArray) {
            waiting++
            try {
                sending?.await()
            } finally {
                waiting--
            }
        }

        override suspend fun requestConnection(displayName: String, endpointId: String) {
            open += endpointId
        }

        override suspend fun acceptConnection(endpointId: String) {
            withContext(NonCancellable) { accepting?.await() }
            log += "accepted"
            open += endpointId
        }

        override suspend fun disconnect(endpointId: String) {
            log += "hung up"
            open -= endpointId
        }
    }

    private companion object {
        const val ENDPOINT = "ep-far"
    }
}
