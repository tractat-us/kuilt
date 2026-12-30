package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineDispatcher

/** There is one thread, and no priorities. */
internal actual fun timeKeeper(): CoroutineDispatcher? = null
