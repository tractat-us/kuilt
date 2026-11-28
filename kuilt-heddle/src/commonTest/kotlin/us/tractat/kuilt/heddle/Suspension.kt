package us.tractat.kuilt.heddle

import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** What [observingSuspension] saw: the call's answer, and whether the call suspended before giving it. */
internal class Observed<out T>(val value: T, val suspended: Boolean)

/**
 * Run [block] in the caller's coroutine and answer what it returned, and whether it suspended on
 * the way. A stress's witness that a caller really queued, read from the test side with no counter in
 * the code under test.
 *
 * It adds no suspension point of its own. A [block] that returns without suspending returns here
 * directly. One that suspends is resumed by its own dispatcher, and that resumption calls straight
 * into the caller's continuation, so the answer reaches the caller with no dispatch and no
 * cancellation check in between: the caller holds what [block] returned as surely as if it had called
 * [block] itself.
 */
internal suspend fun <T> observingSuspension(block: suspend () -> T): Observed<T> =
    suspendCoroutineUninterceptedOrReturn { caller ->
        val resumed = Continuation<T>(caller.context) { result -> caller.resumeWith(result.map { Observed(it, suspended = true) }) }
        val answer = block.startCoroutineUninterceptedOrReturn(resumed)
        if (answer === COROUTINE_SUSPENDED) {
            COROUTINE_SUSPENDED
        } else {
            @Suppress("UNCHECKED_CAST")
            Observed(answer as T, suspended = false)
        }
    }
