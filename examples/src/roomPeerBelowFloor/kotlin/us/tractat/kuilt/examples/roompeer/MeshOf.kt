package us.tractat.kuilt.examples.roompeer

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.HelloFormatException
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.hubMesh
import kotlin.coroutines.CoroutineContext

/** An empty mesh of [selfId], which links are added to. A mesh of this version cannot link to a current one. */
internal suspend fun meshOf(selfId: PeerId, dispatcher: CoroutineContext): Mesh = hubMesh(selfId, emptyList(), dispatcher)

/** Adds [link], and says what stopped it if it did not open. */
internal suspend fun Mesh.tryLink(link: Connection): Exception? = try {
    addLink(link)
    null
} catch (unread: HelloFormatException) {
    unread
}
