package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey

/** @suppress — sample only */
internal suspend fun sampleDurableRaftStorage() {
    // One store per node. In production this is the platform's crash-safe implementation —
    // FileChannelDurableStore(nodeDirectory), NSFileManagerDurableStore(nodeDirectory), or
    // IndexedDbDurableStore.open(nodeDatabase). A sample uses the in-memory one.
    val store: DurableStore = InMemoryDurableStore()

    val storage = DurableStoreRaftStorage.open(store)

    // Every mutator commits to the medium before it updates its own memory, so a term that has
    // been saved is a term that survives — pass this to `scope.raftNode(cluster, transport, storage)`.
    storage.saveTermAndVotedFor(term = 4L, votedFor = NodeId("node-a"))
    storage.appendEntries(listOf(LogEntry(index = 1L, term = 4L, command = byteArrayOf(7, 8, 9))))

    // A restart: a second handle onto the same store, decoding what the first one wrote.
    val restarted = DurableStoreRaftStorage.open(store)
    check(restarted.term() == 4L)
    check(restarted.votedFor() == NodeId("node-a"))
    check(restarted.entries().single().command.contentEquals(byteArrayOf(7, 8, 9)))
}

/** @suppress — sample only */
internal suspend fun sampleDurableClientIdentity() {
    // The floor lives in your own store, beside the id, with the command it was issued for. They share
    // one record because a store commits one key at a time. A sample uses the in-memory store.
    val store: DurableStore = InMemoryDurableStore()
    val lastIssued = StoreKey("client/last-issued")
    suspend fun readFloor(): Long = store.read(lastIssued)?.decodeToString()?.substringBefore(' ')?.toLong() ?: 0L
    suspend fun readCommand(): String? = store.read(lastIssued)?.decodeToString()?.substringAfter(' ')

    // Boot: read the floor and hand it over — `scope.raftNode(cluster, transport, storage, identity = identity)`.
    val identity = ClientIdentity.Durable(ClientId("checkout-client"), issuedThrough = readFloor())

    // A new command, once the last one has returned. Read the floor afresh each time: `identity` is
    // fixed at boot, so taking it from there would reuse a serial from the second command on.
    // Commit the serial and the bytes FIRST, then `node.propose(command, requestId)`.
    val requestId = readFloor() + 1
    store.write(lastIssued, "$requestId charge-card".encodeToByteArray())

    // After a crash the floor covers that serial, so its entry coming back is not a collision. Its
    // outcome is unknown, so retry this serial with these bytes BEFORE issuing another: a higher serial
    // abandons this one, and a retry after that is acknowledged and then dropped.
    val restarted = ClientIdentity.Durable(identity.clientId, issuedThrough = readFloor())
    check(restarted.issuedThrough == requestId)
    check(readCommand() == "charge-card")
}

/** @suppress — sample only */
internal suspend fun sampleNoPeerRaftTransport(scope: CoroutineScope, raftConfig: RaftConfig) {
    // Fixed, and the same on every boot: the records on disk are written under this id.
    val self = NodeId("server")
    // The platform's crash-safe store in production. A sample uses the in-memory one.
    val store: DurableStore = InMemoryDurableStore()

    suspend fun boot(): RaftNode = scope.raftNode(
        clusterConfig = ClusterConfig.ofVoters(listOf(self)),
        transport = NoPeerRaftTransport(self),
        storage = DurableStoreRaftStorage.open(store),
        raftConfig = raftConfig,
    )

    // A group of one is its own majority, so it leads and commits with nobody to talk to.
    val node = boot()
    node.awaitLeadership()
    val first = node.propose("open the table".encodeToByteArray())
    node.close()

    // A restart: the same id over the same store carries on from the log it left.
    val restarted = boot()
    restarted.awaitLeadership()
    val second = restarted.propose("deal".encodeToByteArray())
    check(second.index > first.index)
    check(restarted.leader.value == self)
}

/** @suppress — sample only */
internal suspend fun sampleAddAVoter(leader: RaftNode, joiner: NodeId) {
    val now = leader.membership.value

    // A learner first. The leader sends it the log, and it counts toward no majority. A joiner that never comes costs nobody anything.
    leader.changeMembershipWithRetry(ClusterConfig(now.voters, now.learners + joiner))

    // Then a voter. This tries for about four seconds, until the joiner has caught up.
    try {
        leader.changeMembershipWithRetry(ClusterConfig(now.voters + joiner, now.learners - joiner))
    } catch (e: VoterNotCaughtUpException) {
        // It is away, or still reading a long log. The group goes on without its vote. Try again later.
    }
}

/** @suppress — sample only */
internal suspend fun sampleNeedsUpdate(node: RaftNode, askForUpdate: () -> Unit) {
    // Beside the loop that applies `committed`, which goes quiet at the first entry this kuilt cannot read.
    node.needsUpdate.first { it }
    askForUpdate()
}

/** @suppress — sample only */
internal suspend fun sampleGroupWaitsForUpdate(node: RaftNode, show: (String?) -> Unit) {
    combine(node.needsUpdate, node.groupWaitsForUpdate) { thisOne, group ->
        when {
            thisOne -> "Update this app to go on."
            group -> "The game waits until the others have updated."
            else -> null
        }
    }.distinctUntilChanged().collect(show)
}
