package us.tractat.kuilt.examples.roompeer

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.session.Room

/** Nothing: a kuilt of this version is refused at the door, and its messages are not those of the floor. */
@Suppress("UNUSED_PARAMETER")
internal fun dataCommands(
    room: Room,
    scope: CoroutineScope,
    breaks: String?,
    say: (String, String) -> Unit,
): Map<String, suspend (String) -> Unit> = error("a kuilt from before the floor shares no data with this one")

/** Nor a log. */
@Suppress("UNUSED_PARAMETER")
internal fun logCommands(
    room: Room,
    scope: CoroutineScope,
    breaks: String?,
    say: (String, String) -> Unit,
): Map<String, suspend (String) -> Unit> = error("a kuilt from before the floor shares no log with this one")
