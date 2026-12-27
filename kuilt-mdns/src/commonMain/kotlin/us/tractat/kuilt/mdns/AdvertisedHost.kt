package us.tractat.kuilt.mdns

/**
 * The host to dial out of what a service advertised, or `null` when no URL can hold any of [hosts]. The
 * advertisement is another device's text, so a malformed host is passed over and nothing here throws.
 *
 * The first usable one wins, except that a link-local IPv6 address is taken only when there is nothing
 * else. It is dialled through a named interface (`fe80::1%en0`), and not every WebSocket client takes an
 * interface in a URL. See [MDNSAdvertisement.wsUrl].
 */
internal fun hostToDial(hosts: List<String>): String? {
    val usable = hosts.filter { it.fitsInAUrl() }
    return usable.firstOrNull { !it.isLinkLocalIpv6() } ?: usable.firstOrNull()
}

/** This host as a URL writes it: an IPv6 address in brackets, anything else as it is. */
internal fun String.asUrlHost(): String = if (':' in this && !startsWith('[')) "[$this]" else this

/** An IPv6 address in `fe80::/10`, which means nothing without the interface it is reached through. */
internal fun String.isLinkLocalIpv6(): Boolean = LINK_LOCAL_IPV6.matchesAt(this, 0)

/**
 * Whether a URL can hold this as its host and nothing more. Otherwise part of it would be read as a port,
 * a path or a user name. Ktor dials `localhost` for an empty host, so that does not fit either.
 */
private fun String.fitsInAUrl(): Boolean =
    if (':' in this) IPV6.matches(this) else isNotEmpty() && none { it in URL_SYNTAX || it.isWhitespace() || it.isISOControl() }

private val LINK_LOCAL_IPV6 = Regex("fe[89ab][0-9a-f]:", RegexOption.IGNORE_CASE)

/** An IPv6 address's characters, and the interface a link-local one may name. Not a check of its groups. */
private val IPV6 = Regex("[0-9a-fA-F:.]+(%[0-9a-zA-Z._~-]+)?")

private const val URL_SYNTAX = "/?#@[]\\%<>\"^`{|}"
