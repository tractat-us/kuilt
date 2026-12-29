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
 * A link that can die with only one end knowing, as when a phone sleeps and its peer gives it up. Or with neither end knowing, as when
 * a phone changes networks.
 *
 * It works over any transport. A real one that is cut tells both ends, so this keeps that from the seam on an end that is not to know. Give
 * [awake] and [asleep] to the two seams, and then call [die] or [dieUnnoticed].
 */
public class OneSidedLink(awake: Connection, asleep: Connection) {
    private val dead = atomic(false)
    private val unnoticed = atomic(false)
    private val ends = listOf(awake, asleep)

    /** The end that finds out about [die]: from then on its [Connection.incoming] ends and its sends throw. */
    public val awake: Connection = End(awake, findsOut = true)

    /** The end that does not: once the link is dead, it hears nothing, and what it sends goes nowhere and looks sent. */
    public val asleep: Connection = End(asleep, findsOut = false)

    /** From now on, nothing crosses. Only [awake] can tell. */
    public suspend fun die() {
        dead.value = true
        ends.forEach { it.abort() }
    }

    /** From now on, nothing crosses, and neither end can tell. */
    public suspend fun dieUnnoticed() {
        unnoticed.value = true
        die()
    }

    private inner class End(private val delegate: Connection, private val findsOut: Boolean) : Connection by delegate {
        /** The link is dead, and this end is not to know. */
        private val isFooled: Boolean get() = dead.value && (!findsOut || unnoticed.value)

        override val incoming: Flow<ByteArray> = delegate.incoming
            .filterNot { isFooled }
            .catch { failure -> if (!isFooled) throw failure }
            .onCompletion { failure -> if (failure == null && isFooled) awaitCancellation() }

        override suspend fun send(frame: ByteArray) {
            // Read once: the link can die between two reads, and an end that is not to know must not hear of it.
            if (dead.value) {
                if (isFooled) return
                error("the link is dead")
            }
            try {
                delegate.send(frame)
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                // It was under way when the link died, and this end is not to know.
                if (!isFooled) throw failure
            }
        }
    }
}
