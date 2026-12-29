package us.tractat.kuilt.crdt

/**
 * A value that can safely start again from empty: a write made after the restart is still there
 * once an old copy, from before it, has been merged in.
 *
 * [ORMap] asks this of its values. Removing a key drops its value, and the next [ORMap.put] under
 * that key usually starts from empty. A device that had not heard of the removal can then send
 * the old value back, and the two are joined.
 *
 * **Most types here can't take that.** A [GCounter] that counted to 3, was removed, and counted 1
 * again joins its old copy as 3: the 1 looks like something already counted. [ORSet], [MVRegister]
 * and the lists name each write with a number that also starts again, so a new write looks like an
 * old one that was since removed (#3126). To have such a value come and go, name it anew each
 * time, for example with a key that is never used twice.
 *
 * **What is safe, and on what terms:**
 *  - [LWWRegister] and [LWWMap], if each write is stamped above every write its author has seen,
 *    those under removed keys too. That takes three things: one [LWWTimestampSource] for all of the
 *    [ORMap], [LWWTimestampSource.advancePast] with each value you merge, and a
 *    [LWWTimestampSource.next] stored with the map, to pass back when the app starts again. The
 *    stored map alone is not enough, nor is the value's own last timestamp plus one: a removed key
 *    took its timestamps along.
 *  - [GSet], on no terms.
 *
 * **What went with the key can come back**, when somebody writes to the value while it is being
 * removed: the members of a [GSet], and the fields of an [LWWMap]. That goes for a field that was
 * removed inside the [LWWMap] too, since the mark that says so also went with the key.
 *
 * **[JsonNode] carries the marker and is not safe.** Today's [JsonCrdt] needs it to compile, and
 * the exception goes when that type is replaced.
 *
 * The marker promises nothing about a removal, only about the writes of a value. The compiler can't check the
 * promise, so implement this on a type of your own only if a write never depends on what the value
 * held before. `RestartableTest` in this module plays the histories that show it.
 *
 * @param S the self-type, as for [Quilted].
 */
public interface Restartable<S : Restartable<S>> : Quilted<S>
