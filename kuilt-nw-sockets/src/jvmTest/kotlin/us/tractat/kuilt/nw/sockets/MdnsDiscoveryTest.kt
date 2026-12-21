@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // virtual time

package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.test.assertAll
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Several networks as one, over pretend ones, on virtual time. */
class MdnsDiscoveryTest {
    private val wifi = network("wlan0", index = 3, "192.168.1.20")
    private val cable = network("eth0", index = 2, "10.0.0.7")
    private val mdns = FakeMdns(wifi, cable)
    private val us = Advertisement(SERVICE_TYPE, name = "desktop", port = 4242, peerId = "desktop")

    /** Every call that may block takes this long, so that what must wait for one is seen to. */
    private val callTime = 100.milliseconds

    private val TestScope.discovery get() = mdns.discovery(SlowThreads(backgroundScope, callTime))

    /** Collects in the background, and gives what has arrived so far. */
    private fun <T> TestScope.collecting(flow: Flow<T>): List<T> =
        mutableListOf<T>().also { got -> backgroundScope.launch { flow.toList(got) } }

    /** Long enough for responders to open and be told what to do. */
    private fun TestScope.settle(time: Duration = 1.seconds) {
        advanceTimeBy(time)
        runCurrent()
    }

    private fun found(name: String, vararg addresses: String, peerId: String? = name) =
        PeerSighting.Found(FoundPeer(name, peerId, addresses.map { InetSocketAddress(it, 7000) }))

    @Test
    fun aPeerOnTwoNetworksIsLostOnlyWithTheLast() = runTest {
        val seen = collecting(discovery.browse(SERVICE_TYPE))
        settle()
        mdns.on(wifi).hears(found("phone", "192.168.1.30"))
        settle()
        mdns.on(cable).hears(found("phone", "10.0.0.30"))
        settle()
        mdns.on(wifi).hears(PeerSighting.Lost("phone"))
        settle()
        mdns.on(cable).hears(PeerSighting.Lost("phone"))
        settle()
        assertEquals(
            listOf(
                found("phone", "192.168.1.30"),
                found("phone", "192.168.1.30", "10.0.0.30"),
                found("phone", "10.0.0.30"),
                PeerSighting.Lost("phone"),
            ),
            seen,
        )
    }

    @Test
    fun oneLinkLocalAddressOnTwoInterfacesIsTwoPlaces() = runTest {
        val seen = collecting(discovery.browse(SERVICE_TYPE))
        settle()
        mdns.on(wifi).hears(found("phone", "fe80::1%3"))
        mdns.on(cable).hears(found("phone", "fe80::1%2"))
        settle()
        val last = assertIs<PeerSighting.Found>(seen.last())
        assertEquals(2, last.peer.addresses.map { it.place() }.toSet().size, "${last.peer.addresses}")
    }

    @Test
    fun leavingANetworkLosesWhoeverWasOnlyThere() = runTest {
        val seen = collecting(discovery.browse(SERVICE_TYPE))
        settle()
        val left = mdns.on(wifi)
        left.hears(found("phone", "192.168.1.30"))
        left.hears(found("tablet", "192.168.1.31"))
        mdns.on(cable).hears(found("tablet", "10.0.0.31"))
        settle()
        mdns.here = listOf(cable)
        settle(NETWORK_CHECK + 1.seconds)
        left.hears(found("phone", "192.168.1.30")) // a thread that was already on its way
        settle()
        assertAll(
            { assertEquals(listOf(PeerSighting.Lost("phone"), found("tablet", "10.0.0.31")), seen.takeLast(2)) },
            { assertTrue(left.isClosed) },
        )
    }

    @Test
    fun aNewNetworkIsJoinedAndTheOldOneOnThatInterfaceIsClosedFirst() = runTest {
        val names = collecting(discovery.advertise(us))
        settle()
        val before = mdns.on(wifi).also { it.publishedName = "desktop" }
        val elsewhere = network("wlan0", index = 3, "172.16.5.5")
        mdns.here = listOf(elsewhere)
        settle(NETWORK_CHECK * 3) // FakeMdns refuses two at once on one interface
        assertAll(
            { assertTrue(before.isClosed) },
            { assertEquals(us, mdns.on(elsewhere).published) },
            { assertEquals(listOf("desktop"), names, "a name that did not change is not news") },
        )
    }

    @Test
    fun theNameIsReportedOnceAccepted() = runTest {
        val names = collecting(discovery.advertise(us))
        settle()
        val beforehand = names.toList()
        mdns.on(wifi).publishedName = "desktop"
        settle()
        mdns.on(cable).publishedName = "desktop"
        settle()
        assertAll(
            { assertEquals(us, mdns.on(wifi).published) },
            { assertEquals(emptyList(), beforehand) },
            { assertEquals(listOf("desktop"), names) },
        )
    }

