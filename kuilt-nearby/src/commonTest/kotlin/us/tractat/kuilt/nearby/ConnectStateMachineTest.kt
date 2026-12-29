@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.nearby

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** The radio's handshake (initiate, accept, result), and then the greeting. [NearbyHostAcceptanceTest] drives it through the loom. */
class ConnectStateMachineTest {

    private class ScriptedApi : SilentNearbyApi() {
        override val connectionInitiated = MutableSharedFlow<ConnectionInitiated>(extraBufferCapacity = 8)
        override val connectionResult = MutableSharedFlow<ConnectionResult>(extraBufferCapacity = 8)
        override val endpointDisconnected = MutableSharedFlow<EndpointDisconnected>(extraBufferCapacity = 8)

        /** What happened, in order. */
        val log = mutableListOf<String>()

        override suspend fun acceptConnection(endpointId: String) {
            log += "accept $endpointId"
        }

        override suspend fun disconnect(endpointId: String) {
            log += "disconnect $endpointId"
        }

        suspend fun connects(endpointId: String) {
            connectionInitiated.emit(ConnectionInitiated(endpointId, "far"))
            connectionResult.emit(ConnectionResult(endpointId, success = true))
        }
    }

    private fun machineFor(api: ScriptedApi, endpointId: String? = "ep") =
        ConnectStateMachine(
            selfId = PeerId("me"),
            api = api,
            endpointId = endpointId,
            handshakeTimeout = TIMEOUT,
            connect = {
                api.log += "connect $it"
                NearbyConnection(it, api)
            },
        )

    private suspend fun TestScope.run(
        api: ScriptedApi,
        endpointId: String? = "ep",
        trigger: suspend () -> Unit = { api.connects("ep") },
        greet: suspend (NearbyConnection) -> Unit = { api.log += "greet ${it.endpointId}" },
    ) = machineFor(api, endpointId).run(backgroundScope, trigger, greet)

    @Test
    fun aDialledEndpointIsGreetedOnceItIsConnected() = nearbyTest {
        val api = ScriptedApi()

        run(api)

        assertEquals(listOf("connect ep", "accept ep", "greet ep"), api.log)
    }

    /** What an endpoint sends is kept from its connection's start on, so that has to come before the accept. */
    @Test
    fun anIncomingEndpointIsClaimedBeforeItIsAccepted() = nearbyTest {
        val api = ScriptedApi()
        backgroundScope.launch { api.connects("ep") }

        run(api, endpointId = null, trigger = {})

        assertEquals(listOf("connect ep", "accept ep", "greet ep"), api.log)
    }

    @Test
    fun aRejectionFailsAndHangsUp() = nearbyTest {
        val api = ScriptedApi()

        assertFailsWith<ConnectionFailedException> {
            run(api, trigger = {
                api.connectionInitiated.emit(ConnectionInitiated("ep", "far"))
                api.connectionResult.emit(ConnectionResult("ep", success = false, reason = "rejected"))
            })
        }

        assertEquals(listOf("connect ep", "accept ep", "disconnect ep"), api.log)
    }

    /** A plain failure and not a `TimeoutCancellationException`, which would cancel the caller rather than fail it (`Loom.weave`). */
    @Test
    fun aHandshakeWithNoAnswerFailsAtItsBound() = nearbyTest {
        val api = ScriptedApi()

        assertFailsWith<ConnectionFailedException> { run(api, trigger = {}) }

        assertAll(
            { assertEquals(TIMEOUT.inWholeMilliseconds, currentTime) },
            { assertEquals(listOf("connect ep", "disconnect ep"), api.log) },
        )
    }

    /** The bound is on the whole of it. */
    @Test
    fun aGreetingWithNoAnswerFailsAtTheSameBound() = nearbyTest {
        val api = ScriptedApi()

        assertFailsWith<ConnectionFailedException> { run(api, greet = { awaitCancellation() }) }

        assertAll(
            { assertEquals(TIMEOUT.inWholeMilliseconds, currentTime) },
            { assertEquals("disconnect ep", api.log.last()) },
        )
    }

    /** The far end's greeting can be done as the clock runs out. The link is on the seam by then, so nobody may hang up. */
    @Test
    fun aGreetingThatReturnsAsTheClockRunsOutCounts() = nearbyTest {
        val api = ScriptedApi()

        run(api, greet = {
            try {
                awaitCancellation()
            } catch (_: kotlinx.coroutines.CancellationException) {
                // As `addLink` does when it had the link already.
            }
        })

        assertEquals(listOf("connect ep", "accept ep"), api.log)
    }

    @Test
    fun aGreetingThatFailsHangsUpAndSaysWhy() = nearbyTest {
        val api = ScriptedApi()

        assertFailsWith<ConnectionFailedException> { run(api, greet = { throw ConnectionFailedException(it.endpointId, "no") }) }

        assertEquals("disconnect ep", api.log.last())
    }

    /** A host with nobody there waits as long as it takes. */
    @Test
    fun theClockDoesNotRunBeforeThereIsAnEndpoint() = nearbyTest {
        val api = ScriptedApi()
        val running = backgroundScope.launch { run(api, endpointId = null, trigger = {}) }
        runCurrent()

        advanceTimeBy(TIMEOUT * 10)
        api.connects("ep")
        running.join()

        assertEquals(listOf("connect ep", "accept ep", "greet ep"), api.log)
    }

    private companion object {
        val TIMEOUT = 3.seconds
    }
}
