@file:Suppress("DEPRECATION")

package us.tractat.kuilt.mdns

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import java.net.InetAddress
import kotlin.test.assertEquals
import kotlin.test.assertSame

private val SERVICE_TYPE = MDNSServiceType("_kuilt-nsd._tcp")

/**
 * Runs [MDNSServiceDiscoverer] over the real [NsdManagerBrowser] and [AndroidNsdPlatform], from the
 * [NsdManager] callbacks up to the two flows.
 *
 * Robolectric supplies the [NsdManager], whose shadow records each listener it is handed and calls
 * nothing by itself. The test then plays the platform by calling those listeners. So this pins what
 * our code does with the callbacks; it says nothing about when Android makes them, nor about how
 * widely `FAILURE_ALREADY_ACTIVE` applies.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidNsdPlatformTest {
    private val manager: NsdManager =
        RuntimeEnvironment.getApplication().getSystemService(NsdManager::class.java)

    @Test
    fun aResolvedServiceIsDiscoveredWithEveryFieldItsRecordCarries() = runTest {
        val seen = collected(MDNSServiceDiscoverer(SERVICE_TYPE, manager).discoveries())

        val found = unresolved("lobby")
        discovery().onServiceFound(found)
        assertEquals(emptyList(), seen, "a found service has no address yet")
        resolveListener(found).onServiceResolved(
            resolved("lobby", "peer-a").apply {
                setAttribute("flavour", "mint")
                setAttribute("valueless", null as String?)
            },
        )
        runCurrent()

        val ad = seen.single()
        assertAll(
            { assertEquals(PeerId("peer-a"), ad.serverPeerId) },
            { assertEquals("lobby", ad.sessionName) },
            { assertEquals("192.0.2.7", ad.host) },
            { assertEquals(9820, ad.port) },
            { assertEquals(mapOf("flavour" to "mint"), ad.txtExtensions) },
        )
    }

    /** The lost callback carries a name and no TXT, so the peer id can only come from the resolution. */
    @Test
    fun aLostServiceDepartsUnderThePeerIdItResolvedTo() = runTest {
        val seen = collected(MDNSServiceDiscoverer(SERVICE_TYPE, manager).departures())
        listOf("lobby" to "peer-a", "den" to "peer-b").forEach { (name, peerId) ->
            val found = unresolved(name)
            discovery().onServiceFound(found)
            resolveListener(found).onServiceResolved(resolved(name, peerId))
        }
        runCurrent()
        assertEquals(emptyList(), seen, "nothing has left yet")

        discovery().onServiceLost(unresolved("den"))
        runCurrent()

        assertEquals(listOf("peer-b"), seen)
    }

    @Test
    fun oneServiceResolvesAtATimeAndAFailureLetsTheNextOneThrough() = runTest {
        val seen = collected(MDNSServiceDiscoverer(SERVICE_TYPE, manager).discoveries())
        val first = unresolved("lobby")
        val second = unresolved("den")

        discovery().onServiceFound(first)
        discovery().onServiceFound(second)
        assertAll(
            { assertEquals(1, resolveListeners(first).size, "the first service is resolving") },
            { assertEquals(0, resolveListeners(second).size, "the second waits for it") },
        )

        resolveListener(first).onResolveFailed(first, NsdManager.FAILURE_INTERNAL_ERROR)
        resolveListener(second).onServiceResolved(resolved("den", "peer-b"))
        runCurrent()

        assertEquals(listOf(PeerId("peer-b")), seen.map { it.serverPeerId })
    }

    /** The platform's own code has to reach the queue, and the retry has to resolve what was found. */
    @Test
    fun aBusyPlatformIsAskedAgainForTheSameService() = runTest {
        val browser = NsdManagerBrowser(AndroidNsdPlatform(manager), StandardTestDispatcher(testScheduler))
        val seen = collected(MDNSServiceDiscoverer(SERVICE_TYPE, browser).discoveries())
        val found = unresolved("lobby")
        discovery().onServiceFound(found)
        val refused = resolveListener(found)

        refused.onResolveFailed(found, NsdManager.FAILURE_ALREADY_ACTIVE)
        assertEquals(1, resolveListeners(found).size, "the retry waits for its backoff")
        advanceTimeBy(1_000)
        runCurrent()

        val retry = resolveListeners(found).single { it !== refused }
        assertSame(found, shadowOf(manager).getResolveListenerServiceInfo(retry))
        retry.onServiceResolved(resolved("lobby", "peer-a"))
        runCurrent()
        assertEquals(listOf(PeerId("peer-a")), seen.map { it.serverPeerId })
    }

    @Test
    fun aDiscoveryThatCannotStartFailsTheFlow() = runTest {
        val failures = mutableListOf<Throwable>()
        backgroundScope.launch {
            MDNSServiceDiscoverer(SERVICE_TYPE, manager).discoveries().catch { failures += it }.collect {}
        }
        runCurrent()

        discovery().onStartDiscoveryFailed(SERVICE_TYPE.forNsd(), NsdManager.FAILURE_MAX_LIMIT)
        runCurrent()

        assertEquals(listOf<String?>("NSD discovery failed: ${NsdManager.FAILURE_MAX_LIMIT}"), failures.map { it.message })
    }

    @Test
    fun endingTheCollectionStopsTheDiscoveryItStarted() = runTest {
        val collection = launch { MDNSServiceDiscoverer(SERVICE_TYPE, manager).discoveries().collect {} }
        runCurrent()
        assertEquals(1, discoveries().size, "precondition: the discovery is registered")

        collection.cancel()
        runCurrent()

        assertEquals(0, discoveries().size)
    }

    private fun <T> TestScope.collected(flow: Flow<T>): List<T> {
        val seen = mutableListOf<T>()
        backgroundScope.launch { flow.collect { seen += it } }
        runCurrent()
        return seen
    }

    private fun discoveries(): List<NsdManager.DiscoveryListener> =
        shadowOf(manager).getDiscoveryListeners(SERVICE_TYPE.forNsd()).orEmpty()

    private fun discovery(): NsdManager.DiscoveryListener = discoveries().single()

    private fun resolveListeners(info: NsdServiceInfo): List<NsdManager.ResolveListener> =
        shadowOf(manager).getResolveListeners(info).orEmpty()

    private fun resolveListener(info: NsdServiceInfo): NsdManager.ResolveListener =
        resolveListeners(info).single()

    private fun unresolved(name: String): NsdServiceInfo =
        NsdServiceInfo().apply {
            serviceName = name
            serviceType = SERVICE_TYPE.forNsd()
        }

    private fun resolved(name: String, peerId: String): NsdServiceInfo =
        unresolved(name).apply {
            port = 9820
            host = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 7))
            setAttribute(MDNSAdvertisement.TXT_KEY_PEER_ID, peerId)
        }
}
