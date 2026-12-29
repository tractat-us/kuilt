package us.tractat.kuilt.crdt

import us.tractat.kuilt.crdt.CausalMap.Change
import us.tractat.kuilt.crdt.CausalMap.Slot

/**
 * A shared document, written by path. Some friends keep one with a poll in it. Ann deletes the
 * poll and starts it again, while Bob votes in the old one. Both votes are there afterwards.
 *
 * **One history for the whole document, never reset.** That is what [CausalMap] gives, at every
 * depth. The design is `docs/architecture/json-document.md`, which `JsonCrdt` is to become (#3126).
 *
 * **What somebody wrote is there if it reached you, unless a change by somebody whom it had
 * reached also reached you, and that change replaced or removed it.** So a [set] replaces all that
 * its author saw at the path, and a [remove] takes it away. What another person writes there
 * meanwhile stays, and only that.
 *
 * Every write returns the change alone. It names the places on the way and what was written, and
 * nothing that stands beside them.
 */
internal typealias Document = CausalMap<String, DocumentNode>

/** One step on the way to a place in a [Document]. */
internal sealed interface PathStep {
    data class Key(val name: String) : PathStep
}

/**
 * Put [content] at [path], in place of all that is there. Objects on the way are made if they are
 * missing, and take the place of a plain value.
 *
 * @throws IllegalArgumentException if [path] is empty.
 */
internal fun Document.set(replica: ReplicaId, path: List<PathStep>, content: JsonContent): Patch<Document> =
    change(replica, path) { Change(build(content), retired = store.dots) }

/**
 * Take away what is at [path], and all that is under it. Where nothing is, nothing changes.
 *
 * The object around it stays, also if nothing is left in it. There is one exception: somebody took
 * that object away without having seen this field, so the field was all that still held it.
 *
 * @throws IllegalArgumentException if [path] is empty.
 */
internal fun Document.remove(replica: ReplicaId, path: List<PathStep>): Patch<Document> =
    change(replica, path) { Change(DocumentNode(), retired = store.dots) }

/**
 * What a reader sees at [path], or `null` if nothing is there.
 *
 * @throws IllegalArgumentException if [path] is empty.
 */
internal fun Document.read(path: List<PathStep>): JsonContent? =
    path.drop(1).fold(this[topKey(path)]) { node, step -> node?.at(step) }?.read()

private fun DocumentNode.at(step: PathStep): DocumentNode? = when (step) {
    is PathStep.Key -> fields.entries[step.name]
}

private fun topKey(path: List<PathStep>): String {
    require(path.isNotEmpty()) { "a path needs at least one step" }
    return when (val first = path.first()) {
        is PathStep.Key -> first.name
    }
}

private fun Document.change(
    replica: ReplicaId,
    path: List<PathStep>,
    edit: Slot<DocumentNode>.() -> Change<DocumentNode>,
): Patch<Document> = apply(replica, topKey(path), DocumentNode()) { slot -> slot.within(path.drop(1), edit) }

/** Runs [edit] at the end of [path], and says on the way back up what the change means for each place it passed. */
private fun Slot<DocumentNode>.within(
    path: List<PathStep>,
    edit: Slot<DocumentNode>.() -> Change<DocumentNode>,
): Change<DocumentNode> {
    val step = path.firstOrNull() ?: return edit()
    val inner = narrow(store.at(step) ?: DocumentNode()).within(path.drop(1), edit)
    // A remove writes nothing, so it says nothing about the places on the way to it.
    if (inner.store.isBottom) return Change(DocumentNode(), inner.retired)
    return when (step) {
        is PathStep.Key -> throughObject(step.name, inner)
    }
}

/** [inner] is a write to the field [name] here. So this place is an object from now on, and no plain value. */
private fun Slot<DocumentNode>.throughObject(name: String, inner: Change<DocumentNode>): Change<DocumentNode> = Change(
    DocumentNode(objects = DotSet(setOf(mint())), fields = DotMap(mapOf(name to inner.store))),
    retired = inner.retired + store.objects.dots + store.values.dots,
)

private fun Slot<DocumentNode>.build(content: JsonContent): DocumentNode = when (content) {
    is JsonContent.Value -> DocumentNode(values = DotFun(content.candidates.associateBy { mint() }))
    is JsonContent.Object ->
        DocumentNode(objects = DotSet(setOf(mint())), fields = DotMap(content.fields.mapValues { build(it.value) }))
}
