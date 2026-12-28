package us.tractat.kuilt.core.fabric

import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportRole
import kotlin.coroutines.CoroutineContext

/**
 * A 2-peer [Seam] over a [Connection] that kuilt's shared link layer opens. This is how a fabric gets everything that
 * is not its transport: it brings a raw link, whose [Connection.traits] say what it can do, and gets back a session.
 *
 * Each end says who it is and which features it offers, and then that it has let the other in. What both offer is on.
 * Today that is [Paced]: a slow reader is kept, and one that has stopped is let go, as
 * [us.tractat.kuilt.core.CloseReason.Error]. The seam's whole `capability` is worked out from the link's traits, so the
 * fabric writes no part of it but [roles]. `docs/architecture/link-layer.md` has the design.
 *
 * It returns once the far end has let this end in, and the seam is `Woven`. **Every other way out cuts [conn]**, the
 * caller's own cancellation included, and lists nobody. It throws:
 *
 * - [HelloFormatException] for a far end that said no Hello within [LinkSettings.greetingBound], or a bad one. An older
 *   kuilt that sends its bare id is a [HelloBadMagicException].
 * - [HelloSelfConnectionException] for a far end with this end's own id.
 * - [LinkNotOpenedException] for a link that broke, and for a far end that said a good Hello and then did not let this
 *   end in or broke the rules.
 *
 * To compare: [handshaking] opens a link with TCP's `Hello` alone and no feature, and [identified] with nothing at all.
 *
 * @param dispatcher Runs the link's and the seam's loops. The greeting's time limit runs on the caller's own, so a
 *   test gives the caller's.
 * @param roles What the fabric is for: the same as its loom's `capability()` says.
 * @param policy Bounds the seam's inbox.
 */
public suspend fun greeted(
    conn: Connection,
    selfId: PeerId,
    dispatcher: CoroutineContext,
    roles: Set<TransportRole>,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    settings: LinkSettings = LinkSettings(),
): Seam {
    val link = FormedLink.greet(conn, LinkMemory(selfId), settings, LinkAdmission.AcceptAll, dispatcher)
    return LinkSeam(link, selfId, dispatcher, policy, roles)
}
