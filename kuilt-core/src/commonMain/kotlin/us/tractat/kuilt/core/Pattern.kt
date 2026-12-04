package us.tractat.kuilt.core

/**
 * Configuration for opening a new peer session.
 *
 * Forward-compatible: new fields should be added with defaults so existing
 * callers are unaffected.
 *
 * [roomKey] is this host's stable room identity — the value a joiner must target
 * to be admitted. It defaults to `null`, meaning **this host declares no room**
 * and admits any joiner that names none (the permissive default); set it explicitly
 * to bind admission to a room, e.g. when several hosts share a session name but must
 * remain distinct rooms (e.g. two `host()` sessions on one flat in-memory mesh).
 * A joiner declares which room it wants via [Tag.roomKey]; the host admits only
 * when the targets agree or the joiner names none. A joiner that names a room is
 * not admitted by a host that declares none: that host cannot vouch for the room,
 * so it signs no target and the joiner refuses (see [Tag.roomKey]). A joiner older
 * than session protocol 11 gets a challenge with no target in it, and such a host
 * still admits it.
 *
 * Keeping this nullable — rather than defaulting it to [sessionName] — keeps
 * room identity an explicit, opt-in concept, orthogonal to the (already
 * overloaded) session name.
 */
public data class Pattern(
    val sessionName: String,
    val maxPeers: Int = 6,
    val roomKey: String? = null,
) {
    /**
     * Says whether [roomKey] is set, never what it is. On kuilt-nw it is the bearer secret the TLS
     * pre-shared key is derived from, and a pattern is stringified wherever a [Rendezvous.New] is, an
     * exception message included (#4122). `equals`/`hashCode`/`copy` keep the full key.
     */
    override fun toString(): String =
        "Pattern(sessionName=$sessionName, maxPeers=$maxPeers, roomKey=${if (roomKey == null) "null" else "<redacted>"})"
}
