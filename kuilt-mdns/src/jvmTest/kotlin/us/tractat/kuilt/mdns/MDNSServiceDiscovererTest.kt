package us.tractat.kuilt.mdns

import io.ktor.http.Url
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PeerId
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Enumeration
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceInfo.Fields
import javax.jmdns.ServiceListener
import javax.jmdns.ServiceTypeListener
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for [MDNSServiceDiscoverer].
 *
 * [MDNSServiceDiscovererParserTest] tests [MDNSServiceDiscoverer.toAdvertisement]
 * directly (no network, fully deterministic).
 *
 * [MDNSServiceDiscovererFlowTest] tests the [Flow] mechanics using [FakeEventJmDNS].
 */
private val TEST_SERVICE_TYPE = MDNSServiceType("_kuilt-test._tcp")
internal const val TEST_SERVICE_TYPE_JVM = "_kuilt-test._tcp.local."

class MDNSServiceDiscovererParserTest {
    private val discoverer = MDNSServiceDiscoverer(TEST_SERVICE_TYPE, CapturingJmDNS())

    @Test
    fun `toAdvertisement maps peerId port and wsPath correctly`() {
        val info = serviceInfoWithTxt("Session1", 19300, peerId = "peer-parser-1", wsPath = "/ws")

        val result = discoverer.toAdvertisement(info, "10.0.0.1")

        assertEquals(PeerId("peer-parser-1"), result?.serverPeerId)
        assertEquals(19300, result?.port)
        assertEquals("/ws", result?.wsPath)
        assertEquals("10.0.0.1", result?.host)
    }

    @Test
    fun `toAdvertisement returns null when peerId TXT entry is absent`() {
        val info =
            ServiceInfo.create(
                TEST_SERVICE_TYPE_JVM,
                "NoPeerId",
                19301,
                0,
                0,
                mapOf("irrelevant" to "value"),
            )

        val result = discoverer.toAdvertisement(info, "10.0.0.2")

        assertNull(result)
    }

    @Test
    fun `toAdvertisement uses DEFAULT_WS_PATH when wsPath TXT is absent`() {
        val info =
            ServiceInfo.create(
                TEST_SERVICE_TYPE_JVM,
                "NoWsPath",
                19302,
                0,
                0,
                mapOf(MDNSAdvertisement.TXT_KEY_PEER_ID to "peer-no-ws"),
            )

        val result = discoverer.toAdvertisement(info, "10.0.0.3")

        assertEquals(MDNSAdvertisement.DEFAULT_WS_PATH, result?.wsPath)
    }

    @Test
    fun `toAdvertisement sets sessionName from ServiceInfo name`() {
        val info = serviceInfoWithTxt("Kuilt LAN", 19303, peerId = "peer-display")

        val result = discoverer.toAdvertisement(info, "10.0.0.4")

        assertEquals("Kuilt LAN", result?.sessionName)
    }

    // ── v2 TXT field parsing ──────────────────────────────────────────────────

    @Test
    fun `toAdvertisement parses all v2 fields when present`() {
        val info =
            serviceInfoWithTxt(
                name = "V2Session",
                port = 19310,
                peerId = "peer-v2",
                extraTxt =
                    mapOf(
                        MDNSAdvertisement.TXT_KEY_HOST_OS to "jvm",
                        MDNSAdvertisement.TXT_KEY_FABRICS to "ws,mc",
                        MDNSAdvertisement.TXT_KEY_MC_PEER to "MCPeer-xyz",
                        MDNSAdvertisement.TXT_KEY_ROOM to "room-v2",
                    ),
            )

        val result = discoverer.toAdvertisement(info, "10.0.0.5")

        assertEquals(MDNSAdvertisement.HostOs.Jvm, result?.hostOs)
        assertEquals("ws,mc", result?.fabrics)
        assertEquals("MCPeer-xyz", result?.mcPeer)
        assertEquals("room-v2", result?.roomKey)
    }

    @Test
    fun `toAdvertisement collects unknown TXT keys into txtExtensions`() {
        val info =
            serviceInfoWithTxt(
                name = "ExtSession",
                port = 19315,
                peerId = "peer-ext",
                extraTxt = mapOf("appVersion" to "7", "roomId" to "room-42"),
            )

        val result = discoverer.toAdvertisement(info, "10.0.0.9")

        assertEquals(mapOf("appVersion" to "7", "roomId" to "room-42"), result?.txtExtensions)
    }

