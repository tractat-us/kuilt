package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Seam
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

/**
 * What a mesh harness says about a member that stops reading, such as a phone whose app was suspended:
 * its link stays open and takes nothing.
 *
 * The rule is that such a member holds up a broadcast to the others for a bounded time at most, and is
 * then let go, so it leaves [Seam.peers]. [MeshConformanceSuite.aMemberThatStopsReading] runs it, and
 * takes no arm on trust: a fabric declared to fall short has to fall short in just the way it says.
 */
public sealed interface StalledMember {

    /** The fabric meets the rule. */
    public class IsLetGo(public val rig: StallRig) : StalledMember

    /**
     * The fabric does not meet the rule yet. The day it does better than this, the property reds until
     * the harness says so.
     *
     * @property holdsUpTheOthers the other members stop getting frames too.
     * @property staysInPeers the sender goes on listing the member.
     * @property reason why, and where it is tracked.
     */
    public class FallsShort(
        public val rig: StallRig,
        public val holdsUpTheOthers: Boolean,
        public val staysInPeers: Boolean,
        public val reason: String,
    ) : StalledMember {
        init {
            require(holdsUpTheOthers || staysInPeers) { "a fabric that does neither meets the rule: declare IsLetGo" }
            require(reason.isNotBlank()) { "say why the fabric falls short" }
        }
    }

    /**
     * This harness cannot make a member stop reading, so nothing is checked.
     *
     * @property reason why not, for the next reader.
     */
    public class CannotStage(public val reason: String) : StalledMember {
        init {
            require(reason.isNotBlank()) { "say why no member can be made to stop reading" }
        }
    }
}

/**
 * How a harness stops one member of its mesh reading.
 *
 * The suite never collects that member's [Seam.incoming], and on most fabrics that is enough: its
 * buffers fill, and it takes nothing more. [stop] is for a harness that needs to do more.
 *
 * @property patience how long nothing may move before the suite takes it that nothing will. Longer than
 *   the fabric's own limit on a stall.
 * @property context where the suite broadcasts and waits out [patience]. The default is the test's own
 *   virtual time. Real sockets need a real dispatcher, and so does a send that blocks its thread.
 * @property sendsHeld how many sends to the member are waiting for it now. Needed only by a fabric that
 *   neither lets the member go nor holds up the sender, where nothing else shows that it stopped.
 * @property memberTakes how many frames the member's own end still takes in once it has stopped: what waits for its app. It is the
 *   256 of an inbox that nobody collects, and 0 if [stop] cuts the member off from the wire.
 * @property stop makes the second seam stop reading what the first one sends.
 * @property release lets go of whatever is still stuck, so that the test can end.
 */
public class StallRig(
    public val patience: Duration,
    public val context: CoroutineContext = EmptyCoroutineContext,
    public val sendsHeld: () -> Int = { 0 },
    public val memberTakes: Int = DeliveryPolicy.DEFAULT_CAPACITY,
    public val stop: suspend (sender: Seam, member: Seam) -> Unit = { _, _ -> },
    public val release: suspend () -> Unit = {},
)
