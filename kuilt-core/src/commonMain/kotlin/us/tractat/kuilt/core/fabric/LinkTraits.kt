package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.internal.ProjectedStateFlow
import kotlin.time.Duration

/**
 * What one link can do, said once by whoever made it, as [Connection.traits].
 *
 * Every field but [native] is about this end alone, and is something no layer above the link can add: nothing makes a plain
 * socket encrypted. Each "no" and each "cannot tell" carries its reason, in words for a person who asks why. A
 * "yes" carries the thing it promises, so the two cannot disagree.
 *
 * **Fixed for the life of the link.** A seam reads [sends] just before it sends, and must not be overtaken by a
 * limit that tightened in between. A transport that agrees a limit with the far end says [FrameLimit.Unknown], or
 * makes the [Connection] once the limit is settled.
 *
 * A decorator passes these on. One that adds bytes to a frame, or changes what a field says, uses [copy].
 *
 * @property sends the largest frame [Connection.send] takes. With [Paced] on, a transport's own limit makes the pieces
 *   smaller and not the frames, so a transport with small messages still carries large frames. Without it, this is what
 *   [us.tractat.kuilt.core.Seam.maxPayloadBytes] says, and the layers above take the room for their headers out of it.
 * @property receives the largest frame this end agrees to take in. It is not [sends]: a host can bound what it reads,
 *   as Ktor's `maxFrameSize` does. A larger frame ends the link. Only a link with [Paced] on tells the far end.
 * @property encrypted whether somebody between the two ends is kept from reading and from changing what is sent.
 * @property flush whether this end can tell that a close will not throw away what was sent before it.
 * @property path whether this end is told when the way to the far end is out, and when it is back.
 * @property native the features this transport has by itself, whatever program is at the far end. kuilt's shared layer
 *   supplies the others when both ends run it, so a transport that has none says `emptySet()`.
 */
public class LinkTraits(
    public val sends: FrameLimit,
    public val receives: FrameLimit,
    public val encrypted: Claim,
    public val flush: Flush,
    public val path: Path,
    public val native: Set<LinkFeature>,
) {
    /** These traits with the named ones changed. */
    public fun copy(
        sends: FrameLimit = this.sends,
        receives: FrameLimit = this.receives,
        encrypted: Claim = this.encrypted,
        flush: Flush = this.flush,
        path: Path = this.path,
        native: Set<LinkFeature> = this.native,
    ): LinkTraits = LinkTraits(sends, receives, encrypted, flush, path, native)

    override fun toString(): String =
        "LinkTraits(sends=$sends, receives=$receives, encrypted=$encrypted, flush=$flush, path=$path, native=$native)"
}

/** The largest frame a link carries one way, where somebody knows it. */
public sealed interface FrameLimit {
    /** [bytes] and no more. */
    public data class AtMost(public val bytes: Int) : FrameLimit {
        init {
            require(bytes >= 0) { "a frame limit must not be negative, was $bytes" }
        }
    }

    /** Nobody here can name a limit, because of [why]. It never means that there is none. */
    public data class Unknown(public val why: String) : FrameLimit {
        init {
            requireReason(why)
        }
    }

    /** The limit, or `null` when it is [Unknown]. */
    public val bytesOrNull: Int? get() = (this as? AtMost)?.bytes
}

/** A plain yes, or a no with its reason. "Cannot tell" is a [No]. */
public sealed interface Claim {
    public data object Yes : Claim

    public data class No(public val why: String) : Claim {
        init {
            requireReason(why)
        }
    }
}

/** Whether a link can answer a [flush]. */
public sealed interface Flush {
    /** This as a plain yes or no. */
    public val claim: Claim get() = if (this is No) Claim.No(why) else Claim.Yes

    /**
     * It can, and [wait] is how: up to the given time, wait until a [Connection.close] goes out behind every frame
     * whose [Connection.send] returned before this call, so the close cannot be what throws one away on this device.
     *
     * - If a send returns only once its frame is handed over (a `flush` of the sink, an awaited completion), answer
     *   [FlushOutcome.Drained], or [FlushOutcome.Failed] once the link has closed.
     * - If a send returns with its frame still queued in the transport, ask the transport to wait, under
     *   [us.tractat.kuilt.core.flushWithin].
     *
     * **It may run while another coroutine is inside [Connection.send]**, because the seam's writer moves on to the
     * next frame once it passes the barrier. Do not touch a sink or stream here that is not thread-safe.
     *
     * A pending wait must end when the link closes, since [Connection.close] is how a caller gets out of a stall.
     * The only `CancellationException` allowed out is the caller's own: see [us.tractat.kuilt.core.Seam.close].
     * [us.tractat.kuilt.core.flushWithin] handles that and the time limit.
     */
    public class Confirms(internal val wait: suspend (Duration) -> FlushOutcome) : Flush {
        override fun toString(): String = "Confirms"
    }

    /**
     * The transport cannot, because of [why]. So a returning send may mean written, or queued in a library that a close then
     * empties. With [Paced] on the link can all the same, since the far end reports what it has read, and then its own traits say
     * [Confirms]. Say this too when the transport can drop a queued frame without a word, as an OkHttp WebSocket
     * session does, however orderly its close looks.
     */
    public data class No(public val why: String) : Flush {
        init {
            requireReason(why)
        }
    }
}

/** Whether a link is told about the network path under it. */
public sealed interface Path {
    /** This as a plain yes or no. */
    public val claim: Claim get() = if (this is No) Claim.No(why) else Claim.Yes

    /**
     * It is. A seam over the link says [availability] as its own, so a reading that has not come yet is
     * [FabricAvailability.Unknown] and never a guess. While the path is out, and the link may yet come back, it is
     * [FabricAvailability.Unavailable] with the reason. A link with [Paced] on does not blame the far end for that
     * time, and ends if one outage lasts 30 s, or what [MeshLimits.pathBound] says. A path that is gone for good is for [LossSignalled] to say.
     */
    public class Watched(public val availability: StateFlow<FabricAvailability>) : Path {
        override fun toString(): String = "Watched(availability=${availability.value})"

        public companion object {
            /** Watch [signal], the platform's own word for the path, and [read] each value of it. It owns no coroutine. */
            public fun <T> over(signal: StateFlow<T>, read: (T) -> FabricAvailability): Watched =
                Watched(ProjectedStateFlow(signal, read))
        }
    }

    /** It is not, because of [why]. */
    public data class No(public val why: String) : Path {
        init {
            requireReason(why)
        }
    }
}

internal fun requireReason(why: String) = require(why.isNotBlank()) { "a no needs its reason" }
