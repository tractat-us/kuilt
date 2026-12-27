package us.tractat.kuilt.mdns

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Which `wsPath` another device advertised is dialled (#4650). */
class AdvertisedPathTest {
    @Test
    fun aPathThatWouldChangeTheDialIsRefused() {
        PATHS_NOT_TO_DIAL.forEach { path -> assertNull(pathToDial(path), "path `$path`") }
    }

    /** After the first `/`, an `@` or a `:` is part of the path. */
    @Test
    fun aPathIsKeptAsItWasAdvertised() {
        listOf("/peer", "/", "/ws/room-1", "/@a:b/x", "/a%2Fb%3f", "/büro").forEach { path ->
            assertEquals(path, pathToDial(path))
        }
    }

    @Test
    fun aServiceThatAdvertisesNoPathIsDialledAtTheDefault() {
        assertEquals(MDNSAdvertisement.DEFAULT_WS_PATH, pathToDial(null))
    }
}

/**
 * Paths another device could advertise that would send a joiner to another host, or with another request
 * (#4650). Each platform's discoverer is tested with all of them.
 */
internal val PATHS_NOT_TO_DIAL =
    listOf(
        "@other.example/x", ":pw@other.example/x", ".other.example/x", "0/x", "peer", "", "\\peer",
        "?q", "/a?q", "/a?peer=other", "#f", "/a#f",
        "/a\nb", "/a\r\nHost: other.example", "/a\u0000b", "/a\tb", "/a b", "/a\u2028b",
        "/a%", "/a%2", "/a%zz",
    )