    @Test
    fun aNameAlteredOnAnyNetworkIsTheOneReported() = runTest {
        val names = collecting(discovery.advertise(us))
        settle()
        mdns.opened.forEach { it.publishedName = "desktop" }
        settle()
        mdns.on(cable).publishedName = null // contested, and being settled
        settle()
        val whileContested = names.toList()
        mdns.on(cable).publishedName = "desktop (2)"
        settle()
        assertAll(
            { assertEquals(listOf("desktop"), whileContested) },
            { assertEquals(listOf("desktop", "desktop (2)"), names) },
        )
    }

    @Test
    fun advertisingEndsOnlyOnceEveryNetworkHasWithdrawnTheName() = runTest {
        val advertising = launch { discovery.advertise(us).collect {} }
        settle()
        assertEquals(2, mdns.opened.size, "the rig: both networks publish")
        advertising.cancelAndJoin()
        assertEquals(listOf(true, true), mdns.opened.map { it.isClosed })
    }

    @Test
    fun cancelledWhileOpeningItStillClosesWhatItOpened() = runTest {
        val browsing = launch { discovery.browse(SERVICE_TYPE).collect {} }
        while (mdns.opened.isEmpty()) advanceTimeBy(1.milliseconds)
        browsing.cancelAndJoin()
        assertEquals(listOf(true, true), mdns.opened.map { it.isClosed })
    }

    @Test
    fun aResponderThatBreaksIsReplaced() = runTest {
        val seen = collecting(discovery.browse(SERVICE_TYPE))
        settle()
        val broken = mdns.on(wifi)
        broken.hears(found("phone", "192.168.1.30"))
        settle()
        broken.isWorking = false
        settle(NETWORK_CHECK * 2 + AFTER_FAILURE + 1.seconds)
        mdns.on(wifi).hears(found("phone", "192.168.1.30"))
        settle()
        assertAll(
            { assertTrue(broken.isClosed) },
            { assertEquals(listOf(found("phone", "192.168.1.30"), PeerSighting.Lost("phone"), found("phone", "192.168.1.30")), seen) },
        )
    }

    @Test
    fun aNetworkThatCannotBeUsedIsTriedAgain() = runTest {
        mdns.refusing = setOf(wifi, cable)
        collecting(discovery.advertise(us))
        settle()
        assertEquals(emptyList(), mdns.opened)
        mdns.refusing = emptySet()
        settle(AFTER_FAILURE + NETWORK_CHECK + 1.seconds)
        assertEquals(setOf(wifi, cable), mdns.opened.map { it.network }.toSet())
    }

    /** Somebody on the network may be able to break one at will. That must not keep this machine busy. */
    @Test
    fun oneThatKeepsBreakingIsNotReplacedInAHurry() = runTest {
        mdns.here = listOf(wifi)
        mdns.breaksAtOnce = true
        collecting(discovery.browse(SERVICE_TYPE))
        settle(60.seconds)
        assertTrue(mdns.opened.size in 3..(60.seconds / AFTER_FAILURE).toInt() + 1, "opened ${mdns.opened.size} times in a minute")
    }

    @Test
    fun anInterfaceThatFailsGivesWayToAnotherOnTheSameSubnet() = runTest {
        val dock = network("eth1", index = 7, "192.168.1.77")
        mdns.here = listOf(wifi, dock)
        mdns.refusing = setOf(wifi)
        collecting(discovery.browse(SERVICE_TYPE))
        settle(NETWORK_CHECK * 2)
        val inPlace = mdns.opened.map { it.network }
        mdns.refusing = emptySet()
        settle(60.seconds)
        assertAll(
            { assertEquals(listOf(dock), inPlace) },
            { assertEquals(listOf(dock), mdns.opened.map { it.network }, "and what works is not given up again") },
        )
    }

    @Test
    fun itGoesOnAskingAndEverMoreSlowly() = runTest {
        collecting(discovery.browse(SERVICE_TYPE))
        settle(30.seconds)
        val early = mdns.on(wifi).timesAsked
        settle(600.seconds)
        assertAll(
            { assertEquals(2, early) }, // after 5 s and another 10
            { assertEquals(9.0, (mdns.on(wifi).timesAsked - early).toDouble(), absoluteTolerance = 2.0) },
        )
    }

    @Test
    fun itDoesNotClaimThatMulticastWorks() = runTest {
        assertIs<FabricAvailability.Unknown>(discovery.availability)
    }
}