    @Test
    fun `toAdvertisement tolerates v1 record without v2 keys — backward compatibility`() {
        val info =
            ServiceInfo.create(
                TEST_SERVICE_TYPE_JVM,
                "V1Session",
                19311,
                0,
                0,
                mapOf(
                    MDNSAdvertisement.TXT_KEY_PEER_ID to "peer-v1",
                    MDNSAdvertisement.TXT_KEY_WS_PATH to "/peer",
                    MDNSAdvertisement.TXT_KEY_PROTOCOL_VERSION to "1",
                ),
            )

        val result =
            checkNotNull(discoverer.toAdvertisement(info, "10.0.0.6")) {
                "v1 records must parse successfully"
            }

        assertEquals(PeerId("peer-v1"), result.serverPeerId)
        assertNull(result.hostOs)
        assertNull(result.fabrics)
        assertNull(result.mcPeer)
        assertNull(result.roomKey)
        assertTrue(result.txtExtensions.isEmpty())
    }

    @Test
    fun `toAdvertisement handles unknown hostOs value gracefully`() {
        val info =
            serviceInfoWithTxt(
                name = "UnknownOsSession",
                port = 19312,
                peerId = "peer-unknown-os",
                extraTxt = mapOf(MDNSAdvertisement.TXT_KEY_HOST_OS to "windows"),
            )

        val result = checkNotNull(discoverer.toAdvertisement(info, "10.0.0.7"))

        assertNull(result.hostOs, "Unknown hostOs value should parse to null, not throw")
    }
}

/** Which of a service's addresses [MDNSServiceDiscoverer.discoveries] dials, and the URL it makes of it (#4623). */
class MDNSServiceDiscovererHostTest {
    /** The rig: JmDNS builds an address from the record's bytes, so a link-local one names no interface. */
    private val linkLocal = InetAddress.getByName("fe80::1")
    private val routableIpv6 = InetAddress.getByName("2001:db8::5")
    private val ipv4 = InetAddress.getByName("192.168.1.5")

    /** The interface [FakeEventJmDNS] listens on: loopback's, whatever this machine calls it. */
    private val listenedOn = NetworkInterface.getByInetAddress(InetAddress.getLoopbackAddress()).name

    @Test
    fun `an address that needs no interface is dialled before a link-local one`() {
        assertEquals("2001:db8:0:0:0:0:0:5", discovered(linkLocal, routableIpv6).host)
        assertEquals("192.168.1.5", discovered(linkLocal, ipv4).host)
    }

    @Test
    fun `otherwise the first address is dialled`() {
        assertEquals("192.168.1.5", discovered(ipv4, routableIpv6).host)
        assertEquals("2001:db8:0:0:0:0:0:5", discovered(routableIpv6, ipv4).host)
    }

    @Test
    fun `a lone link-local address is dialled on the interface JmDNS heard it on`() {
        val advertisement = discovered(linkLocal)

        assertEquals("fe80:0:0:0:0:0:0:1%$listenedOn", advertisement.host)
        assertEquals("ws://[fe80:0:0:0:0:0:0:1%$listenedOn]:19400/peer", advertisement.wsUrl)
    }

    @Test
    fun `an interface the address already names is kept`() {
        val scoped = Inet6Address.getByAddress(null, linkLocal.address, 7)

        assertEquals("fe80:0:0:0:0:0:0:1%7", discovered(scoped).host)
    }

    @Test
    fun `Ktor reads the same host and port out of the URL`() {
        val urls = listOf(discovered(linkLocal), discovered(routableIpv6), discovered(ipv4)).map { Url(it.wsUrl) }

        assertEquals(
            listOf("[fe80:0:0:0:0:0:0:1%$listenedOn]", "[2001:db8:0:0:0:0:0:5]", "192.168.1.5"),
            urls.map { it.host },
        )
        assertEquals(listOf(19400, 19400, 19400), urls.map { it.port })
    }

