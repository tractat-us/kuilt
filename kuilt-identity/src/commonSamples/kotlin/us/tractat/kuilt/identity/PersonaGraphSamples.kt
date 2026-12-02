package us.tractat.kuilt.identity

/** @suppress — sample only */
internal suspend fun samplePersonaGraph(inception: Inception, received: List<ByteArray>, myDevices: Set<DidKey>): Pair<Map<DidKey, DeviceRank>, List<String>> {
    // A persona's graph starts from its inception, whose first key is its first device.
    val graph = checkNotNull(PersonaGraph.of(inception, KeyScheme.P256))
    check(graph.validKeys == mapOf(inception.firstKey to DeviceRank.Trusted))

    // Statements arrive as bytes, from another device or a room, in any order.
    val merge = graph.merge(received.mapNotNull { PersonaStatement.decode(it) }, KeyScheme.P256)

    // News for the person: a device none of theirs added, or a key that signed two things at once.
    val news = merge.endorsementsNotBy(myDevices).map { "a new device was added: ${it.key.value}" } +
        merge.newForks.map { "something odd happened on ${it.key.value}" }

    // Which of my devices still count?
    return merge.graph.validKeys to news
}
