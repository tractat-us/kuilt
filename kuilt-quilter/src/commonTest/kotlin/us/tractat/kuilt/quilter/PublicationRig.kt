@file:OptIn(QuilterInternalApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.serializer
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId

/**
 * A rig for #4128: watches what a [Quilter] publishes and sends, and asks, at each publication and
 * each send, whether the thread doing it holds any watched replicator's lock.
 *
 * It runs over [Rga] because that is the one state for which all four published views move:
 * [Quilter.deliveredLocal] and [Quilter.cutFrontier] stay empty for a CRDT that carries no dots.
 * The dispatcher is the caller's, so the same rig runs on `UnconfinedTestDispatcher` in
 * `commonTest` and on an immediate dispatcher on a real thread in `jvmTest`.
 *
 * @param held the witness: whether this thread holds the given replicator's lock. In `commonTest`
 *   it is [Quilter.isLockHeldByThisThread], which counts holds and so reads `false` once the last
 *   one is counted down, before the lock is let go. The JVM asks the lock itself, which is the only
 *   witness that sees a publication or a send made in that gap.
 */
internal class PublicationRig(private val held: (Quilter<*>) -> Boolean) {
    /** One of the four views a [Quilter] publishes. */
    enum class Published { STATE, DELIVERED, CUT, UNIVERSAL_ACK }

    /** A collector of [view] on [replica] resumed while [phase] ran; [held] says a replicator's lock was held. */
    data class Sighting(val replica: String, val view: Published, val phase: String, val held: Boolean)

    /** A frame handed to the seam by [replica]; [held] says a replicator's lock was held. */
    data class Send(val replica: String, val kind: String, val held: Boolean)

    private val watched = mutableListOf<Quilter<*>>()
    val sightings: MutableList<Sighting> = mutableListOf()
    val sends: MutableList<Send> = mutableListOf()

    /** What the test is doing now, written into every sighting. */
    var phase: String = "setup"

    private fun anyHeld(): Boolean = watched.any(held)

    /**
     * Wraps [seam] so that each send records whether a watched lock is held. Nothing comes in until
     * [inboundOpen] completes, so a replicator built on it can be watched before its first merge.
     */
    fun seam(replica: String, seam: Seam, inboundOpen: Deferred<Unit> = CompletableDeferred(Unit)): Seam = object : Seam by seam {
        override val incoming: Flow<Swatch> = flow {
            inboundOpen.await()
            emitAll(seam.incoming)
        }

        override suspend fun broadcast(payload: ByteArray) {
            sends += Send(replica, "broadcast", anyHeld())
            seam.broadcast(payload)
        }

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            sends += Send(replica, "sendTo", anyHeld())
            seam.sendTo(peer, payload)
        }
    }

    /** Collects each of [quilter]'s four views on [scope], recording every value after the first. */
    fun watch(name: String, quilter: Quilter<Rga<String>>, scope: CoroutineScope) {
        watched += quilter
        collect(scope, name, Published.STATE, quilter.state)
        collect(scope, name, Published.DELIVERED, quilter.deliveredLocal)
        collect(scope, name, Published.CUT, quilter.cutFrontier)
        collect(scope, name, Published.UNIVERSAL_ACK, quilter.universalAckFlow)
    }

    private fun collect(scope: CoroutineScope, name: String, view: Published, flow: Flow<*>) {
        scope.launch { flow.drop(1).collect { sightings += Sighting(name, view, phase, anyHeld()) } }
    }

    companion object {
        val MESSAGES = QuiltMessage.serializer(Rga.wireSerializer(serializer<String>()))

        /** One insert at HEAD by [quilter]'s replica, as a patch. */
        fun insert(quilter: Quilter<Rga<String>>, base: Rga<String>, value: String): Patch<Rga<String>> {
            val (_, op) = base.insertAfter(quilter.replica, RgaId.HEAD, value)
            return Patch(Rga.empty<String>().apply(op))
        }
    }
}
