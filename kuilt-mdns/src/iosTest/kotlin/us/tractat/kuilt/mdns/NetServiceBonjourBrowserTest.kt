@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
@file:Suppress("DEPRECATION")

package us.tractat.kuilt.mdns

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectBase.OverrideInit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSData
import platform.Foundation.NSNetService
import platform.Foundation.NSNetServiceBrowser
import platform.Foundation.NSNetServiceBrowserDelegateProtocol
import platform.Foundation.NSRunLoop
import platform.Foundation.NSRunLoopCommonModes
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.dataUsingEncoding
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private val SERVICE_TYPE = MDNSServiceType("_kuilt-browser._tcp")

/**
 * Runs [MDNSServiceDiscoverer] over the real [NetServiceBonjourBrowser] and [ServiceDelegate], from
 * the Bonjour callbacks up to the two flows.
 *
 * [RecordingBrowser] stands in for the platform browser: it writes down what it is asked and starts
 * no search. The test then plays Bonjour by calling the delegate it was given. So this pins what our
 * code asks for and what it does with each callback. That Bonjour really makes those callbacks is
 * [MDNSServiceDiscovererIosTest]'s to show, behind its `-P` flag.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NetServiceBonjourBrowserTest {
    private val browsers = mutableListOf<RecordingBrowser>()

    private val discoverer =
        MDNSServiceDiscoverer(
            SERVICE_TYPE,
            NetServiceBonjourBrowser { RecordingBrowser().also { browsers += it } },
            EmptyCoroutineContext,
        )

    @Test
    fun aSessionIsWiredBeforeItSearchesAndUnwiredWhenItsCollectionEnds() = runTest {
        val collection = launch { discoverer.discoveries().collect {} }
        runCurrent()
        val browser = browsers.single()
        assertEquals(
            listOf("delegate set", "scheduled on main", "search _kuilt-browser._tcp. in local."),
            browser.calls,
        )

        browser.calls.clear()
        collection.cancel()
        runCurrent()

        assertEquals(listOf("stop", "delegate cleared", "removed from main"), browser.calls)
    }

    @Test
    fun endingTheCollectionStopsAResolutionStillInFlight() = runTest {
        val collection = launch { discoverer.discoveries().collect {} }
        runCurrent()
        val service = FakeService("lobby")
        find(service)
        assertEquals(listOf("resolve"), service.calls, "precondition: the resolution is in flight")

        collection.cancel()
        runCurrent()

        assertAll(
            { assertEquals(listOf("resolve", "stop"), service.calls) },
            { assertNull(service.delegate, "nothing may point at a delegate that can be collected") },
        )
    }

    @Test
    fun aResolvedServiceIsDiscoveredWithEveryFieldItsRecordCarries() = runTest {
        val seen = collected(discoverer.discoveries())
        val service = FakeService("lobby", peerId = "peer-a")

        find(service)
        runCurrent()
        assertEquals(emptyList(), seen, "a found service has no address yet")
        resolve(service)
        runCurrent()

        val ad = seen.single()
        assertAll(
            { assertEquals(PeerId("peer-a"), ad.serverPeerId) },
            { assertEquals("lobby", ad.sessionName) },
            { assertEquals("lobby.local.", ad.host) },
            { assertEquals(9820, ad.port) },
        )
    }

    /** Bonjour hands a removal a fresh service with no TXT, so the peer id can only be remembered. */
    @Test
    fun aRemovedServiceDepartsUnderThePeerIdItResolvedTo() = runTest {
        val seen = collected(discoverer.departures())
        listOf(FakeService("lobby", peerId = "peer-a"), FakeService("den", peerId = "peer-b")).forEach {
            find(it)
            resolve(it)
        }
        runCurrent()
        assertEquals(emptyList(), seen, "nothing has left yet")

        val browser = browsers.single()
        bonjour().netServiceBrowser(browser, didRemoveService = FakeService("den"), moreComing = false)
        runCurrent()

        assertEquals(listOf("peer-b"), seen)
    }

    @Test
    fun aServiceThatWillNotResolveIsLetGoAndTheSessionGoesOn() = runTest {
        val seen = collected(discoverer.discoveries())
        val silent = FakeService("lobby")
        find(silent)

        assertNotNull(silent.delegate, "precondition: attached while resolving")
            .netService(silent, didNotResolve = emptyMap<Any?, Any?>())
        val next = FakeService("den", peerId = "peer-b")
        find(next)
        resolve(next)
        runCurrent()

        assertAll(
            { assertEquals(listOf("resolve", "stop"), silent.calls) },
            { assertNull(silent.delegate) },
            { assertEquals(listOf(PeerId("peer-b")), seen.map { it.serverPeerId }) },
        )
    }

    private fun <T> TestScope.collected(flow: Flow<T>): List<T> {
        val seen = mutableListOf<T>()
        backgroundScope.launch { flow.collect { seen += it } }
        runCurrent()
        return seen
    }

    /** The delegate the session gave its browser: the only way Bonjour has to reach our code. */
    private fun bonjour(): NSNetServiceBrowserDelegateProtocol =
        assertNotNull(browsers.single().delegate, "the browser has no delegate to call")

    private fun find(service: NSNetService) =
        bonjour().netServiceBrowser(browsers.single(), didFindService = service, moreComing = false)

    private fun resolve(service: NSNetService) =
        assertNotNull(service.delegate, "the session never asked to resolve ${service.name}")
            .netServiceDidResolveAddress(service)
}

/** Records the calls that would start, schedule or end a search, and makes none of them. */
private class RecordingBrowser : NSNetServiceBrowser() {
    val calls = mutableListOf<String>()

    override fun setDelegate(delegate: NSNetServiceBrowserDelegateProtocol?) {
        calls += if (delegate == null) "delegate cleared" else "delegate set"
        super.setDelegate(delegate)
    }

    override fun scheduleInRunLoop(aRunLoop: NSRunLoop, forMode: String?) {
        calls += "scheduled on ${describe(aRunLoop, forMode)}"
    }

    override fun removeFromRunLoop(aRunLoop: NSRunLoop, forMode: String?) {
        calls += "removed from ${describe(aRunLoop, forMode)}"
    }

    override fun searchForServicesOfType(type: String, inDomain: String) {
        calls += "search $type in $inDomain"
    }

    override fun stop() {
        calls += "stop"
    }

    private fun describe(runLoop: NSRunLoop, mode: String?): String =
        if (runLoop == NSRunLoop.mainRunLoop() && mode == NSRunLoopCommonModes) "main" else "$runLoop in $mode"
}

/** A service that has a host name without resolving, and starts no resolution when asked. */
private class FakeService : NSNetService {
    val calls = mutableListOf<String>()

    @OverrideInit
    constructor(domain: String, type: String, name: String, port: Int) : super(domain, type, name, port)

    constructor(name: String, peerId: String? = null) : this("local.", SERVICE_TYPE.forNsNetServiceBrowser(), name, 9820) {
        if (peerId != null) {
            setTXTRecordData(dataFromTXTRecordDictionary(mapOf(MDNSAdvertisement.TXT_KEY_PEER_ID to peerId.utf8())))
        }
    }

    override fun hostName(): String = "${name()}.local."

    override fun resolveWithTimeout(timeout: Double) {
        calls += "resolve"
    }

    override fun stop() {
        calls += "stop"
    }
}

@Suppress("CAST_NEVER_SUCCEEDS")
private fun String.utf8(): NSData =
    (this as NSString).dataUsingEncoding(NSUTF8StringEncoding) ?: error("not UTF-8: $this")
