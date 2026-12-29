package us.tractat.kuilt.crdt.recreate

import us.tractat.kuilt.crdt.JsonCrdt
import us.tractat.kuilt.crdt.ORMap
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Restartable

/**
 * A document that is wrong on purpose, so that the search and the probes have something to find.
 *
 * It is made as `JsonCrdt` once was: what stands at a top-level key has a history of its own, and a remove drops that history
 * too. Whoever writes there again starts to count from one, under names that others have seen before (#3126).
 *
 * [nestedId] names the replica that a value is written under. By default it is the writer. A test passes a new name each time, so
 * that none is ever used twice. Then nothing is lost any more, and what was removed still comes back.
 */
internal class ForgetfulDocument(
    private val nestedId: (ReplicaId, Int) -> ReplicaId = { replica, _ -> replica },
) : DocumentUnderTest<ORMap<String, Forgetful>> {

    override val empty: ORMap<String, Forgetful> = ORMap.empty()

    override fun act(state: ORMap<String, Forgetful>, replica: ReplicaId, edit: Edit): ORMap<String, Forgetful> {
        val key = (edit.path.first() as Go.Key).name
        if (edit is Edit.Remove && edit.path.size == 1) return state.remove(key).delta
        val stamp = when (edit) {
            is Edit.Put -> edit.json
            is Edit.Insert -> edit.json
            is Edit.Remove -> null
        }?.let { stampOf((it as Json.Value).candidates.single()) }
        val nested = if (stamp == null) replica else nestedId(replica, stamp)
        return state.put(replica, key, Forgetful(StoredDocument.act(state[key]?.document ?: StoredDocument.empty, nested, edit))).delta
    }

    override fun join(left: ORMap<String, Forgetful>, right: ORMap<String, Forgetful>): ORMap<String, Forgetful> = left.piece(right)

    override fun view(state: ORMap<String, Forgetful>): Map<String, Json> =
        state.keys.fold(emptyMap()) { seen, key -> seen + StoredDocument.view(checkNotNull(state[key]).document) }

    override fun held(state: ORMap<String, Forgetful>): Map<Int, List<String>> =
        state.keys.fold(emptyMap()) { held, key -> held + StoredDocument.held(checkNotNull(state[key]).document) }
}

/** The value at one key. It promises to be [Restartable] and is not, which is the fault. */
internal data class Forgetful(val document: JsonCrdt) : Restartable<Forgetful> {
    override fun piece(other: Forgetful): Forgetful = Forgetful(document.piece(other.document))
}
