package us.tractat.kuilt.nw.sockets

import us.tractat.kuilt.test.assertAll
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What goes to JmDNS and what is made of its answers. No network: `DesktopBonjourTest` has the real one. */
class JmdnsResponderTest {
    private val wifi = network("wlan0", index = 3, "192.168.1.20")
    private val us = Advertisement(SERVICE_TYPE, name = "desktop", port = 4242, peerId = "desktop-id")

    @Test
    fun itPublishesWhatAppleDoesAndNothingElse() {
        val service = serviceFor(us)
        assertAll(
            { assertEquals("desktop._kuilt._tcp.local.", service.qualifiedName) },
            { assertEquals(4242, service.port) },
            // One TXT entry, its length first, and it is all there is.
            { assertEquals("\u000epid=desktop-id", service.textBytes.decodeToString()) },
        )
    }

    @Test
    fun aNameJmdnsCannotPublishIsAltered() {
        assertAll(
            { assertEquals("a-b", serviceFor(us.copy(name = "a.b")).name) },
            { assertEquals("x".repeat(58), serviceFor(us.copy(name = "x".repeat(80))).name) },
            { assertEquals("é".repeat(29), serviceFor(us.copy(name = "é".repeat(40))).name) },
            { assertEquals("a" + "é".repeat(28), serviceFor(us.copy(name = "a" + "é".repeat(40))).name, "not cut within a letter") },
        )
    }

    @Test
    fun addressesComeLikeliestFirstAndLinkLocalOnesKnowTheirInterface() {
        val linkLocal = InetAddress.getByName("fe80::1")
        val dialled = addressesOn(wifi, listOf(linkLocal, InetAddress.getByName("2001:db8::1"), InetAddress.getByName("192.168.1.30")), 7000)
        assertAll(
            { assertEquals(listOf("192.168.1.30", "2001:db8:0:0:0:0:0:1", "fe80:0:0:0:0:0:0:1%3"), dialled.map { it.address.hostAddress }) },
            { assertEquals(wifi.index, (dialled.last().address as Inet6Address).scopeId) },
            { assertTrue(dialled.all { it.port == 7000 }) },
        )
    }

    /** Anybody can announce addresses for somebody else's name. */
    @Test
    fun madeUpAddressesDoNotPushOutOneOnThisNetwork() {
        val madeUp = (1..200).map { InetAddress.getByName("10.9.9.$it") }
        val real = InetAddress.getByName("192.168.1.30")
        val dialled = addressesOn(wifi, madeUp + real, 7000).map { it.address }
        assertAll(
            { assertEquals(real, dialled.first()) },
            { assertEquals(ADDRESSES_OF_A_KIND, dialled.size) },
        )
    }
}
