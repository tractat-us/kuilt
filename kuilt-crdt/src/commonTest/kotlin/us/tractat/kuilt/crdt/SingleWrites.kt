package us.tractat.kuilt.crdt

// An edit with one write in it, for the tests that are about something else.

internal fun JsonCrdt.set(replica: ReplicaId, path: JsonPath, content: JsonContent): Patch<JsonCrdt> = edit(replica) { set(path, content) }

internal fun JsonCrdt.insert(replica: ReplicaId, path: JsonPath, after: ElementId?, content: JsonContent): Patch<JsonCrdt> =
    edit(replica) { insert(path, after, content) }

internal fun JsonCrdt.remove(replica: ReplicaId, path: JsonPath): Patch<JsonCrdt> = edit(replica) { remove(path) }

internal fun Document.set(replica: ReplicaId, path: List<PathStep>, content: JsonContent): Patch<Document> =
    DocumentEdit(this, replica).apply { set(path, content) }.change()

internal fun Document.insert(replica: ReplicaId, path: List<PathStep>, after: Position?, content: JsonContent): Patch<Document> =
    DocumentEdit(this, replica).apply { insert(path, after, content) }.change()

internal fun Document.remove(replica: ReplicaId, path: List<PathStep>): Patch<Document> = DocumentEdit(this, replica).apply { remove(path) }.change()
