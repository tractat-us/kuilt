package us.tractat.kuilt.examples.roompeer

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.HelloFormatException
import us.tractat.kuilt.core.fabric.LinkNotOpenedException
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.hubMesh
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.minutes

/** An empty mesh of [selfId], which links are added to. It waits long for a slow member: a slow machine decides no test. */
internal suspend fun meshOf(selfId: PeerId, dispatcher: CoroutineContext): Mesh =
    hubMesh(selfId, emptyList(), dispatcher, limits = MeshLimits(stallBound = 10.minutes))

/** Adds [link], and says what stopped it if it did not open. */
internal suspend fun Mesh.tryLink(link: Connection): Exception? = try {
    addLink(link)
    null
} catch (unread: HelloFormatException) {
    unread
} catch (unopened: LinkNotOpenedException) {
    unopened
}
