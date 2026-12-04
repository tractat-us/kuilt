package us.tractat.kuilt.websocket

import io.netty.channel.Channel
import io.netty.channel.ChannelPipeline
import io.netty.channel.nio.AbstractNioChannel
import java.io.IOException
import java.lang.reflect.Method
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Every connection a rig's Netty server accepted, so the rig can cut them itself and then prove they
 * are gone (#4087).
 *
 * A mid-session-death rig used to rely on `server.stop(0, 500)` to drop the connection under a live
 * session. It usually does. Sometimes it does not: every event loop terminates and the accepted socket
 * stays open, unregistered and unread, so the far end never sees end-of-stream and stays `Woven`. The
 * suite then waits for a tear that never comes, until `runTest`'s 30-second backstop. It reproduced in
 * about half of fresh JVMs at `-XX:ActiveProcessorCount=1`. So the rig must not trust `stop()`:
 *
 *  - [sever] closes each accepted connection through its own, still-running event loop, and waits for
 *    the close to finish. That is the death the rig injects.
 *  - [requireAllClosed] runs after `stop()` returns and fails at once, naming every connection still
 *    open, if [sever] did not do its job. It checks socket state, not the rig's own bookkeeping, so it
 *    still fires if severing breaks.
 *
 * The same class lives in the jvmTest of `:kuilt-mdns`, `:kuilt-websocket` and `:kuilt-cluster`, each
 * of which stops a Netty server under a live connection. A test source set is not shared across
 * modules here, and putting this in `:kuilt-test` would give a published module a Netty dependency,
 * so the three copies are kept identical except for the package.
 */
internal class AcceptedChannels {
    private val channels = CopyOnWriteArrayList<Channel>()

    /** Wire this as Ktor's `channelPipelineConfig`: Netty calls it once for each accepted connection. */
    fun record(pipeline: ChannelPipeline) {
        channels += pipeline.channel()
    }

    /**
     * How many connections [record] has seen. A check over none passes by absence, so a rig that relies
     * on [requireAllClosed] asserts this is not zero.
     */
    val recorded: Int get() = channels.size

    /**
     * Closes every accepted connection that is still open, and waits up to [CLOSE_WAIT_MILLIS] for each.
     * Returns how many were open, so the rig can assert it severed the connection it meant to.
     */
    fun sever(): Int {
        val open = channels.filter { it.isOpen }
        open.forEach { it.close().awaitUninterruptibly(CLOSE_WAIT_MILLIS) }
        return open.size
    }

    /**
     * Fails if any accepted connection is still open. Call it after `server.stop()` returns.
     *
     * The message names each leaked connection's Netty state (`isOpen`, `isRegistered`), its event
     * loop's, and the JDK socket's, beside [seams], the caller's rendering of both seams' states. Before
     * it throws it closes the leaked sockets, so the far end sees end-of-stream and the test's own
     * teardown does not wait on a connection nobody reads.
     */
    fun requireAllClosed(seams: () -> String) {
        val leaked = channels.filter { it.isOpen }
        if (leaked.isEmpty()) return
        val report = leaked.joinToString(separator = "\n") { "  ${describe(it)}" }
        val seamStates = seams()
        leaked.forEach(::forceClose)
        error(
            "mid-session-death rig: ${leaked.size} of ${channels.size} accepted connection(s) still open " +
                "after server.stop() returned, so the far end cannot see the death (#4087). $seamStates\n$report",
        )
    }

    private fun describe(channel: Channel): String {
        val loop = channel.eventLoop()
        return "${channel.javaClass.simpleName} id=${channel.id()} local=${channel.localAddress()} " +
            "remote=${channel.remoteAddress()} netty[isOpen=${channel.isOpen} isActive=${channel.isActive} " +
            "isRegistered=${channel.isRegistered}] eventLoop[isShuttingDown=${loop.isShuttingDown} " +
            "isTerminated=${loop.isTerminated}] ${describeJdkSocket(channel)}"
    }

    private fun describeJdkSocket(channel: Channel): String {
        val socket = try {
            jdkSocket(channel)
        } catch (failure: ReflectiveOperationException) {
            return "jdk[unreadable: $failure]"
        } ?: return "jdk[not an NIO channel]"
        return "jdk[isOpen=${socket.isOpen} isConnected=${socket.isConnected} isRegistered=${socket.isRegistered}]"
    }

    /** Netty's close where its loop still runs; the JDK socket's own close where it does not. */
    private fun forceClose(channel: Channel) {
        if (!channel.eventLoop().isTerminated) channel.close().awaitUninterruptibly(CLOSE_WAIT_MILLIS)
        if (!channel.isOpen) return
        try {
            jdkSocket(channel)?.close()
        } catch (_: IOException) {
            // The rig is already failing with the leak named; a socket that will not close adds nothing.
        } catch (_: ReflectiveOperationException) {
            // Likewise: the report above already says the JDK socket was unreadable.
        }
    }

    private fun jdkSocket(channel: Channel): SocketChannel? =
        (channel as? AbstractNioChannel)?.let { JAVA_CHANNEL.invoke(it) as? SocketChannel }

    private companion object {
        const val CLOSE_WAIT_MILLIS = 1_000L

        /** `AbstractNioChannel.javaChannel()` is protected; the JDK socket's state is only reachable through it. */
        val JAVA_CHANNEL: Method =
            AbstractNioChannel::class.java.getDeclaredMethod("javaChannel").apply { isAccessible = true }
    }
}