    private fun discovered(vararg addresses: InetAddress): MDNSAdvertisement {
        val fake = FakeEventJmDNS()
        val info = serviceInfoWithHost("S", 19400, "unused.invalid", peerId = "peer", addresses = addresses.toList())
        return runBlocking {
            coroutineScope {
                val first = async { withTimeout(2_000) { MDNSServiceDiscoverer(TEST_SERVICE_TYPE, fake).discoveries().first() } }
                withTimeout(2_000) { fake.awaitListener() }
                fake.simulateResolved(info)
                first.await()
            }
        }
    }
}

/** What [MDNSServiceDiscoverer.discoveries] does with the `wsPath` another device advertised (#4650). */
class MDNSServiceDiscovererPathTest {
    /** The fault, in the parser a joiner's client uses: everything before the `@` reads as a user name. */
    @Test
    fun `Ktor dials the host after an at sign that follows the port`() {
        val url = Url(MDNSAdvertisement("192.168.1.5", 8080, PeerId("p"), "Alice", wsPath = "@other.example/x").wsUrl)

        assertEquals("other.example", url.host)
    }

    @Test
    fun `a path that would change the dial is skipped and the feed goes on`() {
        val fake = FakeEventJmDNS()
        val advertised = (PATHS_NOT_TO_DIAL + "/peer").mapIndexed { i, path ->
            serviceInfoWithHost("S$i", 19400, "192.168.1.5", peerId = "peer-$i", wsPath = path)
        }

        val first = runBlocking {
            coroutineScope {
                val first = async { withTimeout(2_000) { MDNSServiceDiscoverer(TEST_SERVICE_TYPE, fake).discoveries().first() } }
                withTimeout(2_000) { fake.awaitListener() }
                advertised.forEach { fake.simulateResolved(it) }
                first.await()
            }
        }

        assertEquals("ws://192.168.1.5:19400/peer", first.wsUrl)
    }
}

class MDNSServiceDiscovererFlowTest {
    @Test
    fun `discoveries emits an MDNSAdvertisement when serviceResolved fires`() {
        val fake = FakeEventJmDNS()
        val discoverer = MDNSServiceDiscoverer(TEST_SERVICE_TYPE, fake)

        val info =
            serviceInfoWithHost(
                name = "ResolveMe",
                port = 19400,
                host = "192.168.1.5",
                peerId = "peer-resolved",
                wsPath = "/ws",
            )

        // The flow is cold — start collection first, then fire the event.
        val discovered =
            runBlocking {
                coroutineScope {
                    val deferred =
                        async {
                            withTimeout(2_000) { discoverer.discoveries().first() }
                        }
                    // Wait until the listener is actually registered before firing.
                    withTimeout(2_000) { fake.awaitListener() }
                    fake.simulateResolved(info)
                    deferred.await()
                }
            }

        assertEquals(PeerId("peer-resolved"), discovered.serverPeerId)
        assertEquals(19400, discovered.port)
        assertEquals("/ws", discovered.wsPath)
    }

    @Test
    fun `discoveries drops ServiceInfo with no peerId`() {
        val fake = FakeEventJmDNS()
        val discoverer = MDNSServiceDiscoverer(TEST_SERVICE_TYPE, fake)

        val malformedInfo =
            serviceInfoWithHost(
                name = "Malformed",
                port = 19401,
                host = "192.168.1.6",
                txtMap = mapOf("irrelevant" to "true"),
            )
        val validInfo =
            serviceInfoWithHost(
                name = "Valid",
                port = 19402,
                host = "192.168.1.7",
                peerId = "peer-valid",
            )

        val discovered =
            runBlocking {
                coroutineScope {
                    val deferred =
                        async {
                            withTimeout(2_000) { discoverer.discoveries().first() }
                        }
                    withTimeout(2_000) { fake.awaitListener() }
                    fake.simulateResolved(malformedInfo)
                    fake.simulateResolved(validInfo)
                    deferred.await()
                }
            }

        assertEquals(PeerId("peer-valid"), discovered.serverPeerId)
    }

