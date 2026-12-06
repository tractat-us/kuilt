package us.tractat.kuilt.identity

/**
 * Evidence that one of a persona's keys signed two different statements at one place in its count:
 * [first] and [second] carry [key]'s same dot with two different layouts.
 *
 * That is the only fork a graph reports. A broken chain, a statement whose `prev` does not name its
 * key's statement one place earlier, never reaches one: a device-signed statement's context must
 * name its own `prev` at `seq - 1` or it does not decode, and a graph judges it only once the
 * statement its context names is here at that dot. So its `prev` is always intact.
 *
 * An honest device never forks, but an accident can: two processes on one key, a restore from
 * backup, a crash between signing and storing. So can a thief who copied the key. A fork is
 * reported, never judged (spec Decided 28): it removes no key, and each side stands or falls in its
 * own context like any other statement. An app tells the person "*something odd happened on this
 * device*" in its own words.
 *
 * Two forks are equal when they name the same key and the same two statements by hash.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaGraph
 */
public class PersonaFork internal constructor(
    /** The key that signed both. */
    public val key: DidKey,
    /** One of the two statements at the dot: the one with the smaller hash. */
    public val first: PersonaScopedStatement,
    /** The other statement at the same dot, with the larger hash. */
    public val second: PersonaScopedStatement,
) {
    override fun equals(other: Any?): Boolean =
        other is PersonaFork && key == other.key && first.hash == other.first.hash && second.hash == other.second.hash

    override fun hashCode(): Int = (key.hashCode() * 31 + first.hash.hashCode()) * 31 + second.hash.hashCode()

    override fun toString(): String = "PersonaFork(${key.value}, first=${first.hash}, second=${second.hash})"
}
