package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.test.testCapabilityFlow
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A mesh whose links the test cuts and joins. A frame arrives up to [maxDelay] late, so frames overtake each other, and a
 * share [repeats] of them arrives twice.
 */
internal class PresenceNet(
    private val scope: CoroutineScope,
    private val random: Random = Random(0),
    private val maxDelay: Duration = Duration.ZERO,
    private val repeats: Double = 0.0,
) {
    private val live = mutableMapOf<PeerId, NetSeam>()
    private val cut = mutableSetOf<Set<PeerId>>()

    /** A peer that ended may come back under its id. */
    fun open(id: String): NetSeam {
        val seam = NetSeam(PeerId(id))
        check(seam.selfId !in live) { "$id is still here" }
        live[seam.selfId] = seam
        publishPeers()
        return seam
    }

    fun cut(a: String, b: String) {
        cut += setOf(PeerId(a), PeerId(b))
        publishPeers()
    }

    fun join(a: String, b: String) {
        cut -= setOf(PeerId(a), PeerId(b))
        publishPeers()
    }

    fun joinAll() {
        cut.clear()
        publishPeers()
    }

    private fun linked(a: PeerId, b: PeerId) = a != b && setOf(a, b) !in cut

    private fun publishPeers() = live.values.forEach { seam ->
        seam.peers.value = Roster(seam.selfId, live.keys.filter { linked(seam.selfId, it) }.toSet())
    }

    inner class NetSeam(override val selfId: PeerId) : Seam {
        override val peers = MutableStateFlow(Roster(selfId))
        override val state = MutableStateFlow<SeamState>(SeamState.Woven)
        override val capability = testCapabilityFlow()
        private val inbox = Channel<Swatch>(MORE_THAN_EVER_WAITS)

        /** Runs once the replicator has a frame, and before any collector of its state: where another thread can get in. */
        var afterFrame: () -> Unit = {}

        override val incoming: Flow<Swatch> = flow {
            inbox.receiveAsFlow().collect {
                emit(it)
                afterFrame()
            }
        }

        override suspend fun broadcast(payload: ByteArray) =
            peers.value.others.sortedBy { it.value }.forEach { carry(it, payload) }

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) = carry(peer, payload)

        private fun carry(to: PeerId, payload: ByteArray) {
            if (live[selfId] !== this || !linked(selfId, to)) return
            repeat(if (random.nextDouble() < repeats) 2 else 1) {
                val late = if (maxDelay == Duration.ZERO) 0L else random.nextLong(maxDelay.inWholeMilliseconds)
                scope.launch {
                    if (late > 0) delay(late.milliseconds)
                    val inbox = live[to]?.takeIf { linked(selfId, to) }?.inbox ?: return@launch
                    val taken = inbox.trySend(Swatch(payload.copyOf(), selfId))
                    check(taken.isSuccess || taken.isClosed) { "rig: ${to.value} reads too slowly" }
                }
            }
        }

        override suspend fun close(reason: CloseReason) = dies()

        override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported

        /** Cannot tell: each frame is handed over whole, so there is never a part of one that has come. */
        override fun arrivedFrom(peer: PeerId): Long? = null

        fun dies() {
            if (live[selfId] === this) {
                live.remove(selfId)
                publishPeers()
            }
            state.value = SeamState.Torn(CloseReason.Normal)
            inbox.close()
        }
    }

    private companion object {
        const val MORE_THAN_EVER_WAITS = 1_024
    }
}