    @Test
    fun `discoveries removes listener when flow collection is cancelled`() {
        val fake = FakeEventJmDNS()
        val discoverer = MDNSServiceDiscoverer(TEST_SERVICE_TYPE, fake)

        runBlocking {
            val flow = discoverer.discoveries()
            val job = launch { flow.first() }
            job.cancel()
            job.join()
        }

        assertEquals(0, fake.listenerCount, "Listener should be removed after flow cancellation")
    }
}

// ── Fakes and helpers ─────────────────────────────────────────────────────────

/**
 * A [JmDNS] stub that captures [ServiceListener]s and lets tests inject
 * [ServiceEvent]s directly — no network I/O.
 */
internal open class FakeEventJmDNS : JmDNS() {
    protected val listeners: MutableList<ServiceListener> = mutableListOf()
    private val listenerAddedChannel = kotlinx.coroutines.channels.Channel<Unit>(capacity = 1)

    val listenerCount: Int get() = listeners.size

    /** Suspends until at least one [ServiceListener] has been registered. */
    suspend fun awaitListener() {
        if (listeners.isNotEmpty()) return
        listenerAddedChannel.receive()
    }

    fun simulateResolved(info: ServiceInfo) {
        val event = FakeServiceEvent(info)
        listeners.toList().forEach { it.serviceResolved(event) }
    }

    override fun addServiceListener(
        type: String,
        listener: ServiceListener,
    ) {
        listeners += listener
        listenerAddedChannel.trySend(Unit)
    }

    override fun removeServiceListener(
        type: String,
        listener: ServiceListener,
    ) {
        listeners -= listener
    }

    override fun requestServiceInfo(
        type: String,
        name: String,
    ) {}

    override fun close() {}

    override fun getName(): String = "fake"

    override fun getHostName(): String = "localhost"

    override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()

    override fun getInterface(): InetAddress = InetAddress.getLoopbackAddress()

    override fun getServiceInfo(
        type: String,
        name: String,
    ): ServiceInfo? = null

    override fun getServiceInfo(
        type: String,
        name: String,
        timeout: Long,
    ): ServiceInfo? = null

    override fun getServiceInfo(
        type: String,
        name: String,
        persistent: Boolean,
    ): ServiceInfo? = null

    override fun getServiceInfo(
        type: String,
        name: String,
        persistent: Boolean,
        timeout: Long,
    ): ServiceInfo? = null

    override fun requestServiceInfo(
        type: String,
        name: String,
        persistent: Boolean,
    ) {}

    override fun requestServiceInfo(
        type: String,
        name: String,
        timeout: Long,
    ) {}

    override fun requestServiceInfo(
        type: String,
        name: String,
        persistent: Boolean,
        timeout: Long,
    ) {}

    override fun addServiceTypeListener(listener: ServiceTypeListener) {}

    override fun removeServiceTypeListener(listener: ServiceTypeListener) {}

    override fun registerService(info: ServiceInfo) {}

    override fun unregisterService(info: ServiceInfo) {}

    override fun registerServiceType(type: String): Boolean = false

    override fun unregisterAllServices() {}

    override fun printServices() {}

    override fun list(type: String): Array<ServiceInfo> = emptyArray()

    override fun list(
        type: String,
        timeout: Long,
    ): Array<ServiceInfo> = emptyArray()

    override fun listBySubtype(type: String): Map<String, Array<ServiceInfo>> = emptyMap()

    override fun listBySubtype(
        type: String,
        timeout: Long,
    ): Map<String, Array<ServiceInfo>> = emptyMap()

    override fun getDelegate(): JmDNS.Delegate? = null

    override fun setDelegate(delegate: JmDNS.Delegate?): JmDNS.Delegate? = null
}

/**
 * Builds a [ServiceInfo] with map-based TXT properties, for use in parser tests.
 * [extraTxt] merges additional TXT entries on top of the mandatory v1 fields.
 */
private fun serviceInfoWithTxt(
    name: String,
    port: Int,
    peerId: String,
    wsPath: String = MDNSAdvertisement.DEFAULT_WS_PATH,
    extraTxt: Map<String, String> = emptyMap(),
): ServiceInfo =
    ServiceInfo.create(
        TEST_SERVICE_TYPE_JVM,
        name,
        port,
        0,
        0,
        buildMap {
            put(MDNSAdvertisement.TXT_KEY_PEER_ID, peerId)
            put(MDNSAdvertisement.TXT_KEY_WS_PATH, wsPath)
            putAll(extraTxt)
        },
    )

