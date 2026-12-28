package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import kotlin.coroutines.CoroutineContext

/**
 * [greeted] with every feature switched off: each end sends a [Hello] that offers nothing, and after it the link carries
 * the app's frames and no more. A new fabric wants [greeted], which works with such a far end just as well.
 *
 * Use this where an end must not offer a feature, such as a test of what an older peer does. Nothing here keeps a slow
 * reader apart from one that has stopped, and the seam's `capability` names no role.
 *
 * It throws what [greeted] throws, and like it **cuts [conn] on every way out that returns no seam**. A link that the
 * transport breaks before the far end has said its Hello, with a read cut inside a frame or a send that fails, is a
 * [LinkNotOpenedException] whose cause is what the transport threw. The far end has [LinkSettings.greetingBound]'s
 * default of 10 s to say its Hello.
 *
 * [conn] may be cold and allow one collection, as `framed()` gives it. Its `incoming` is collected once.
 *
 * @param dispatcher Runs the link's and the seam's loops, as on [greeted].
 * @param policy Bounds the seam's inbox. Up to [DeliveryPolicy.DEFAULT_CAPACITY] more frames wait in front of it.
 */
@OptIn(CoreInternalApi::class)
public suspend fun handshaking(
    conn: Connection,
    selfId: PeerId,
    dispatcher: CoroutineContext,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
): Seam = greeted(conn, selfId, dispatcher, roles = emptySet(), policy, LinkSettings().without(Paced))
