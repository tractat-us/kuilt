package us.tractat.kuilt.crdt

// Positions as lists of hops, which is how the tests think of them.

internal fun Position(hops: List<Hop>, age: Long): Position =
    Position(checkNotNull(hops.fold(null as Way?) { way, hop -> Way(way, hop) }), age)

internal val Position.hops: List<Hop> get() = way.fromTheTop().map { it.last }
