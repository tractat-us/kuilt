package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** [passkeyRpIdRefusal]: the rpIds no page can hold a statement-signing passkey under (#3958). */
class PasskeyAvailabilityTest {
    @Test
    fun ipRpIdIsUnavailable() {
        val ips = listOf("192.168.1.20", "127.0.0.1", "10.1", "0x7f.1", "192.168.1.20.", "::1", "fe80::1", "[fe80::1]", "[::ffff:192.168.1.20]")
        assertAll(*ips.map { ip -> { assertEquals(PasskeyAvailability.RpIdIsAnIpAddress, passkeyRpIdRefusal(ip), ip) } }.toTypedArray())
    }

    /** Iain's ruling on K1 (#3958): a signature counts only from `https://<rpId>`, which a local board lacks. */
    @Test
    fun localhostIsUnavailable() {
        val hosts = listOf("localhost", "LOCALHOST", "localhost.", "board.localhost")
        assertAll(*hosts.map { host -> { assertEquals(PasskeyAvailability.RpIdIsLocalhost, passkeyRpIdRefusal(host), host) } }.toTypedArray())
    }

    /** The control: a domain, digits in a label that is not the last included, is no obstacle. */
    @Test
    fun aDomainIsNoObstacle() {
        val domains = listOf("example.com", "board.example", "1password.com", "192.168.1.20.example", "localhost.example", "0x7f.example")
        assertAll(*domains.map { domain -> { assertNull(passkeyRpIdRefusal(domain), domain) } }.toTypedArray())
    }
}
