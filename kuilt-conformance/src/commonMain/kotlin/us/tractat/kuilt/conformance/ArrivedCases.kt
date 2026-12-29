package us.tractat.kuilt.conformance

import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/** Enough of them that a link that reports what was read has to do so several times. */
private const val FRAMES = 40
private const val FRAME_BYTES = 16 * 1024

/**
 * [us.tractat.kuilt.core.Seam.arrivedFrom] counts what the peer's app sent, and nothing that only its link says. It does not go down. One that cannot tell says
 * so with `null`, before and after.
 *
 * It does not see whether the bytes of an unfinished frame count, since it cannot stop a fabric in the middle of one.
 *
 * @param mustTell where kuilt itself paces the link at both ends, the seam can tell.
 */
internal suspend fun whatArrivesIsCounted(ways: List<OneWay>, mustTell: Boolean, limit: Duration): Unit = coroutineScope {
    val readers = ways.map { way -> way to MutableStateFlow(0L) }
    readers.forEach { (way, read) ->
        launch { way.to.incoming.drop(way.skip).collect { frame -> read.update { it + frame.payloadSize } } }
    }
    val runs = readers.map { (way, read) -> countedRun(way, read, limit) }
    coroutineContext.cancelChildren()
    assertAll(*runs.map { run -> { run.assertCounted(mustTell) } }.toTypedArray())
}

private class CountedRun(val way: OneWay, val sent: Long, val read: Long, val before: Long?, val after: Long?, val back: List<Long?>) {
    private val from = way.from.selfId
    private val to = way.to.selfId

    fun assertCounted(mustTell: Boolean) {
        assertEquals(sent, read, "rig: $to read every byte that $from sent")
        assertAll(
            { assertNull(way.to.arrivedFrom(to), "$to is no peer of itself") },
            { assertNull(way.to.arrivedFrom(PeerId("nobody-by-this-name")), "nobody by that name is here") },
            { if (mustTell) assertNotNull(after, "$to is on a paced link, so it can tell what comes from $from") },
            { assertEquals(before == null, after == null, "$to can tell or it cannot; it said $before, then $after") },
            {
                if (before != null && after != null) {
                    assertTrue(after - before >= sent, "$to read $sent bytes from $from and counted ${after - before}")
                }
            },
            { assertEquals(back.first(), back.last(), "$to sent $from nothing, so all that came was what the link itself says") },
        )
    }
}

private suspend fun countedRun(way: OneWay, read: MutableStateFlow<Long>, limit: Duration): CountedRun {
    // The first one shows that both ends are through with whatever they say when they meet.
    val met = way.send(frames = 1)
    withTimeoutOrNull(limit) { read.first { it >= met } }
    val before = way.to.arrivedFrom(way.from.selfId)
    val back = way.from.arrivedFrom(way.to.selfId)
    val sent = way.send(FRAMES)
    withTimeoutOrNull(limit) { read.first { it >= met + sent } }
    val after = way.to.arrivedFrom(way.from.selfId)
    return CountedRun(way, sent, read.value - met, before, after, listOf(back, way.from.arrivedFrom(way.to.selfId)))
}

/** How many bytes it sent. */
private suspend fun OneWay.send(frames: Int): Long {
    val size = minOf(FRAME_BYTES, from.maxPayloadBytes ?: FRAME_BYTES)
    repeat(frames) { from.sendTo(to.selfId, ByteArray(size)) }
    return size.toLong() * frames
}
