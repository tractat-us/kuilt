package us.tractat.kuilt.core.composite

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.FakeSeam

/** The hellos that a composite has given this ply for [transportId]. */
internal fun FakeSeam.hellosTo(transportId: PeerId): List<PlyFrame.Hello> =
    directed.filter { it.first == transportId }.map { PlyFrame.decode(it.second) }.filterIsInstance<PlyFrame.Hello>()

/**
 * The composite on this ply hears a hello from [transportId], whose composite is [id]. It says back the name that the
 * composite gave the link, if it has given one, so the link comes into use.
 */
internal suspend fun FakeSeam.greet(
    transportId: PeerId,
    id: PeerId,
    run: Long = 1,
    name: Long = 1,
    echo: Long = hellosTo(transportId).lastOrNull()?.name ?: PlyFrame.NO_NAME,
) = deliver(transportId, PlyFrame.encode(PlyFrame.Hello(id, run, name, echo)))

/** The run of the composite on this ply, as it said it to [transportId]. */
internal fun FakeSeam.runToldTo(transportId: PeerId): Long = hellosTo(transportId).last().run

/** [transportId] sends the composite on this ply the frame called [number]. */
internal suspend fun FakeSeam.bring(transportId: PeerId, number: Long, payload: ByteArray) =
    deliver(transportId, PlyFrame.encode(PlyFrame.Data(number, runToldTo(transportId), payload)))

/** A ply on which each of [ends], a composite's id by its transport id, answers our hello before the ply returns. */
internal class AnsweringSeam(val delegate: FakeSeam, private val ends: Map<PeerId, PeerId>) : Seam by delegate {
    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        delegate.sendTo(peer, payload)
        val hello = PlyFrame.decode(payload) as? PlyFrame.Hello ?: return
        ends[peer]?.let { delegate.greet(peer, it, echo = hello.name) }
    }
}
