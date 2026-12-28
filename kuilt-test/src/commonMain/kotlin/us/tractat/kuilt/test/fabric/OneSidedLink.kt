package us.tractat.kuilt.test.fabric

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.onCompletion
import us.tractat.kuilt.core.fabric.Connection

/**
 * A link that can die with only one end knowing, as when a phone sleeps and its peer gives it up.
 *
 * It works over any transport. A real one that is cut tells both ends, so [asleep] keeps that from the seam on it. Give
 * [awake] and [asleep] to the two seams, and then call [die].
 */
public class OneSidedLink(awake: Connection, asleep: Connection) {
    private val dead = atomic(false)
    private val ends = listOf(awake, asleep)

    /** The end that finds out: once dead, its [Connection.incoming] ends and its sends throw. */
    public val awake: Connection = Awake(awake)

    /** The end that does not: once dead, it hears nothing, and what it sends goes nowhere and looks sent. */
    public val asleep: Connection = Asleep(asleep)

    /** From now on, nothing crosses. Only [awake] can tell. */
    public suspend fun die() {
        dead.value = true
        ends.forEach { it.abort() }
    }

    private inner class Awake(private val delegate: Connection) : Connection by delegate {
        override suspend fun send(frame: ByteArray) {
            check(!dead.value) { "the link is dead" }
            delegate.send(frame)
        }
    }

    private inner class Asleep(private val delegate: Connection) : Connection by delegate {
        override val incoming: Flow<ByteArray> = delegate.incoming
            .filterNot { dead.value }
            .catch { failure -> if (!dead.value) throw failure }
            .onCompletion { failure -> if (failure == null && dead.value) awaitCancellation() }

        override suspend fun send(frame: ByteArray) {
            if (dead.value) return
            try {
                delegate.send(frame)
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                // It was under way when the link died, and this end is not to know.
                if (!dead.value) throw failure
            }
        }
    }
}
