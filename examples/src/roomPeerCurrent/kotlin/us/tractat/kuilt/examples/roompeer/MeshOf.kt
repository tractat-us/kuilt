package us.tractat.kuilt.examples.roompeer

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.hubMesh
import kotlin.coroutines.CoroutineContext

/** An empty mesh of [selfId], which links are added to. */
internal suspend fun meshOf(selfId: PeerId, dispatcher: CoroutineContext): Mesh = hubMesh(LinkMemory(selfId), emptyList(), dispatcher)
