@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class, ExperimentalStdlibApi::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.partition.RoomId

/**
 * Every frame one host and one joiner put on the wire through an admission, as `"<role> <hex>"`
 * lines in send order: what [ActAsDeviceWireTest] compares with the frames `main` sent before
 * `ActAs` existed.
 *
 * [build] makes the host's and the joiner's factories over the loom it is given, as the code under
 * test spells them. Everything else is fixed, so the only bytes that differ between two runs are the
 * ones drawn from the platform's random source: the nonces, and the signatures over them.
 */
internal suspend fun TestScope.deviceRoundTripFrames(
    build: (loom: Loom, scope: TestScope) -> Pair<HostRoomFactory, RoomFactory>,
): List<String> {
    val frames = mutableListOf<String>()
    val loom = RecordingLoom(InMemoryLoom(), frames)
    val (hosting, joining) = build(loom, this)
    val host = hosting.host(
        Pattern("wire"),
        memberName = "Alice",
        roomId = RoomId("room-wire"),
        admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()),
    )
    val joiner = joining.join(InMemoryTag("wire"), memberName = "Bob")
    host.roster.first { it.size == 1 }
    joiner.roster.first { it.size == 1 }
    runCurrent()
    val captured = frames.toList()
    joiner.leave()
    host.leave()
    return captured
}

/**
 * Masks every hex digit pair that differs across [runs] as `..`: what is left is what every run sent
 * byte for byte. All runs must send the same number of frames of the same lengths.
 */
internal fun maskRandomBytes(runs: List<List<String>>): List<String> {
    val first = runs.first()
    require(runs.all { it.size == first.size }) { "runs sent ${runs.map { it.size }} frames" }
    return first.indices.map { i ->
        val lines = runs.map { it[i] }
        require(lines.all { it.length == lines.first().length }) { "frame $i differs in length across runs" }
        val chars = lines.first().toCharArray()
        val head = lines.first().indexOf(' ') + 1
        var at = head
        while (at < chars.size) {
            if (lines.any { it.substring(at, at + 2) != lines.first().substring(at, at + 2) }) {
                chars[at] = '.'
                chars[at + 1] = '.'
            }
            at += 2
        }
        chars.concatToString()
    }
}

/** A [Loom] whose seams record every payload they send into [frames], labelled by rendezvous. */
private class RecordingLoom(private val inner: Loom, private val frames: MutableList<String>) : Loom {
    override fun capability(): TransportCapability = inner.capability()

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val role = if (rendezvous is Rendezvous.New) "host" else "joiner"
        return RecordingSeam(inner.weave(rendezvous), role, frames)
    }
}

private class RecordingSeam(
    private val inner: Seam,
    private val role: String,
    private val frames: MutableList<String>,
) : Seam by inner {
    override suspend fun broadcast(payload: ByteArray) {
        frames += "$role ${payload.toHexString()}"
        inner.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        frames += "$role>${peer.value} ${payload.toHexString()}"
        inner.sendTo(peer, payload)
    }
}
