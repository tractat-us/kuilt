package us.tractat.kuilt.nearby

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * What happens when one of the radio's own event streams fails (#3072). [NearbyApi] is public, so a
 * binding may be anybody's, and its flows can throw.
 *
 * Nothing further can be heard on a failed stream. So the `join` or the seam that was reading it has to
 * say so. Before the fix the exception went to the uncaught handler, which ends the process on
 * Kotlin/Native, and the `join` or the seam it belonged to waited for ever.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class NearbyLostEventStreamTest {

    @Test
    fun aDiscoveryStreamThatFailsFailsTheJoin() = streamTest { api ->
        val joining = async { runCatchingFailure { NearbyLoom(api).join(NearbyTag("device", "ep")) } }
        runCurrent()
        assertTrue(joining.isActive, "rig: nothing has been found, so the join is waiting on discovery")

        api.found.fail()
        val outcome = joining.settled()

        assertAll(
            { assertIs<NearbyEventStreamLostException>(outcome, "the join must fail, and say why") },
            { assertEquals(1, api.discoveryStops, "and stop the discovery it started") },
        )
    }

    /** The radio may refuse its stream at once, while discovery is still starting. */
    @Test
    fun aDiscoveryStreamThatIsAlreadyLostFailsTheJoin() = streamTest { api ->
        api.found.fail()

        val joining = async { runCatchingFailure { NearbyLoom(api).join(NearbyTag("device", "ep")) } }

        assertIs<NearbyEventStreamLostException>(joining.settled(), "the join must fail, and say why")
    }

    /** Nothing that the far end says would be heard. The handshake's own clock used to end this, after 30 s and with no word of the cause. */
    @Test
    fun aPayloadStreamThatFailsDuringTheHandshakeFailsTheJoinAtOnce() = streamTest { api ->
        api.isDeafToAccepts = true
        val began = testScheduler.currentTime
        NearbyLoom(api).host(Pattern("device"))
        val joining = async { runCatchingFailure { NearbyLoom(api).join(NearbyTag("device", "ep")) } }
        runCurrent()
        assertTrue(joining.isActive, "rig: the radio has not connected them yet")

        api.payloads.fail()
        val outcome = joining.settled()

        assertAll(
            { assertIs<NearbyEventStreamLostException>(outcome) },
            { assertEquals("the radio service died", outcome?.cause?.message) },
            { assertEquals(began, testScheduler.currentTime) },
        )
    }

    @Test
    fun aLossStreamThatFailsTearsTheSeam() = assertTearsBothSeams { it.losses }

    @Test
    fun aPayloadStreamThatFailsTearsTheSeam() = assertTearsBothSeams { it.payloads }

    @Test
    fun aDisconnectStreamThatFailsTearsTheSeam() = assertTearsBothSeams { it.disconnects }

    /** Both ends read one radio here, so losing a stream tears both, each for its own loss. */
    private fun assertTearsBothSeams(stream: (LosableApi) -> Losable): TestResult = streamTest { api ->
        val loom = NearbyLoom(api)
        val host = loom.host(Pattern("device"))
        val joiner = loom.join(NearbyTag("device", "ep"))
        runCurrent()
        val seams = listOf(host, joiner)
        assertAll(
            { assertIs<SeamState.Woven>(host.state.value, "rig: the host is up") },
            { assertIs<SeamState.Woven>(joiner.state.value, "rig: and so is the joiner") },
        )
        val incoming = seams.map { seam -> async { seam.incoming.toList() } }
        runCurrent()

        stream(api).fail()
        runCurrent()

        assertAll(
            { assertTornByTheLoss(host) },
            { assertTornByTheLoss(joiner) },
            { assertTrue(incoming.all { it.isCompleted }, "incoming must complete, not go quiet") },
            {
                assertEquals(
                    setOf(FakeNearbyRadio.ADVERTISER_SEES_DISCOVERER_AS, FakeNearbyRadio.DISCOVERER_SEES_ADVERTISER_AS),
                    api.disconnected.toSet(),
                    "and each seam must take its radio link down",
                )
            },
        )
        incoming.forEach { it.cancel() }
    }

    private fun assertTornByTheLoss(seam: Seam) {
        val reason = assertIs<SeamState.Torn>(seam.state.value, "a deaf seam must not look healthy").reason
        assertIs<NearbyEventStreamLostException>(assertIs<CloseReason.Error>(reason).throwable)
    }

    // ── Harness ───────────────────────────────────────────────────────────────

    private fun streamTest(body: suspend TestScope.(LosableApi) -> Unit): TestResult =
        nearbyTest { body(LosableApi()) }

    /** [block]'s failure as a value, so that a failed `join` does not fail the test that is watching it. */
    private suspend fun runCatchingFailure(block: suspend () -> Unit): Throwable? =
        try {
            supervisorScope { block() }
            null
        } catch (failure: NearbyEventStreamLostException) {
            failure
        }

    /** Reds on a hang by name, instead of running into the wedge backstop. */
    private suspend fun Deferred<Throwable?>.settled(): Throwable? =
        withTimeoutOrNull(1.minutes) { await() }.also { cancel() }

    /** A switch that makes every collection of one stream fail, now or later. */
    private class Losable {
        private val lost = CompletableDeferred<Unit>()

        fun fail() {
            lost.complete(Unit)
        }

        /** [source] until the switch is thrown. Subscribes to [source] before its first suspension. */
        fun <T> over(source: Flow<T>): Flow<T> = flow {
            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    lost.await()
                    throw IllegalStateException("the radio service died")
                }
                source.collect { emit(it) }
            }
        }
    }

    /** [FakeNearbyApi], with streams that can be lost and a record of what was released. */
    private class LosableApi(private val radio: FakeNearbyApi = FakeNearbyApi(FakeNearbyRadio())) : NearbyApi by radio {
        val found = Losable()
        val payloads = Losable()
        val losses = Losable()
        val disconnects = Losable()
        val disconnected = mutableListOf<String>()
        var discoveryStops = 0

        /** While true, accepting a connection does nothing, so none is ever made. */
        var isDeafToAccepts = false

        override val endpointFound: Flow<EndpointFound> = found.over(radio.endpointFound)
        override val payloadReceived: Flow<PayloadReceived> = payloads.over(radio.payloadReceived)
        override val payloadLost: Flow<PayloadLost> = losses.over(radio.payloadLost)
        override val endpointDisconnected: Flow<EndpointDisconnected> = disconnects.over(radio.endpointDisconnected)

        override suspend fun acceptConnection(endpointId: String) {
            if (!isDeafToAccepts) radio.acceptConnection(endpointId)
        }

        override suspend fun stopDiscovery() {
            discoveryStops++
        }

        /** Suspends first, as a radio call may, so a release made on a cancelled scope is not recorded. */
        override suspend fun disconnect(endpointId: String) {
            yield()
            disconnected += endpointId
            radio.disconnect(endpointId)
        }
    }
}
