package us.tractat.kuilt.store

import kotlin.jvm.JvmInline

/**
 * A typed key for [DurableStore] entries.
 *
 * Wraps a raw string name so that callers cannot accidentally mix up keys
 * by passing a bare `String` literal in the wrong order.
 *
 * Any well-formed text is a name. Text holding half of a surrogate pair, such as an emoji cut in two
 * by a string slice, is refused here rather than by whichever store first has to write it down. A name
 * built from outside input can therefore throw where the key is made.
 *
 * @throws IllegalArgumentException if [name] is not well-formed text.
 */
@JvmInline
public value class StoreKey(public val name: String) {
    init {
        // The filename encoder's own check, called rather than restated, so the two cannot disagree.
        name.toUtf8OrThrow()
    }
}
