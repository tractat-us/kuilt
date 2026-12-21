package us.tractat.kuilt.nw

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.discovery.discoveryRoster
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** What [NwPeerDiscoverySource] does beyond the shared discovery contract (#4355). */
@OptIn(ExperimentalCoroutinesApi::class)
class NwPeerDiscoverySourceTest {

    private fun TestScope.loom(api: FakeNwApi, id: String, seed: Int) =
        NwLoom(api, serviceType = DISCOVERY_TYPE, selfId = PeerId(id), random = Random(seed))

    private fun FakeNwRadio.phone(id: String) =
        FakeNwApi(this, deviceId = "$id-phone", serviceName = id, peerId = id)

    @Test
    fun browsingBesideALiveWeaveLeavesTheWeaveAlone() = runTest {
        val rig = NwDiscoverySourceRig()
        val aliceApi = rig.radio.phone("alice")
        val bobApi = rig.radio.phone("bob")
        val alice = async { loom(aliceApi, "alice", 0).join(InMemoryTag("lobby")) }
        val bob = async { loom(bobApi, "bob", 1).join(InMemoryTag("lobby")) }
        val seam = alice.await()
        val bobSeam = bob.await()
        assertTrue(rig.radio.isBrowsing(aliceApi.deviceId), "rig: the weave must be browsing before")
        assertEquals(1, aliceApi.startListeningCalls, "rig: the weave must be advertising before")
        assertEquals(emptyList(), rig.sessions, "nothing runs while nobody collects")

        // Both feeds, as discoveryRoster collects them.
        val seen = mutableListOf<NwPeerTag>()
        val feeds = listOf(
            launch { rig.source.discoveries().toList(seen) },
            launch { rig.source.departures().toList(mutableListOf()) },
        )
        runCurrent()
        assertEquals(2, rig.browsing().size, "rig: each collection must have a browser of its own")
        assertEquals(
            seam.peers.value.map { it.value }.toSet(),
            seen.map { it.peerKey }.toSet(),
            "a peerKey is the id the woven seam shows, this device's own included",
        )

        feeds.forEach { it.cancel() }
        runCurrent()

        // The weave's browser is not merely registered: a newcomer is still found, dialled and woven.
        val carolSeam = async { loom(rig.radio.phone("carol"), "carol", 2).join(InMemoryTag("lobby")) }.await()
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), rig.browsing(), "cancelling must stop the source's browsers") },
            { assertEquals(listOf(0, 0), rig.sessions.map { it.startListeningCalls }, "never listens") },
            { assertEquals(listOf(0, 0), rig.sessions.map { it.connectCalls }, "never dials") },
            { assertTrue(rig.radio.isBrowsing(aliceApi.deviceId), "the weave must still be browsing") },
            { assertEquals(0, aliceApi.stopBrowsingCalls, "the weave's browser was stopped") },
            { assertEquals(0, aliceApi.stopListeningCalls, "the weave's listener was stopped") },
            { assertEquals(setOf("alice", "bob", "carol"), seam.peers.value.map { it.value }.toSet()) },
        )
        listOf(seam, bobSeam, carolSeam).forEach { it.close() }
    }

    @Test
    fun aCancellationThatLandsDuringTheStartStillStopsTheBrowser() = runTest {
        val rig = NwDiscoverySourceRig { fake ->
            object : NwBrowseApi by fake {
                override suspend fun startBrowsing(serviceType: String) {
                    fake.startBrowsing(serviceType)
                    awaitCancellation()
                }
            }
        }
        val collecting = launch { rig.source.discoveries().collect { } }
        runCurrent()
        assertEquals(1, rig.browsing().size, "rig: the browser must be up with its start still running")

        collecting.cancel()
        runCurrent()

        assertEquals(emptyList(), rig.browsing(), "the browser outlived its collection")
    }

    @Test
    fun aPeerAlreadyAdvertisingWhenTheBrowserStartsIsFound() = runTest {
        val rig = NwDiscoverySourceRig()
        rig.radio.phone("alice").startListening("alice", DISCOVERY_TYPE)

        assertEquals(NwPeerTag(peerKey = "alice", sessionName = "alice"), rig.source.discoveries().first())
        assertEquals(emptyList(), rig.browsing(), "a collection that completes must stop its browser too")
    }

    @Test
    fun aPeerIsListedOnlyOnceItsIdIsKnown() = runTest {
        val rig = NwDiscoverySourceRig()
        val late = FakeNwApi(rig.radio, "alice-phone", "alice (2)", peerId = "alice", txtResolvedOnAdvertise = false)
        val seen = mutableListOf<NwPeerTag>()
        val collecting = launch { rig.source.discoveries().toList(seen) }
        rig.awaitBrowsing()

        late.startListening("alice (2)", DISCOVERY_TYPE)
        runCurrent()
        assertEquals(emptyList(), seen, "the name is not the peer's id")

        rig.radio.resolveTxt("alice-phone")
        runCurrent()
        assertEquals(listOf(NwPeerTag(peerKey = "alice", sessionName = "alice (2)")), seen)
        collecting.cancel()
    }

    @Test
    fun aGoodbyeThatNamesOnlyTheServiceStillDepartsUnderThePeersId() = runTest {
        val gone = departuresOf { browser ->
            browser.emitEndpointFound(NwEndpoint("alice", "alice (2)"))
            browser.emitEndpointLost(NwEndpoint("alice (2)", "alice (2)", identityResolved = false))
        }
        assertEquals(listOf("alice"), gone)
    }

    @Test
    fun aGoodbyeWhoseSightingWasMissedUsesTheIdItCarries() = runTest {
        val gone = departuresOf { browser ->
            browser.emitEndpointLost(NwEndpoint("alice", "alice"))
            browser.emitEndpointLost(NwEndpoint("bob (2)", "bob (2)", identityResolved = false))
        }
        assertEquals(listOf("alice"), gone, "bob's id was never known, so he was never listed either")
    }

    @Test
    fun aRenamedPeerHasNotLeftUntilItsLastNameGoes() = runTest {
        val gone = departuresOf { browser ->
            browser.emitEndpointFound(NwEndpoint("alice", "alice"))
            browser.emitEndpointFound(NwEndpoint("alice", "alice (2)"))
            runCurrent()
            browser.emitEndpointLost(NwEndpoint("alice", "alice"))
        }
        assertEquals(emptyList(), gone)

        val goneAtLast = departuresOf { browser ->
            browser.emitEndpointFound(NwEndpoint("alice", "alice"))
            browser.emitEndpointFound(NwEndpoint("alice", "alice (2)"))
            runCurrent()
            browser.emitEndpointLost(NwEndpoint("alice", "alice"))
            browser.emitEndpointLost(NwEndpoint("alice", "alice (2)"))
        }
        assertEquals(listOf("alice"), goneAtLast)
    }

    @Test
    fun aNameTakenOverByAnotherPeerDepartsTheOneItBelongedTo() = runTest {
        val gone = departuresOf { browser ->
            browser.emitEndpointFound(NwEndpoint("alice", "lobby"))
            browser.emitEndpointFound(NwEndpoint("bob", "lobby"))
        }
        assertEquals(listOf("alice"), gone)
    }

    @Test
    fun aPeerThatReallyLeavesIsReportedAfterTheGraceAndHoldsUpNobodyElse() = runTest {
        val rig = NwDiscoverySourceRig()
        val gone = mutableListOf<Pair<String, Duration>>()
        val collecting = launch { rig.source.departures().collect { gone += it to now() } }
        rig.awaitBrowsing()
        val browser = rig.sessions.single()
        val start = now()

        browser.comeAndGo("alice")
        delay(DEPARTURE_GRACE / 2)
        browser.comeAndGo("bob")
        delay(LONG_AFTER)

        assertEquals(
            listOf("alice" to DEPARTURE_GRACE, "bob" to DEPARTURE_GRACE * 1.5),
            gone.map { (id, at) -> id to at - start },
            "each peer waits out its own grace and no other's",
        )
        collecting.cancel()
    }

    @Test
    fun aPeerThatReturnsWithinTheGraceHasNotLeft() = runTest {
        val gone = departuresOf { browser ->
            browser.comeAndGo("alice")
            delay(DEPARTURE_GRACE - 1.milliseconds)
            browser.emitEndpointFound(NwEndpoint("alice", "alice"))
        }
        assertEquals(emptyList(), gone)
    }

    @Test
    fun aSecondAbsenceGetsAFullGraceOfItsOwn() = runTest {
        val gone = departuresOf { browser ->
            browser.comeAndGo("alice")
            delay(DEPARTURE_GRACE / 2)
            browser.comeAndGo("alice")
            delay(DEPARTURE_GRACE - 1.milliseconds) // past the first grace, just inside the second
            browser.emitEndpointFound(NwEndpoint("alice", "alice"))
        }
        assertEquals(emptyList(), gone)
    }

    @Test
    fun aRenamedPeerStaysInTheRoster() = runTest {
        val rig = NwDiscoverySourceRig()
        val alice = rig.radio.phone("alice")
        val roster = discoveryRoster(listOf(rig.source), backgroundScope)
        rig.awaitBrowsing()
        alice.startListening("alice", DISCOVERY_TYPE)
        runCurrent()
        assertEquals(setOf<Tag>(NwPeerTag("alice", "alice")), roster.value, "rig: listed before the rename")

        rig.radio.renameService(alice.deviceId, "alice (2)")
        delay(LONG_AFTER)

        assertEquals(setOf<Tag>(NwPeerTag("alice", "alice (2)")), roster.value)
    }

    @Test
    fun aBurstThatEndsWithThePeerUpKeepsItInTheRoster() = runTest {
        val rig = NwDiscoverySourceRig()
        val roster = discoveryRoster(listOf(rig.source), backgroundScope)
        rig.awaitBrowsing()
        val alice = NwEndpoint("alice", "alice")
        rig.sessions.forEach { it.emitEndpointFound(alice) }
        runCurrent()
        assertEquals(setOf<Tag>(NwPeerTag("alice", "alice")), roster.value, "rig: listed before the burst")

        // Nothing is collected between these, so a source that reads arrivals and goodbyes separately
        // sees both arrivals first and the goodbye last.
        rig.sessions.forEach { browser ->
            browser.emitEndpointFound(NwEndpoint("bob", "bob"))
            browser.emitEndpointLost(alice)
            browser.emitEndpointFound(alice)
        }
        delay(LONG_AFTER)

        assertEquals(setOf("alice", "bob"), roster.value.map { it.peerKey }.toSet())
    }

    private suspend fun FakeNwApi.comeAndGo(id: String) {
        emitEndpointFound(NwEndpoint(id, id))
        emitEndpointLost(NwEndpoint(id, id))
    }

    private fun TestScope.now(): Duration = testScheduler.currentTime.milliseconds

    /** Collect `departures()` while [drive] feeds its browser, and return what it emitted. */
    private suspend fun TestScope.departuresOf(drive: suspend (FakeNwApi) -> Unit): List<String> {
        val rig = NwDiscoverySourceRig()
        val gone = mutableListOf<String>()
        val collecting = launch { rig.source.departures().toList(gone) }
        rig.awaitBrowsing()
        val browser = rig.sessions.single()
        drive(browser)
        delay(LONG_AFTER)
        collecting.cancel()
        runCurrent()
        assertFalse(rig.radio.isBrowsing(browser.deviceId))
        return gone
    }

    private companion object {
        /** Virtual time by which anything the source was still going to do has happened. */
        val LONG_AFTER = 1.minutes
    }
}
