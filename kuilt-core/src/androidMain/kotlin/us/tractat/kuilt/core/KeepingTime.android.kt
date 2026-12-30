package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineDispatcher

/** Its threads all have the same priority, and a timer's coroutine takes its turn among the others. */
internal actual fun timeKeeper(): CoroutineDispatcher? = null
