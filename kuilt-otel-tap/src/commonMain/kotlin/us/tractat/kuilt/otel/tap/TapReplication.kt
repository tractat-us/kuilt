@file:OptIn(us.tractat.kuilt.quilter.QuilterInternalApi::class)

package us.tractat.kuilt.otel.tap

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.WriteTooLarge
import kotlin.time.Duration

private val logger = KotlinLogging.logger("us.tractat.kuilt.otel.tap.TapOffer")

/**
 * The number of settle steps a tap [pull][LogTapClient.pull] takes before treating the
 * replicated state as converged. Bounds the settle loop so it cannot hang on a
 * permanently-churning peer; the caller's `withTimeout` bounds it in wall-clock terms.
 */
internal const val SETTLE_ITERATIONS = 32

/**
 * Suspend until a peer other than this one is present on the [Seam]. Both tap clients wait
 * for the host to appear before expecting any replicated state to arrive.
 */
internal suspend fun Seam.awaitRemotePeer() {
    peers.first { peers -> peers.any { it != selfId } }
}

/**
 * Wait for [this] replicated-state flow to stop advancing, starting from [initial]. Each
 * step waits up to [step] for the next distinct state; a quiet step means settled. Bounded
 * by [SETTLE_ITERATIONS] and (via the caller's withTimeout) by the pull timeout. Works
 * under both real time and a virtual-time test scheduler (which auto-advances the step
 * delay when nothing else is runnable).
 */
internal suspend fun <T> Flow<T>.settle(step: Duration, initial: T): T {
    var current = initial
    repeat(SETTLE_ITERATIONS) {
        val next = withTimeoutOrNull(step) { first { it != current } } ?: return current
        current = next
    }
    return current
}

/**
 * Hands [replicator] what a tap host has, for whoever is on [link]. Both tap hosts call [offer] on their timer and from
 * their public `sync()`.
 */
internal class TapOffer<S : Quilted<S>>(private val replicator: Quilter<S>, private val link: Seam) {
    /** The last snapshot that was more than the link carries. An idle host has the same one at each tick, and need not encode it again. */
    private val refused = atomic<Refused<S>?>(null)

    /**
     * Offer [snapshot], if it says anything the replicator does not hold.
     *
     * Returns `false` once the tap has nobody left to offer to, so the timer can stop. The link's state
     * is what stops an idle host, whose snapshot never changes. It is not what makes the write safe: the
     * replicator can close before the state is read as torn, and [Quilter.applyIfOpen] covers that.
     *
     * A snapshot over what the link carries is left out with a warning, since a tap must not end the app it looks into.
     */
    fun offer(snapshot: S): Boolean = when {
        link.state.value is SeamState.Torn -> false
        snapshot == replicator.state.value || isStillTooLarge(snapshot) -> true
        else -> applyOrRefuse(snapshot)
    }

    private fun isStillTooLarge(snapshot: S): Boolean =
        refused.value?.let { it.limitBytes == link.maxPayloadBytes && it.snapshot == snapshot } ?: false

    private fun applyOrRefuse(snapshot: S): Boolean = try {
        replicator.applyIfOpen(Patch(snapshot)).also { refused.value = null }
    } catch (tooLarge: WriteTooLarge) {
        if (refused.getAndSet(Refused(snapshot, tooLarge.limitBytes)) == null) logger.warn { "the tap offers nothing new, since the link does not carry it: ${tooLarge.message}" }
        true
    }
}

private class Refused<S>(val snapshot: S, val limitBytes: Int)
