@file:OptIn(ExperimentalSerializationApi::class)

package us.tractat.kuilt.examples.roompeer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.ForwardedProposalFailedException
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.LeadershipTransferException
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.MembershipChangeInProgressException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftStorage
import us.tractat.kuilt.raft.SeamRaftTransport
import us.tractat.kuilt.raft.Snapshot
import us.tractat.kuilt.raft.SnapshotMeta
import us.tractat.kuilt.raft.VoterNotCaughtUpException
import us.tractat.kuilt.raft.awaitRead
import us.tractat.kuilt.raft.changeMembershipWithRetry
import us.tractat.kuilt.raft.raftNode
import us.tractat.kuilt.session.Room
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a member does in a Raft group with its room, on a channel of its own. It says what its log holds after each change, each entry in the bytes
 * that a message has it in (`log`), and the moves that its app was given (`moves`).
 *
 * Every command ends with a `done` line. `done again …` says that this member does not lead, or not any more: on a slow machine
 * the group may choose another leader by itself, and the test then does the step again.
 *
 * [breaks] names the [BrokenLog] rule that makes it into a kuilt that a test has to go red on.
 */
internal fun logCommands(
    room: Room,
    scope: CoroutineScope,
    breaks: String?,
    say: (String, String) -> Unit,
): Map<String, suspend (String) -> Unit> = SharedLog(room, scope, breaks?.let(BrokenLog::valueOf), say).commands

private enum class BrokenLog {
    /** Each entry that it writes has a field that no other kuilt knows. */
    ADDS_A_FIELD_TO_AN_ENTRY,

    /** It never sends a snapshot, so whoever needs one gets nothing. */
    SENDS_NO_SNAPSHOT,
}

private class SharedLog(room: Room, private val scope: CoroutineScope, broken: BrokenLog?, private val say: (String, String) -> Unit) {
    private val self = NodeId(room.selfId.value)
    private val seam = room.channel("log")
    private val held = SaidLog(say)
    private val transport = SeamRaftTransport(broken?.let { BrokenSeam(seam, it, held) } ?: seam)
    private lateinit var node: RaftNode
    private val applied = MutableStateFlow(0L)

    @Volatile
    private var moves = emptyList<String>()

    init {
        say("running", "kuilt-raft ${jarOf(RaftNode::class.java)}")
    }

    val commands: Map<String, suspend (String) -> Unit> = mapOf(
        // The voters that the group begins with.
        "start" to { voters -> start(voters.members()) },
        "hand-over" to { to -> doing { node.transferLeadership(NodeId(to)) } },
        // Tried again, it may be in the log twice. The app takes it once.
        "move" to { move -> doing { node.propose(move.encodeToByteArray()) } },
        "read" to {
            doing {
                node.awaitRead(applied)
                say("read", moves.joinToString(","))
            }
        },
        "snapshot" to { doing { node.snapshots.value = Snapshot(applied.value, moves.joinToString(",").encodeToByteArray()) } },
        // `ann,bob` or `ann,bob+carol`, with the learners behind the plus.
        "members" to { group ->
            doing { node.changeMembershipWithRetry(ClusterConfig(group.substringBefore('+').members(), group.substringAfter('+', "").members())) }
        },
    )

    private fun String.members(): Set<NodeId> = split(',').filter { it.isNotEmpty() }.map(::NodeId).toSet()

    private fun start(voters: Set<NodeId>) {
        node = scope.raftNode(ClusterConfig(voters, learners = setOf(self) - voters), transport, held, CONFIG)
        saying { node.committed.collect(::apply) }
        saying { node.role.collect { say("role", it.toString()) } }
        saying { node.commitIndex.collect { say("committed", it.toString()) } }
        say("done", "ok")
    }

    private fun saying(collect: suspend () -> Unit) = scope.launch(start = CoroutineStart.UNDISPATCHED) { collect() }

    private fun apply(committed: Committed) {
        when (committed) {
            is Committed.Entry -> {
                moves = (moves + committed.entry.command.decodeToString()).distinct()
                applied.value = committed.entry.index
            }
            is Committed.Internal -> applied.value = committed.index
            is Committed.Install -> {
                moves = committed.snapshot.state.decodeToString().split(',').filter { it.isNotEmpty() }
                applied.value = committed.snapshot.throughIndex
            }
        }
        say("moves", moves.joinToString(","))
    }

