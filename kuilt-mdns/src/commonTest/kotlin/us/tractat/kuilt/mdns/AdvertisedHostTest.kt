package us.tractat.kuilt.mdns

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which of the hosts another device advertised is dialled (#4623). */
class AdvertisedHostTest {
    @Test
    fun theFirstHostThatNeedsNoInterfaceIsDialled() {
        assertEquals("10.0.0.1", hostToDial(listOf("fe80::1%en0", "10.0.0.1", "2001:db8::1")))
        assertEquals("2001:db8::1", hostToDial(listOf("febf::1%en0", "2001:db8::1", "10.0.0.1")))
    }

    @Test
    fun aLinkLocalAddressIsDialledWhenThereIsNothingElse() {
        assertEquals("FE80::1%en0", hostToDial(listOf("FE80::1%en0", "fe80::2%en1")))
    }

    /** `fec0::/10` is past the link-local range, and a name may begin with the same letters. */
    @Test
    fun onlyTheLinkLocalRangeWaits() {
        listOf("fec0::1", "fe8::1", "fe80.local.", "fe80").forEach { host ->
            assertEquals(host, hostToDial(listOf(host, "10.0.0.1")))
        }
    }

    @Test
    fun aHostThatNoUrlCanHoldIsPassedOver() {
        val malformed = listOf(
            "", " ", "a b.local.", "a.local./x", "u@a.local.", "a.local.?q", "a.local.#f", "a.local.:80", "a\nb", "a%zz",
            "[::1", "::1]", "::1%", "::1%en0/x", "::1%25en0@b", "::g",
        )

        malformed.forEach { host -> assertNull(hostToDial(listOf(host)), "host `$host`") }
        assertEquals("laptop.local.", hostToDial(malformed + "laptop.local."))
    }

    @Test
    fun aNameInAnyLanguageIsKept() {
        listOf("büro-mac.local.", "my_pc", "localhost", "192.168.1.5").forEach { host -> assertEquals(host, hostToDial(listOf(host))) }
    }
}
