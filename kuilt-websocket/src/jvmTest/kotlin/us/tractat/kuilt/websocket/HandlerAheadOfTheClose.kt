package us.tractat.kuilt.websocket

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import io.ktor.server.netty.NettyApplicationEngine
import io.netty.channel.IoEventLoop
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import io.netty.channel.socket.nio.NioServerSocketChannel
import kotlinx.coroutines.CoroutineName
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation

/**
 * Forces the order in which a server can cut off a client before the Close has reached its socket (#4945).
 *
 * Netty writes to a socket on one thread, the socket's own loop. Ktor runs the parts of a session on any loop, so the
 * handler can be on that very loop while Ktor's writer, on another, hands over the Close. The Close then waits for the
 * handler to be done with the loop. A handler that ends without letting go of it ends the session, and that closes the
 * socket at once.
 *
 * So here the handler runs on the socket's loop and all the rest on another. The handler is held while it logs the
 * refusal, until the writer has done its part.
 */
internal class HandlerAheadOfTheClose : AutoCloseable {
    private val held = AtomicInteger()

    /** How many refusals waited for the writer. */
    val timesHeld: Int get() = held.get()

    private val loops = object : MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory()) {
        val ofTheSocket: IoEventLoop by lazy { iterator().next() as IoEventLoop }
        val ofTheRest: IoEventLoop by lazy { iterator().asSequence().last() as IoEventLoop }

        /** Each socket is given this one. */
        override fun next(): IoEventLoop = ofTheSocket

        /** What Ktor runs a session on. A coroutine that is resumed comes as its own continuation. */
        override fun execute(command: Runnable) {
            val name = (command as? Continuation<*>)?.context?.get(CoroutineName)?.name
            (if (name == HANDLER) ofTheSocket else ofTheRest).execute(command)
        }
    }

    private val logger = LoggerFactory.getLogger("us.tractat.kuilt.websocket.KtorServerLoom") as Logger
    private val holdsTheHandler = object : AppenderBase<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) {
            if ("ws.link.refused" !in event.formattedMessage || !loops.ofTheSocket.inEventLoop()) return
            // The writer was woken before the handler was, so it is ahead of this.
            loops.ofTheRest.submit { }.get()
            held.incrementAndGet()
        }
    }.also {
        it.start()
        logger.addAppender(it)
    }

    fun install(engine: NettyApplicationEngine.Configuration) {
        engine.configureBootstrap = {
            group(MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory()), loops)
            channel(NioServerSocketChannel::class.java)
        }
    }

    override fun close() {
        logger.detachAppender(holdsTheHandler)
        holdsTheHandler.stop()
    }

    private companion object {
        /** Ktor's name for the coroutine that runs a WebSocket handler. */
        const val HANDLER = "raw-ws-handler"
    }
}
