package us.tractat.kuilt.crdt

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * Identity of one replica (peer) in a CRDT. Used to namespace [Dot]s so every
 * operation gets a globally-unique name with no coordination and no clock.
 *
 * **Two replicas must never mint under one id at once.** A causal CRDT names each
 * new event `(id, n + 1)`, where `n` is the highest seq the object being mutated
 * already holds for this id (for a [DotContext], its gap-free high-water; see
 * [DotContext.nextDot]). Nothing outside the object records how far an id has
 * counted. So an id may be used again, after a restart or in a later session,
 * if and only if both of these hold:
 *
 * 1. At most one live holder mints under the id at a time.
 * 2. The new holder starts from a state that already contains every event ever
 *    minted under the id, in every object it will mint from, and mints nothing
 *    before that state has landed.
 *
 * Break either and two different events get the same name. The merge takes them
 * for one event, so its result depends on the order merges happen in: peers
 * diverge silently and permanently, with no runtime error.
 *
 * There are two safe ways:
 *
 * - **A new unique id (a UUID) for each holder**, so at each start of an app. This is
 *   the default to choose. A type that never forgets a writer keeps about 40 bytes
 *   for each start.
 * - **The same id, if each write is stored before it is sent.** Then what is stored
 *   holds all that others can have seen.
 *
 * Storing the state *after* each `Quilter.mutate` is not enough. That call sends the
 * write first. If the app is killed in between, others have a write that the stored
 * state lacks. After the restart the next write gets the same name, and *both* can
 * be lost on every device.
 *
 * Never derive an id from a counter that can wrap or restart. A `Quilter`'s replica id (in
 * `kuilt-quilter`) also names its stream of deltas, and is best not reused even
 * then: its `replica` parameter says what reuse costs, and by default it takes a new
 * one (`freshReplicaId`).
 *
 * Implements [Comparable] so that serializers can emit entries in a canonical,
 * delivery-order-independent order (lexicographic on [value]).
 */
@Serializable
@JvmInline
public value class ReplicaId(public val value: String) : Comparable<ReplicaId> {
    override fun compareTo(other: ReplicaId): Int = value.compareTo(other.value)

    public companion object {
        /** The bottom sentinel — sorts before every real id; used as list-HEAD / empty-register origin. */
        public val Bottom: ReplicaId = ReplicaId("")
    }
}
