@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.raft.internal.ForwardOutcome
import us.tractat.kuilt.raft.internal.LeadsAs
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.messageType
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The committed bytes of every Raft frame, with every field set (#2557), written and read with the
 * engine's own [raftCbor].
 *
 * `RaftWireGoldenVectorTest` records the break at #2160 with four of the eleven frames, and pins all
 * the tags. It leaves seven frames' fields unpinned, and `leadershipTransfer`, `isNoOp` and a joint
 * configuration appear in none of its vectors. `DurableStoreRaftStorageGoldenVectorTest` pins the
 * stored records.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a peer on the
 * last release does with the new bytes, and what this build does with that release's. If they can
 * no longer read each other, the wire needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class RaftFrameGoldenVectorTest {

    @Test
    fun everyFrameEncodesToItsCommittedBytes() = assertAll(
        *(full + short).map { (hex, frame) -> { assertEquals(hex, encoded(frame), "${frame.messageType}") } }.toTypedArray(),
    )

    /** Two frames hold a bare `ByteArray`, which has no value equality, so each is compared by its bytes. */
    @Test
    fun everyCommittedFrameDecodesToTheFrameThatWroteIt() = assertAll(
        *(full + short).map { (hex, frame) ->
            {
                val decoded = raftCbor.decodeFromByteArray(RaftMessage.serializer(), hex.hexToByteArray())
                assertEquals(frame.messageType, decoded.messageType)
                assertEquals(hex, encoded(decoded), "${frame.messageType}")
            }
        }.toTypedArray(),
    )

    /**
     * A sender omits a field at its default, and so does an older build that never had it. The
     * reader fills in the default, which is what makes adding one safe (see [raftCbor]).
     */
    @Test
    fun aFieldMissingFromAShortFrameReadsAsItsDefault() {
        val vote = decode(SHORT_REQUEST_VOTE) as RaftMessage.RequestVote
        val append = decode(SHORT_APPEND_ENTRIES) as RaftMessage.AppendEntries
        val answer = decode(SHORT_APPEND_ENTRIES_RESPONSE) as RaftMessage.AppendEntriesResponse
        val install = decode(SHORT_INSTALL_SNAPSHOT) as RaftMessage.InstallSnapshot
        val installed = decode(SHORT_INSTALL_SNAPSHOT_RESPONSE) as RaftMessage.InstallSnapshotResponse
        val preVote = decode(SHORT_PRE_VOTE_RESPONSE) as RaftMessage.PreVoteResponse
        val forward = decode(SHORT_FORWARD) as RaftMessage.Forward
        val forwarded = decode(SHORT_FORWARD_RESPONSE) as RaftMessage.ForwardResponse
        assertAll(
            { assertFalse(vote.leadershipTransfer) },
            { assertEquals(0L, append.round) },
            { assertEquals(listOf(LogEntry(index = 42, term = 7, command = payload)), append.entries) },
            { assertEquals(RaftMessage.AppendEntriesResponse(term = 7, success = true), answer) },
            { assertEquals(null to 0L, install.config to install.round) },
            { assertEquals(0L, installed.echoedRound) },
            { assertEquals(null, preVote.follows) },
            { assertEquals(null, forward.dedupKey) },
            { assertEquals(0 to 0, install.needs to forward.needs) },
            { assertEquals(LeadsAs.Leader to LeadsAs.Leader, append.leadsAs to install.leadsAs) },
            { assertFalse(answer.tooOld) },
            { assertEquals(null, forwarded.knows) },
        )
    }

    /**
     * A build from before 0.8 and this one read nothing of each other. Such a build skips `needs`, and would hand
     * its app an entry that it cannot read (#4572).
     *
     * Each frame here holds no new field, and differs from today's in its tag alone: with today's tag it is read. So the tag is what
     * it is refused by, and in the other direction the old build does not know any of today's.
     */
    @Test
    fun aFrameFromBefore08IsRefusedByItsTagInBothDirections() {
        val today = (full + short).associate { (hex, _) -> hex.hexToByteArray().let { tagOf(it) to it } }.keys
        assertAll(
            { assertEquals(today, before08.map { tagOf(it.hexToByteArray()).uppercase() }.toSet(), "rig: one old frame of each type") },
            { assertEquals(emptySet(), today intersect before08.map { tagOf(it.hexToByteArray()) }.toSet(), "no tag means the same to both") },
            *before08.map { hex ->
                {
                    val old = hex.hexToByteArray()
                    val tag = tagOf(old)
                    assertFailsWith<SerializationException>("$tag is refused") { raftCbor.decodeFromByteArray(RaftMessage.serializer(), old) }
                    val renamed = old.copyOf().also { tag.uppercase().encodeToByteArray().copyInto(it, destinationOffset = 2) }
                    assertEquals(renamed.toHexString(), encoded(decode(renamed.toHexString())), "$tag with today's tag is read")
                }
            }.toTypedArray(),
        )
    }

    /** `[tag, fields]` in CBOR: the array's opening byte, the tag's length, the tag. */
    private fun tagOf(frame: ByteArray): String = frame.copyOfRange(2, 2 + (frame[1].toInt() and 0xFF) - 0x60).decodeToString()

    /** What a later build may have to add about a caretaker. */
    @Test
    fun aHigherNumberIsACaretakersToo() = assertAll(
        *LeadsAs.entries.map { { assertEquals(it, RaftMessage.AppendEntries(7, 41, 6, emptyList(), 40, ct = it.ct).leadsAs) } }.toTypedArray(),
        { assertEquals(LeadsAs.Caretaker, RaftMessage.AppendEntries(7, 41, 6, emptyList(), 40, ct = 3).leadsAs) },
    )

    /** A new frame, outcome or field needs a vector, including a field whose default leaves the bytes alone. */
    @Test
    fun theVectorsWriteEveryFieldOfEveryFrame() = assertAll(
        { assertEquals(RaftMessageType.entries.toSet(), full.map { (_, frame) -> frame.messageType }.toSet()) },
        {
            assertEquals(
                ForwardOutcome.serializer().descriptor.getElementDescriptor(1).elementsCount,
                full.count { (_, frame) -> frame is RaftMessage.ForwardResponse },
                "one vector for each outcome",
            )
        },
        *full.map { (_, frame) ->
            { assertEquals(emptyList(), fieldsLeftOut(RaftMessage.serializer(), frame), "${frame.messageType}") }
        }.toTypedArray(),
    )

    /** What a later build may add to any frame, or to a type inside one, as long as this one can do without it (#4572). */
    @Test
    fun aFieldNobodyKnowsIsSkippedInEveryTypeOfEveryFrame() = assertUnknownFieldsAreSkipped(
        RaftMessage.serializer(),
        (full + short).map { (hex, _) -> hex.hexToByteArray() },
        strict = Cbor { alwaysUseByteString = true },
        reread = { encoded(decode(it.toHexString())).hexToByteArray() },
    )

    /** The dedup marks an application stores in its own snapshot, so they reach other peers and disks. */
    @Test
    fun aClientSessionTableIsItsCommittedBytesBothWays() {
        val table = ClientSessionTable().apply {
            shouldApply(DedupKey(ClientId("client-a"), 300L))
            shouldApply(DedupKey(ClientId("client-b"), 2L))
        }
        val restored = ClientSessionTable.fromBytes(SESSION_TABLE.hexToByteArray())
        assertAll(
            { assertEquals(SESSION_TABLE, table.toBytes().toHexString()) },
            { assertEquals(SESSION_TABLE, restored.toBytes().toHexString()) },
            { assertFalse(restored.shouldApply(DedupKey(ClientId("client-a"), 300L)), "the mark came back") },
            { assertTrue(restored.shouldApply(DedupKey(ClientId("client-a"), 301L))) },
        )
    }

    private fun encoded(frame: RaftMessage): String =
        raftCbor.encodeToByteArray(RaftMessage.serializer(), frame).toHexString()

    private fun decode(hex: String): RaftMessage =
        raftCbor.decodeFromByteArray(RaftMessage.serializer(), hex.hexToByteArray())

    private companion object {
        /** Both sides of the range CBOR writes in one byte, so byte-string framing shows. */
        val payload = byteArrayOf(0x00, 0x17, 0x18, 0x7F, 0x80.toByte(), 0xFF.toByte())
        val dedupKey = DedupKey(ClientId("client-kilo"), requestId = 9_000_000_000L)
        val jointConfig = ConfigPayload(
            old = ClusterConfig(voters = setOf(NodeId("v1"), NodeId("v2")), learners = setOf(NodeId("l1"))),
            new = ClusterConfig(voters = setOf(NodeId("v2"), NodeId("v3")), learners = setOf(NodeId("l2"))),
        )

        /** No real entry is all of these at once. This one is, so that each field is on the wire. */
        val fullEntry = LogEntry(
            index = 42, term = 7, command = payload, isNoOp = true, config = jointConfig, dedupKey = dedupKey, needs = 2,
        )

        /** Every field of every frame away from its default. Only a `Failed` answer has a `knows` in truth. */
        val full: List<Pair<String, RaftMessage>> get() = listOf(
            REQUEST_VOTE to RaftMessage.RequestVote(term = 7, lastLogIndex = 41, lastLogTerm = 6, leadershipTransfer = true),
            REQUEST_VOTE_RESPONSE to RaftMessage.RequestVoteResponse(term = 7, voteGranted = true),
            APPEND_ENTRIES to RaftMessage.AppendEntries(
                term = 7, prevLogIndex = 41, prevLogTerm = 6, entries = listOf(fullEntry), leaderCommit = 40, round = 3, ct = 2,
            ),
            APPEND_ENTRIES_RESPONSE to RaftMessage.AppendEntriesResponse(
                term = 7, success = true, matchIndex = 42, conflictIndex = 30, conflictTerm = 5, echoedRound = 3, tooOld = true,
            ),
            INSTALL_SNAPSHOT to RaftMessage.InstallSnapshot(
                term = 7, lastIncludedIndex = 40, lastIncludedTerm = 6, offset = 96, data = payload, done = true,
                config = jointConfig, round = 3, needs = 2, ct = 2,
            ),
            INSTALL_SNAPSHOT_RESPONSE to RaftMessage.InstallSnapshotResponse(term = 7, nextOffset = 100, echoedRound = 3),
            PRE_VOTE to RaftMessage.PreVote(term = 8, lastLogIndex = 41, lastLogTerm = 6, round = 3),
            PRE_VOTE_RESPONSE to RaftMessage.PreVoteResponse(term = 7, voteGranted = true, proposedTerm = 8, round = 3, follows = NodeId("v3")),
            TIMEOUT_NOW to RaftMessage.TimeoutNow(term = 7),
            FORWARD to RaftMessage.Forward(clientRequestId = 11, command = payload, dedupKey = dedupKey, needs = 2),
            FORWARD_COMMITTED to RaftMessage.ForwardResponse(clientRequestId = 11, outcome = ForwardOutcome.Committed(index = 42, term = 7), knows = 1),
            FORWARD_NOT_LEADER to RaftMessage.ForwardResponse(clientRequestId = 11, outcome = ForwardOutcome.NotLeader, knows = 1),
            FORWARD_FAILED to RaftMessage.ForwardResponse(clientRequestId = 11, outcome = ForwardOutcome.Failed, knows = 1),
            FORWARD_TOO_LARGE to RaftMessage.ForwardResponse(
                clientRequestId = 11, outcome = ForwardOutcome.PayloadTooLarge(payloadBytes = 900, budgetBytes = 800, reservedBytes = 30), knows = 1,
            ),
            FORWARD_ID_CONFLICT to RaftMessage.ForwardResponse(clientRequestId = 11, outcome = ForwardOutcome.RequestIdConflict, knows = 1),
        )

        /** Every frame that has an optional field, without it. */
        val short: List<Pair<String, RaftMessage>> get() = listOf(
            SHORT_REQUEST_VOTE to RaftMessage.RequestVote(term = 7, lastLogIndex = 41, lastLogTerm = 6),
            SHORT_APPEND_ENTRIES to RaftMessage.AppendEntries(
                term = 7, prevLogIndex = 41, prevLogTerm = 6, entries = listOf(LogEntry(index = 42, term = 7, command = payload)), leaderCommit = 40,
            ),
            SHORT_APPEND_ENTRIES_RESPONSE to RaftMessage.AppendEntriesResponse(term = 7, success = true),
            SHORT_INSTALL_SNAPSHOT to RaftMessage.InstallSnapshot(
                term = 7, lastIncludedIndex = 40, lastIncludedTerm = 6, offset = 96, data = payload, done = true,
            ),
            SHORT_INSTALL_SNAPSHOT_RESPONSE to RaftMessage.InstallSnapshotResponse(term = 7, nextOffset = 100),
            SHORT_PRE_VOTE_RESPONSE to RaftMessage.PreVoteResponse(term = 7, voteGranted = true, proposedTerm = 8, round = 3),
            SHORT_FORWARD to RaftMessage.Forward(clientRequestId = 11, command = payload),
            SHORT_FORWARD_RESPONSE to RaftMessage.ForwardResponse(clientRequestId = 11, outcome = ForwardOutcome.NotLeader),
        )

        /** One frame of each type as a build from between #2160 and 0.8 writes it. */
        val before08: List<String> get() = listOf(
            OLD_REQUEST_VOTE, OLD_REQUEST_VOTE_RESPONSE, OLD_APPEND_ENTRIES, OLD_APPEND_ENTRIES_RESPONSE, OLD_INSTALL_SNAPSHOT,
            OLD_INSTALL_SNAPSHOT_RESPONSE, OLD_PRE_VOTE, OLD_PRE_VOTE_RESPONSE, OLD_TIMEOUT_NOW, OLD_FORWARD, OLD_FORWARD_RESPONSE,
        )

        // wire vectors: the frames of a log
        const val REQUEST_VOTE =
            "9f625256bf647465726d076c6c6173744c6f67496e64657818296b6c6173744c6f675465726d06726c65616465727368" +
                "69705472616e73666572f5ffff"
        const val REQUEST_VOTE_RESPONSE = "9f63525652bf647465726d076b766f74654772616e746564f5ffff"
        const val APPEND_ENTRIES =
            "9f624145bf647465726d076c707265764c6f67496e64657818296b707265764c6f675465726d0667656e74726965739f" +
                "bf65696e646578182a647465726d0767636f6d6d616e64460017187f80ff6669734e6f4f70f566636f6e666967bf636f" +
                "6c64bf66766f746572739f627631627632ff686c6561726e6572739f626c31ffff636e6577bf66766f746572739f6276" +
                "32627633ff686c6561726e6572739f626c32ffffff6864656475704b6579bf68636c69656e7449646b636c69656e742d" +
                "6b696c6f697265717565737449641b0000000218711a00ff656e6565647302ffff6c6c6561646572436f6d6d69741828" +
                "65726f756e640362637402ffff"
        const val APPEND_ENTRIES_RESPONSE =
            "9f63414552bf647465726d076773756363657373f56a6d61746368496e646578182a6d636f6e666c696374496e646578" +
                "181e6c636f6e666c6963745465726d056b6563686f6564526f756e640366746f6f4f6c64f5ffff"
        const val INSTALL_SNAPSHOT =
            "9f624953bf647465726d07716c617374496e636c75646564496e6465781828706c617374496e636c756465645465726d" +
                "06666f666673657418606464617461460017187f80ff64646f6e65f566636f6e666967bf636f6c64bf66766f74657273" +
                "9f627631627632ff686c6561726e6572739f626c31ffff636e6577bf66766f746572739f627632627633ff686c656172" +
                "6e6572739f626c32ffffff65726f756e6403656e656564730262637402ffff"
        const val INSTALL_SNAPSHOT_RESPONSE =
            "9f63495352bf647465726d076a6e6578744f666673657418646b6563686f6564526f756e6403ffff"
        const val PRE_VOTE =
            "9f625056bf647465726d086c6c6173744c6f67496e64657818296b6c6173744c6f675465726d0665726f756e6403ffff"
        const val PRE_VOTE_RESPONSE =
            "9f63505652bf647465726d076b766f74654772616e746564f56c70726f706f7365645465726d0865726f756e640367666f6c" +
                "6c6f7773627633ffff"
        const val TIMEOUT_NOW = "9f62544ebf647465726d07ffff"
        const val FORWARD =
            "9f624657bf6f636c69656e745265717565737449640b67636f6d6d616e64460017187f80ff6864656475704b6579bf68" +
                "636c69656e7449646b636c69656e742d6b696c6f697265717565737449641b0000000218711a00ff656e6565647302ff" +
                "ff"
        const val FORWARD_COMMITTED =
            "9f63465752bf6f636c69656e745265717565737449640b676f7574636f6d659f62636dbf65696e646578182a64746572" +
                "6d07ffff656b6e6f777301ffff"
        const val FORWARD_NOT_LEADER =
            "9f63465752bf6f636c69656e745265717565737449640b676f7574636f6d659f626e6cbfffff656b6e6f777301ffff"
        const val FORWARD_FAILED =
            "9f63465752bf6f636c69656e745265717565737449640b676f7574636f6d659f62666cbfffff656b6e6f777301ffff"
        const val FORWARD_TOO_LARGE =
            "9f63465752bf6f636c69656e745265717565737449640b676f7574636f6d659f6370746cbf6c7061796c6f6164427974" +
                "65731903846b62756467657442797465731903206d72657365727665644279746573181effff656b6e6f777301ffff"
        const val FORWARD_ID_CONFLICT =
            "9f63465752bf6f636c69656e745265717565737449640b676f7574636f6d659f63726963bfffff656b6e6f777301ffff"
        const val SHORT_REQUEST_VOTE =
            "9f625256bf647465726d076c6c6173744c6f67496e64657818296b6c6173744c6f675465726d06ffff"
        const val SHORT_APPEND_ENTRIES =
            "9f624145bf647465726d076c707265764c6f67496e64657818296b707265764c6f675465726d0667656e74726965739f" +
                "bf65696e646578182a647465726d0767636f6d6d616e64460017187f80ffffff6c6c6561646572436f6d6d69741828ff" +
                "ff"
        const val SHORT_APPEND_ENTRIES_RESPONSE = "9f63414552bf647465726d076773756363657373f5ffff"
        const val SHORT_INSTALL_SNAPSHOT =
            "9f624953bf647465726d07716c617374496e636c75646564496e6465781828706c617374496e636c756465645465726d" +
                "06666f666673657418606464617461460017187f80ff64646f6e65f5ffff"
        const val SHORT_INSTALL_SNAPSHOT_RESPONSE = "9f63495352bf647465726d076a6e6578744f66667365741864ffff"
        const val SHORT_PRE_VOTE_RESPONSE =
            "9f63505652bf647465726d076b766f74654772616e746564f56c70726f706f7365645465726d0865726f756e6403ffff"
        const val SHORT_FORWARD =
            "9f624657bf6f636c69656e745265717565737449640b67636f6d6d616e64460017187f80ffffff"
        const val SHORT_FORWARD_RESPONSE =
            "9f63465752bf6f636c69656e745265717565737449640b676f7574636f6d659f626e6cbfffffffff"
        const val SESSION_TABLE = "bf656d61726b73bf68636c69656e742d6119012c68636c69656e742d6202ffff"

        // As written before 0.8. Never regenerated.
        const val OLD_REQUEST_VOTE = "9f627276bf647465726d076c6c6173744c6f67496e64657818296b6c6173744c6f675465726d06ffff"
        const val OLD_REQUEST_VOTE_RESPONSE = "9f63727672bf647465726d076b766f74654772616e746564f5ffff"
        const val OLD_APPEND_ENTRIES =
            "9f626165bf647465726d076c707265764c6f67496e64657818296b707265764c6f675465726d0667656e74726965739f" +
                "bf65696e646578182a647465726d0767636f6d6d616e64460017187f80ffffff6c6c6561646572436f6d6d69741828ff" +
                "ff"
        const val OLD_APPEND_ENTRIES_RESPONSE = "9f63616572bf647465726d076773756363657373f5ffff"
        const val OLD_INSTALL_SNAPSHOT =
            "9f626973bf647465726d07716c617374496e636c75646564496e6465781828706c617374496e636c756465645465726d" +
                "06666f666673657418606464617461460017187f80ff64646f6e65f5ffff"
        const val OLD_INSTALL_SNAPSHOT_RESPONSE = "9f63697372bf647465726d076a6e6578744f66667365741864ffff"
        const val OLD_PRE_VOTE =
            "9f627076bf647465726d086c6c6173744c6f67496e64657818296b6c6173744c6f675465726d0665726f756e6403ffff"
        const val OLD_PRE_VOTE_RESPONSE =
            "9f63707672bf647465726d076b766f74654772616e746564f56c70726f706f7365645465726d0865726f756e6403ffff"
        const val OLD_TIMEOUT_NOW = "9f62746ebf647465726d07ffff"
        const val OLD_FORWARD = "9f626677bf6f636c69656e745265717565737449640b67636f6d6d616e64460017187f80ffffff"
        const val OLD_FORWARD_RESPONSE =
            "9f63667772bf6f636c69656e745265717565737449640b676f7574636f6d659f626e6cbfffffffff"
        // end of wire vectors
    }
}
