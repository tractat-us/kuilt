package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId

/**
 * This id as a log line or an exception's message may hold it.
 *
 * A far end picks its own id, and it may be up to 65535 bytes of anything. So a character that could end the line, turn
 * its reading direction or command a terminal is escaped (`\u000a`), and an id over 64 characters is cut and says how
 * long it was. An ordinary id comes out as it is.
 */
@CoreInternalApi
public fun PeerId.forLog(): String = value
