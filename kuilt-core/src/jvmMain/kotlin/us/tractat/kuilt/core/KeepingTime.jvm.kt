package us.tractat.kuilt.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlin.coroutines.ContinuationInterceptor

/** Its threads all have the same priority, and a timer's coroutine takes its turn among the others. */
internal actual fun timeKeeper(): CoroutineDispatcher? = null

internal actual fun strictly(dispatcher: ContinuationInterceptor): CoroutineDispatcher? = null
