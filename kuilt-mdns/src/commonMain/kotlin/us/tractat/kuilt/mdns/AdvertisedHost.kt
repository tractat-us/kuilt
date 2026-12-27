package us.tractat.kuilt.mdns

import io.github.oshai.kotlinlogging.KotlinLogging

private val discovererLogger = KotlinLogging.logger("us.tractat.kuilt.mdns.MDNSServiceDiscoverer")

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

/**
 * The path to dial out of the `wsPath` a service [advertised], [MDNSAdvertisement.DEFAULT_WS_PATH] when it
 * advertised none, or `null` when a URL would not read it as a path and nothing more. It is joined straight
 * after the port, so `@other.example/x` would dial `other.example` (#4650).
 */
internal fun pathToDial(advertised: String?): String? =
    (advertised ?: MDNSAdvertisement.DEFAULT_WS_PATH).takeIf { it.isAUrlPath() }

/**
 * [pathToDial], for a discoverer: a `null` also logs that the service is skipped. The line leaves out the path
 * and the service's name, which are the other device's text.
 */
internal fun pathToDialOrLogSkip(advertised: String?): String? =
    pathToDial(advertised).also { path ->
        if (path == null) discovererLogger.debug { "skipping a service: its advertised wsPath (${advertised?.length} characters) is not a URL path" }
    }

/** For an advertiser: refuses a [wsPath] that every joiner's [pathToDial] would skip, so its host would never be found (#4664). */
internal fun requirePathToDial(wsPath: String) {
    require(pathToDial(wsPath) != null) {
        "Joiners would skip a service advertised at wsPath `$wsPath`. It must start with `/`, and hold no `?`, `#`, " +
            "whitespace, control character, or `%` without two hex digits after it."
    }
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

/**
 * Whether a URL reads this as its path alone. The leading `/` ends the host and port. After it only a `?` or
 * a `#` starts another part. A space or a line break would end the path in the request itself, and Ktor
 * throws on a `%` that escapes nothing.
 */
private fun String.isAUrlPath(): Boolean =
    startsWith('/') && none { it in "?#" || it.isWhitespace() || it.isISOControl() } && !BROKEN_ESCAPE.containsMatchIn(this)

private val BROKEN_ESCAPE = Regex("%(?![0-9a-fA-F]{2})")

private val LINK_LOCAL_IPV6 = Regex("fe[89ab][0-9a-f]:", RegexOption.IGNORE_CASE)

/** An IPv6 address's characters, and the interface a link-local one may name. Not a check of its groups. */
private val IPV6 = Regex("[0-9a-fA-F:.]+(%[0-9a-zA-Z._~-]+)?")

private const val URL_SYNTAX = "/?#@[]\\%<>\"^`{|}"
