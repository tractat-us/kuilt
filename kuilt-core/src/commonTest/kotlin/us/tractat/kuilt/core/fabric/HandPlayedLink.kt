@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.test.assertNull

/** Our end of a link, which takes frames or does not, and the far end, which reads and reports all that came. */
internal class HandPlayedLink(private val ours: Connection, carries: Int?, pacesItself: Boolean, path: Path = ours.traits.path, tells: Boolean = true) : Connection by ours {
    /** What the transport says to a flush. */
    var flush = CompletableDeferred<FlushOutcome>(FlushOutcome.Drained)

    override val traits: LinkTraits = testLinkTraits(
        sends = if (carries == null) ours.traits.sends else FrameLimit.AtMost(carries),
<<<<<<< HEAD
        receives = if (carries == null) ours.traits.receives else FrameLimit.AtMost(carries),
        flush = Flush.Confirms { flush.await() },
=======
        flush = if (tells) Flush.Confirms { flush.await() } else Flush.No("this transport says nothing"),
>>>>>>> 8d9e1d2b3 (core: a flush waits for the far end's report where the transport cannot tell (#4572))
        native = if (pacesItself) setOf(Paced) else emptySet(),
    ).copy(path = path)

    /** The first byte of each payload. */
    val heard = mutableListOf<Int>()
    var saidGoodbye = false

    /** How many frames the transport has been given and has not taken. */
    var atOnce = 0

    private var gate = CompletableDeferred(Unit)
    private var reports = CompletableDeferred(Unit)
    private var free = 0
    private var dead = false

    /** From here on the transport takes no frame, and says nothing. */
    fun stop() = stopAfter(0)

    /** As [stop], but it takes [count] more. */
    fun stopAfter(count: Int) {
        free = count
        gate = CompletableDeferred()
    }

    fun goOn() {
        gate.complete(Unit)
    }

    /** The transport gives up on the frame that it has in hand, and on all that follow. */
    fun fail() {
        dead = true
        gate.complete(Unit)
    }

    /** The far end reads on, and none of its reports come through. So this end's window fills. */
    fun reportsStop() {
        reports = CompletableDeferred()
    }

    fun reportsGoOn() {
        reports.complete(Unit)
    }

    private val broken = CompletableDeferred<Throwable?>()

    /** The transport's stream ends with [cause]. */
    fun breakWith(cause: Throwable) {
        broken.complete(cause)
    }

    override val incoming: Flow<ByteArray> = merge(
        ours.incoming.onEach { reports.await() }.onCompletion { broken.complete(null) },
        flow { if (broken.await() != null) throw Broken() },
    ).catch { throw if (it is Broken) checkNotNull(broken.await()) else it }

    /** Stands for the cause inside [merge], which would take a cancellation for a stream that has merely ended. */
    private class Broken : Exception()

    override suspend fun send(frame: ByteArray) {
        atOnce++
        if (free > 0) free-- else gate.await()
        check(!dead) { "the link is dead" }
        ours.send(frame)
        atOnce--
    }

    var isClosed = false
        private set

    /** What a close here waits for, once it has begun. */
    var closing = CompletableDeferred(Unit)

    override suspend fun close() {
        isClosed = true
        closing.await()
        ours.close()
    }

    var isCut = false
        private set

    override suspend fun abort() {
        isCut = true
        ours.abort()
    }
}

/** Links [peer] to [hub]. Of two links the one with the lower [nonce] wins. The transport [tells] what a flush asks, or cannot. */
internal suspend fun TestScope.joinByHand(hub: Mesh, peer: PeerId, nonce: Int = 0, carries: Int? = null, pacesItself: Boolean = false, path: Path? = null, tells: Boolean = true): HandPlayedLink {
    val (mine, theirs) = connectionPair()
<<<<<<< HEAD
    val far = HandPlayedLink(mine, carries, pacesItself, path ?: mine.traits.path)
    val theirEnd = HandPlayedLink(theirs, carries, pacesItself)
=======
    val far = HandPlayedLink(mine, carries, pacesItself, path ?: mine.traits.path, tells)
    val theirEnd = HandPlayedLink(theirs, carries = null, pacesItself)
>>>>>>> 8d9e1d2b3 (core: a flush waits for the far end's report where the transport cannot tell (#4572))
    val link = async {
        val wanted = if (pacesItself) setOf(Replaceable) else setOf(Paced, Replaceable)
        val settings = LinkSettings(offers = wanted, needs = wanted)
        val always = Always(ByteArray(ReplaceableSettings.NONCE_BYTES) { nonce.toByte() })
        FormedLink.greet(theirEnd, peer, settings, LinkAdmission.AcceptAll, StandardTestDispatcher(testScheduler), always).connection
    }
    hub.addLink(far)
    backgroundScope.launch {
        val read = runCatchingCancellable {
            link.await().incoming.collect { frame ->
                when (MeshWire.decode(frame)) {
                    MeshWireFrame.Data -> far.heard += frame[MeshWire.TYPE_BYTES].toInt()
                    MeshWireFrame.Goodbye -> far.saidGoodbye = true
                }
            }
        }
        // A link that the test broke ends with a failure.
        read.exceptionOrNull()?.let { assertNull(it as? AssertionError) }
    }
    runCurrent()
    return far
}
