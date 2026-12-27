package us.tractat.kuilt.mdns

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