    private suspend fun doing(step: suspend () -> Unit) {
        val why = try {
            step()
            null
        } catch (moved: NotLeaderException) {
            moved
        } catch (moved: LeadershipLostException) {
            moved
        } catch (moved: ForwardedProposalFailedException) {
            moved
        } catch (stays: LeadershipTransferException) {
            stays
        } catch (behind: VoterNotCaughtUpException) {
            behind
        } catch (busy: MembershipChangeInProgressException) {
            busy
        }
        say("done", if (why == null) "ok" else "again: $why")
    }

    private companion object {
        /** A leader that is slow for a moment keeps its office: a slow machine only makes a test slow. */
        val CONFIG = RaftConfig(electionTimeoutMin = 2.seconds, electionTimeoutMax = 4.seconds, heartbeatInterval = 100.milliseconds)
    }
}

/** A storage that says what it holds, whenever that changes: the snapshot, and each entry behind it as `index:bytes`. */
private class SaidLog(private val say: (String, String) -> Unit, private val storage: RaftStorage = InMemoryRaftStorage()) : RaftStorage by storage {
    /** The entries, by index, that a [BrokenSeam] sends with a field more, as they are then. */
    val changed = ConcurrentHashMap<Long, ByteArray>()

    override suspend fun appendEntries(entries: List<LogEntry>) = storage.appendEntries(entries).also { sayIt() }

    override suspend fun truncateFrom(index: Long) = storage.truncateFrom(index).also { sayIt() }

    override suspend fun discardLogPrefix(throughIndex: Long) = storage.discardLogPrefix(throughIndex).also { sayIt() }

    override suspend fun saveSnapshot(meta: SnapshotMeta, state: ByteArray) = storage.saveSnapshot(meta, state).also { sayIt() }

    suspend fun sayIt() {
        val snapshot = storage.loadSnapshot()?.run {
            "${meta.lastIncludedIndex}:${meta.lastIncludedTerm}:${meta.config}:${meta.needs}:${state.decodeToString()}".replace(" ", "")
        }
        val entries = storage.entries().map { "${it.index}:${(changed[it.index] ?: it.inAMessage()).toHexString()}" }
        say("log", (listOf(snapshot ?: "none") + entries).joinToString(" "))
    }
}

/** As Raft writes it in a message. */
private fun LogEntry.inAMessage(): ByteArray = RAFT_CBOR.encodeToByteArray(LogEntry.serializer(), this)

private val RAFT_CBOR = Cbor { alwaysUseByteString = true }

/** What a [broken] kuilt sends. A message is a CBOR list of its kind, as a text of fewer than 24 bytes, and its fields. */
private class BrokenSeam(private val seam: Seam, private val broken: BrokenLog, private val held: SaidLog) : Seam by seam {
    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        val kind = payload.decodeToString(2, 2 + (payload[1] - SHORT_TEXT))
        when {
            broken == BrokenLog.SENDS_NO_SNAPSHOT && kind == "IS" -> Unit
            broken == BrokenLog.ADDS_A_FIELD_TO_AN_ENTRY && kind == "AE" -> seam.sendTo(peer, withMoreInEach(payload))
            else -> seam.sendTo(peer, payload)
        }
    }

    /** Puts `more = 1` at the end of each entry. A map has no length in front here, so nothing around it changes. */
    private suspend fun withMoreInEach(message: ByteArray): ByteArray {
        var hex = message.toHexString()
        for (entry in held.entries()) {
            val plain = entry.inAMessage().toHexString()
            if (plain !in hex) continue
            val changed = plain.dropLast(END.length) + MORE + END
            hex = hex.replace(plain, changed)
            if (held.changed.put(entry.index, changed.hexToByteArray()) == null) held.sayIt()
        }
        return hex.hexToByteArray()
    }

    private companion object {
        const val SHORT_TEXT = 0x60
        const val MORE = "646d6f726501"
        const val END = "ff"
    }
}