/**
 * Builds a [ServiceInfo] that returns [addresses], [host]'s by default, from [getInetAddresses] and
 * uses map-based TXT properties for reliable [getPropertyString] lookups.
 */
internal fun serviceInfoWithHost(
    name: String,
    port: Int,
    host: String,
    peerId: String? = null,
    wsPath: String = MDNSAdvertisement.DEFAULT_WS_PATH,
    txtMap: Map<String, String>? = null,
    addresses: List<InetAddress> = listOf(InetAddress.getByName(host)),
): ServiceInfo {
    val props: Map<String, String> =
        txtMap ?: buildMap {
            if (peerId != null) {
                put(MDNSAdvertisement.TXT_KEY_PEER_ID, peerId)
                put(MDNSAdvertisement.TXT_KEY_WS_PATH, wsPath)
            }
        }
    val delegate =
        ServiceInfo.create(
            TEST_SERVICE_TYPE_JVM,
            name,
            port,
            0,
            0,
            props,
        )
    val inetAddress = addresses.first()
    @Suppress("OVERRIDE_DEPRECATION")
    return object : ServiceInfo() {
        override fun hasData(): Boolean = delegate.hasData()

        override fun getType(): String = delegate.type

        override fun getTypeWithSubtype(): String = delegate.typeWithSubtype

        override fun getName(): String = delegate.name

        override fun getKey(): String = delegate.key

        override fun getQualifiedName(): String = delegate.qualifiedName

        override fun getServer(): String = delegate.server

        override fun hasServer(): Boolean = delegate.hasServer()

        override fun getHostAddress(): String = host

        override fun getHostAddresses(): Array<String> = arrayOf(host)

        override fun getAddress(): InetAddress = inetAddress

        override fun getInetAddress(): InetAddress = inetAddress

        override fun getInet4Address(): Inet4Address? = inetAddress.takeIf { it is Inet4Address } as? Inet4Address

        override fun getInet6Address(): Inet6Address? = null

        override fun getInetAddresses(): Array<InetAddress> = addresses.toTypedArray()

        override fun getInet4Addresses(): Array<Inet4Address> = getInet4Address()?.let { arrayOf(it) } ?: emptyArray()

        override fun getInet6Addresses(): Array<Inet6Address> = emptyArray()

        override fun getPort(): Int = delegate.port

        override fun getPriority(): Int = delegate.priority

        override fun getWeight(): Int = delegate.weight

        override fun getTextBytes(): ByteArray = delegate.textBytes

        @Suppress("DEPRECATION")
        override fun getTextString(): String? = delegate.textString

        override fun getURL(): String = "tcp://$host:$port"

        override fun getURLs(): Array<String> = arrayOf(getURL())

        override fun getURL(protocol: String): String = "$protocol://$host:$port"

        override fun getURLs(protocol: String): Array<String> = arrayOf(getURL(protocol))

        override fun getPropertyBytes(name: String): ByteArray? = delegate.getPropertyBytes(name)

        override fun getPropertyString(name: String): String? = delegate.getPropertyString(name)

        override fun getPropertyNames(): Enumeration<String> = delegate.propertyNames

        override fun getNiceTextString(): String = delegate.niceTextString

        override fun setText(text: ByteArray) {}

        override fun setText(props: Map<String, *>) {}

        override fun isPersistent(): Boolean = delegate.isPersistent

        override fun getDomain(): String = delegate.domain

        override fun getProtocol(): String = delegate.protocol

        override fun getApplication(): String = delegate.application

        override fun getSubtype(): String = delegate.subtype

        override fun getQualifiedNameMap(): Map<Fields, String> = delegate.qualifiedNameMap

        override fun hasSameAddresses(other: ServiceInfo): Boolean = false
    }
}

internal class FakeServiceEvent(
    private val info: ServiceInfo,
) : ServiceEvent(info) {
    override fun getDNS(): JmDNS? = null

    override fun getType(): String = info.type

    override fun getName(): String = info.name

    override fun getInfo(): ServiceInfo = info
}
