package us.tractat.kuilt.identity

/**
 * Whether this page can hold a passkey that signs persona statements under a relying party id, and
 * if not, why: what `BrowserPasskeys.availability` answers before an app offers "protect this board
 * with a passkey".
 *
 * Only [Available] means yes. Every other arm names something the app cannot fix by asking again:
 * the board would have to be served from somewhere else.
 *
 * @sample us.tractat.kuilt.identity.samplePasskeyOffer
 */
public sealed interface PasskeyAvailability {
    /** A passkey can be made here, and the statements it signs will count. */
    public data object Available : PasskeyAvailability

    /**
     * The rpId is an IP address, such as `192.168.1.20` or `fe80::1`. A WebAuthn relying party id is
     * a domain, never an address, so a board on a LAN IP never holds a passkey.
     */
    public data object RpIdIsAnIpAddress : PasskeyAvailability

    /**
     * The rpId is `localhost` or under it. A passkey's signature counts only from the origin
     * `https://<rpId>` ([WebAuthnSignature]), which a local board does not have.
     */
    public data object RpIdIsLocalhost : PasskeyAvailability

    /**
     * The page is not `https://` followed by exactly the rpId: another host, a port, or `http://`.
     * A passkey's signature counts only from that one origin, so one made here would sign nothing
     * that counts. [pageOrigin] is the origin the page has.
     */
    public data class PageOriginIsNotTheRpId(public val pageOrigin: String) : PasskeyAvailability

    /** The page is not a secure context, so the browser offers no WebAuthn at all. */
    public data object InsecureContext : PasskeyAvailability

    /** The browser has no WebAuthn (`navigator.credentials` or `PublicKeyCredential` is missing). */
    public data object Unsupported : PasskeyAvailability
}

/**
 * Why [rpId] can never hold a statement-signing passkey, whatever the page: an IP address or
 * `localhost`. `null` when the rpId itself is no obstacle. A host is an IP address when it holds a
 * `:` or `[` (IPv6), or its last label is a number (`127.0.0.1`, `10.1`, `0x7f.1`), as a URL parser
 * reads an IPv4 address.
 */
internal fun passkeyRpIdRefusal(rpId: String): PasskeyAvailability? {
    val host = rpId.lowercase().trimEnd('.')
    if (host.contains(':') || host.startsWith("[")) return PasskeyAvailability.RpIdIsAnIpAddress
    val last = host.substringAfterLast('.')
    val numeric = last.all { it.isDigit() } || (last.startsWith("0x") && last.drop(2).all { it.isDigit() || it in 'a'..'f' })
    if (last.isNotEmpty() && numeric) return PasskeyAvailability.RpIdIsAnIpAddress
    if (host == LOCALHOST || host.endsWith(".$LOCALHOST")) return PasskeyAvailability.RpIdIsLocalhost
    return null
}

private const val LOCALHOST = "localhost"
