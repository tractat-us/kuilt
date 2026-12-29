package us.tractat.kuilt.liveness

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Configuration for [HeartbeatPartitionDetector].
 *
 * Defaults: 5 s ping interval, 15 s timeout, 60 s reconnect window, 15 s resume timeout.
 * Override via [RoomConfig] when the application needs different timing — for example, a
 * longer [reconnectWindow] for a long idle period.
 */
public data class HeartbeatConfig(
    /**
     * How often the detector sends a ping frame to the peer.
     *
     * Default: 5 seconds.
     */
    val interval: Duration = 5.seconds,
    /**
     * How long nothing may arrive from the peer before it is considered unresponsive.
     *
     * A frame of any kind counts. So do the bytes of one that is still on its way, over a seam that can tell
     * ([us.tractat.kuilt.core.Seam.arrivedFrom]), so that a large frame on a slow link does not cost a healthy peer its place (#3620).
     * Two limits go with that. The times below are for the default settings.
     *
     * - **A peer whose app has hung.** What it had queued goes on arriving, and up to 32 MiB of it count after its last whole frame. So it
     *   is unresponsive 15 s after those, and lost 60 s later. 32 MiB take 2.7 minutes at 200 KiB/s.
     * - **A peer that is gone without a word while this end has much to send it.** Its silence does not count while a ping still waits on
     *   this device. But a link that can tell lets the peer go once it has taken nothing for 10 s. So it is lost at most 70 s after
     *   it took the last of what was sent. If the device's own network is out as well, it is 90 s. Where a seam has several links and one of them
     *   is stuck without letting anybody go, a ping can wait for 5 minutes, and the peer is lost after 6 minutes and 15 s.
     *
     * Default: 15 seconds.
     */
    val timeout: Duration = 15.seconds,
    /**
     * How long after first becoming unresponsive before the peer is considered lost.
     *
     * Default: 60 seconds.
     */
    val reconnectWindow: Duration = 60.seconds,
    /**
     * Deadline for one attempt of a joiner's reconnect: a Hello awaiting the host's `Welcome` or
     * `Reject`. When it elapses with no verdict the attempt ends as timed out and the reconnect
     * tries again, instead of parking. An attempt whose seam tears first ends at once, without
     * waiting this out: no reply can come back over it.
     *
     * Defaults to [timeout] (15 s): an attempt is a single exchange with the host, so the same
     * single-RPC deadline that governs heartbeat responsiveness fits it — and it is deliberately
     * far shorter than [reconnectWindow] (60 s), which budgets the whole *multi-attempt* reconnect
     * episode, not one reply. Without this bound an attempt against a host that never replies
     * (host gone, link black-holed, reply lost) would spend the whole window.
     *
     * Default: 15 seconds.
     */
    val resumeTimeout: Duration = timeout,
)
