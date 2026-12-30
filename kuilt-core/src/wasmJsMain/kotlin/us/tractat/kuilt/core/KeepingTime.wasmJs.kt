package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.ContinuationInterceptor

/** There is one thread, and no priorities. */
internal actual fun timeKeeper(): CoroutineDispatcher? = null

internal actual fun strictly(dispatcher: ContinuationInterceptor): CoroutineDispatcher? = null
