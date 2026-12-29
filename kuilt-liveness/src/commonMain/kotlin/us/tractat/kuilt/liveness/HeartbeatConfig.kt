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
     * Two limits go with that. The times below are for the default settings. The 10 s is [us.tractat.kuilt.core.fabric.MeshLimits.stallBound],
     * and an app that gives its mesh another one moves the times of a peer that is gone by as much.
     *
     * - **A peer whose app has hung.** What it had queued goes on arriving, and so does what other channels of the same link send. That
     *   counts for at most 10 minutes and 32 MiB after its last whole frame. After the first 2 minutes it has to come at 3 KiB/s on
     *   average too. The peer is unresponsive 15 s after the last bytes that count, and lost 60 s later. So it is lost at most about
     *   11.5 minutes after its last whole frame, and after about 3.5 minutes if only heartbeats of another room still come. If this end
     *   has much to send at the time, the wait of one ping on this device comes on top. In a session of two, so may the wait for what was
     *   queued behind that ping: 4 MiB at most, or one frame that is larger.
     *   A healthy peer needs more than 10 minutes for one frame of 16 MiB on a link slower than 27 KiB/s, and is then lost as well.
     * - **A peer that is gone without a word while this end has much to send it.** Its silence does not count while a ping still waits on
     *   this device. But a link that can tell lets the peer go once it has taken nothing for 10 s, so it is lost at most 70 s after
     *   it took the last of what was sent. If the device's own network is out as well, it is 90 s. Another link to the same peer may be
     *   stuck without letting it go. Then it is 90 s too, or 110 s with the network out.
     *
     * **Only one ping that waits is an excuse, and for an hour at most.** Once it is out the peer has something to answer. Until a sign of
     * life comes, the next ping that waits excuses nothing, or a peer that has died would be kept for as long as this end goes on sending.
     *
     * **A healthy peer can be called unresponsive for 5 to 30 s** while this end sends a frame that takes long, or one after another. The
     * answer to its ping comes too late then. It is common at 20 KiB/s and less, and gets less with a faster link. Nobody is lost by it.
     *
     * None of this helps a peer that is unresponsive already: from then on only [reconnectWindow] counts, also while a large frame
     * that this end has begun to send keeps its pings back.
     *
     * Default: 15 seconds.
     */
    val timeout: Duration = 15.seconds,
    /**
     * How long after first becoming unresponsive before the peer is considered lost.
     *
     * In a room it is how long the host holds the seat of a joiner whose link has died, and how long that joiner tries to come back.
     *
     * **On a slow link the joiner tries for longer, and the host does not hold for longer.** The joiner's time starts again while bytes come
     * from the host at 3 KiB/s or more, and stands still while the joiner's own Hello has yet to leave the device. It ends after 10 minutes, or
     * after this window if that is longer. Once the host has refused, it runs on. The host counts from when it noticed the loss until it reads the joiner's Hello. So what the app
     * sends on a new link before its room is back delays the Hello. If that takes longer than this window, the joiner comes back
     * as a new member. Send what is large only once the room is back.
     *
     * With zero or less a joiner doesn't try to come back.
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
     * It starts again while bytes come from the host at 3 KiB/s or more, since the answer can be behind a large frame. It stands still while
     * the Hello has yet to leave the device. Both end once the host has refused, as in [reconnectWindow].
     *
     * Default: 15 seconds.
     */
    val resumeTimeout: Duration = timeout,
)
