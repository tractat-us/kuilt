package us.tractat.kuilt.nw.sockets

import java.io.IOException

/**
 * A link could not be opened, or an open one broke. An [IOException] and never a cancellation, so a
 * caller can tell a dead link from its own cancelled coroutine.
 *
 * The message names what failed and never the key, or the identity the other side sent.
 */
internal class PskSocketException(message: String, cause: Throwable? = null) : IOException(message, cause)
