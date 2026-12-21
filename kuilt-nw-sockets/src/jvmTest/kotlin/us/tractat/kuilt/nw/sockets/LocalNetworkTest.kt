package us.tractat.kuilt.nw.sockets

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LocalNetworkTest {
    private val wifi = network("wlan0", index = 3, "192.168.1.20")
    private val cable = network("eth0", index = 2, "192.168.1.77")

    @Test
    fun aCableAndWifiOnOneSubnetAreOneLink() {
        assertAll(
            { assertEquals(listOf(wifi), listOf(wifi, cable).onePerLink(current = emptySet())) },
            { assertEquals(listOf(cable), listOf(wifi, cable).onePerLink(current = setOf(cable)), "what works stays") },
        )
    }

    @Test
    fun differentSubnetsAreDifferentLinks() {
        val neighbour = network("eth0", index = 2, "192.168.2.20")
        val narrower = network("eth1", index = 4, "192.168.1.21", prefixLength = 28)
        assertEquals(3, listOf(wifi, neighbour, narrower).onePerLink(current = emptySet()).size)
    }

    @Test
    fun selfAssignedAddressesSayNothingAboutTheLink() {
        val phone = network("en5", index = 9, "169.254.10.1", prefixLength = 16)
        val dock = network("en7", index = 11, "169.254.20.1", prefixLength = 16)
        assertEquals(listOf(phone, dock), listOf(phone, dock).onePerLink(current = emptySet()))
    }

    /** Reads this machine's own interfaces, whatever they are, and sends nothing. */
    @Test
    fun loopbackIsNeverAmongTheNetworks() {
        assertTrue(LocalNetwork.all().none { it.address.isLoopbackAddress })
    }
}
