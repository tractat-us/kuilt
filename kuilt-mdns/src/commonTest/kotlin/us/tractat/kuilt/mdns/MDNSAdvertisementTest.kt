package us.tractat.kuilt.mdns

import us.tractat.kuilt.core.PeerId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MDNSAdvertisementTest {
    @Test
    fun `wsUrl is composed from host port and path`() {
        val ad =
            MDNSAdvertisement(
                host = "192.168.1.42",
                port = 9000,
                serverPeerId = PeerId("peer-1"),
                sessionName = "Alice",
                wsPath = "/peer",
            )
        assertEquals("ws://192.168.1.42:9000/peer", ad.wsUrl)
    }

    /**
     * An IPv6 address is written in one pair of brackets (#4623). Without them the last group reads as
     * the port, and Ktor refuses the URL. A link-local address keeps its interface as it is: Ktor's CIO
     * engine dials `%en0` and not `%25en0`.
     */
    @Test
    fun `wsUrl puts an IPv6 host in one pair of brackets`() {
        val urls =
            linkedMapOf(
                "::1" to "ws://[::1]:8080/peer",
                "2001:db8:0:0:0:0:0:1" to "ws://[2001:db8:0:0:0:0:0:1]:8080/peer",
                "[::1]" to "ws://[::1]:8080/peer",
                "fe80::1%en0" to "ws://[fe80::1%en0]:8080/peer",
                "[fe80::1%en0]" to "ws://[fe80::1%en0]:8080/peer",
                "192.168.1.42" to "ws://192.168.1.42:8080/peer",
                "laptop.local." to "ws://laptop.local.:8080/peer",
            )

        assertEquals(
            urls,
            urls.mapValues { (host, _) -> MDNSAdvertisement(host, 8080, PeerId("p"), "Alice").wsUrl },
        )
    }

    @Test
    fun `default wsPath is DEFAULT_WS_PATH`() {
        val ad =
            MDNSAdvertisement(
                host = "localhost",
                port = 8080,
                serverPeerId = PeerId("peer-2"),
                sessionName = "Bob",
            )
        assertEquals(MDNSAdvertisement.DEFAULT_WS_PATH, ad.wsPath)
    }

    @Test
    fun `sessionName is preserved`() {
        val ad =
            MDNSAdvertisement(
                host = "10.0.0.1",
                port = 7777,
                serverPeerId = PeerId("my-peer"),
                sessionName = "My Session",
            )
        assertEquals("My Session", ad.sessionName)
    }

    @Test
    fun `serverPeerId is preserved`() {
        val ad =
            MDNSAdvertisement(
                host = "10.0.0.1",
                port = 7777,
                serverPeerId = PeerId("my-peer"),
                sessionName = "My Session",
            )
        assertEquals(PeerId("my-peer"), ad.serverPeerId)
    }

    @Test
    fun `satisfies Tag`() {
        val ad =
            MDNSAdvertisement(
                host = "localhost",
                port = 1234,
                serverPeerId = PeerId("x"),
                sessionName = "test",
            )
        assertIs<us.tractat.kuilt.core.Tag>(ad)
    }

    @Test
    fun `TXT key for peerId is stable`() {
        assertEquals("peerId", MDNSAdvertisement.TXT_KEY_PEER_ID)
    }

    @Test
    fun `TXT key for wsPath is stable`() {
        assertEquals("wsPath", MDNSAdvertisement.TXT_KEY_WS_PATH)
    }

    @Test
    fun `TXT key for protocol version is stable`() {
        assertEquals("protoVersion", MDNSAdvertisement.TXT_KEY_PROTOCOL_VERSION)
    }

    @Test
    fun `PROTOCOL_VERSION is 2 for v2 schema`() {
        assertEquals("2", MDNSAdvertisement.PROTOCOL_VERSION)
    }

    // ── v2 schema ─────────────────────────────────────────────────────────────

    @Test
    fun `TXT key constants for v2 fields are stable`() {
        assertEquals("hostOs", MDNSAdvertisement.TXT_KEY_HOST_OS)
        assertEquals("fabrics", MDNSAdvertisement.TXT_KEY_FABRICS)
        assertEquals("mcPeer", MDNSAdvertisement.TXT_KEY_MC_PEER)
    }

    @Test
    fun `fabric label constants are stable`() {
        assertEquals("ws", MDNSAdvertisement.FABRIC_WS)
        assertEquals("mc", MDNSAdvertisement.FABRIC_MC)
        assertEquals("nearby", MDNSAdvertisement.FABRIC_NEARBY)
    }

    @Test
    fun `v2 fields default to null when omitted`() {
        val ad =
            MDNSAdvertisement(
                host = "10.0.0.1",
                port = 9000,
                serverPeerId = PeerId("p"),
                sessionName = "test",
            )
        assertNull(ad.hostOs)
        assertNull(ad.fabrics)
        assertNull(ad.mcPeer)
        assertTrue(ad.txtExtensions.isEmpty())
    }

    @Test
    fun `v2 fields are preserved when supplied`() {
        val ad =
            MDNSAdvertisement(
                host = "10.0.0.1",
                port = 9000,
                serverPeerId = PeerId("p"),
                sessionName = "test",
                hostOs = MDNSAdvertisement.HostOs.Jvm,
                fabrics = "ws,mc",
                mcPeer = "MCPeer-abc123",
                txtExtensions = mapOf("appVersion" to "2"),
            )
        assertEquals(MDNSAdvertisement.HostOs.Jvm, ad.hostOs)
        assertEquals("ws,mc", ad.fabrics)
        assertEquals("MCPeer-abc123", ad.mcPeer)
        assertEquals(mapOf("appVersion" to "2"), ad.txtExtensions)
    }

    // ── HostOs enum ───────────────────────────────────────────────────────────

    @Test
    fun `HostOs txt values are stable`() {
        assertEquals("jvm", MDNSAdvertisement.HostOs.Jvm.txtValue)
        assertEquals("android", MDNSAdvertisement.HostOs.Android.txtValue)
        assertEquals("apple", MDNSAdvertisement.HostOs.Apple.txtValue)
    }

    @Test
    fun `HostOs fromTxt returns correct entry for each value`() {
        assertEquals(MDNSAdvertisement.HostOs.Jvm, MDNSAdvertisement.HostOs.fromTxt("jvm"))
        assertEquals(MDNSAdvertisement.HostOs.Android, MDNSAdvertisement.HostOs.fromTxt("android"))
        assertEquals(MDNSAdvertisement.HostOs.Apple, MDNSAdvertisement.HostOs.fromTxt("apple"))
    }

    @Test
    fun `HostOs fromTxt returns null for unknown value`() {
        assertNull(MDNSAdvertisement.HostOs.fromTxt("windows"))
        assertNull(MDNSAdvertisement.HostOs.fromTxt(""))
    }
}
