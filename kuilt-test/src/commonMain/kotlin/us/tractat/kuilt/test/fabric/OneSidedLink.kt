package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filterNot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.fabric.Connection

/**
 * A link that can die with only one end knowing, as when a phone sleeps and its peer gives it up.
 *
 * Both ends are wrapped, over any transport, since a real one that closes tells the far end. Give [awake] and [asleep]
 * to the two seams, and then call [die].
 */
public class OneSidedLink(awake: Connection, asleep: Connection) {
    private val dead = MutableStateFlow(false)

    /** The end that finds out: once dead, its [Connection.incoming] ends and its sends throw. */
    public val awake: Connection = Awake(awake)

    /** The end that does not: once dead, it hears nothing, and what it sends goes nowhere and looks sent. */
    public val asleep: Connection = Asleep(asleep)

    /** From now on, nothing crosses. Only [awake] can tell. */
    public fun die() {
        dead.value = true
    }

    private inner class Awake(private val delegate: Connection) : Connection by delegate {
        override val incoming: Flow<ByteArray> = channelFlow {
            launch {
                dead.first { it }
                this@channelFlow.close()
            }
            delegate.incoming.collect { send(it) }
            this@channelFlow.close()
        }

        override suspend fun send(frame: ByteArray) {
            check(!dead.value) { "the link is dead" }
            delegate.send(frame)
        }

        // A real close would tell the far end.
        override suspend fun close() {
            if (!dead.value) delegate.close()
        }

        override suspend fun abort() {
            if (!dead.value) delegate.abort()
        }
    }

    private inner class Asleep(private val delegate: Connection) : Connection by delegate {
        override val incoming: Flow<ByteArray> = delegate.incoming
            .filterNot { dead.value }
            .onCompletion { if (it == null && dead.value) awaitCancellation() }

        override suspend fun send(frame: ByteArray) {
            if (!dead.value) delegate.send(frame)
        }
    }
}
