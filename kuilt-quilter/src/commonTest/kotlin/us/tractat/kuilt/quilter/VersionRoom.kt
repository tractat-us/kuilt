@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.asRosterOf
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes

/**
 * One build of kuilt in a [VersionRoom]. The default is the current one. Anything else is made up for a
 * test: the current [Quilter], with its frames rewritten on the way out ([sends]) and on the way in
 * ([reads], `null` to refuse a frame), and with states of its own rules ([initial] and [serializer]).
 */
internal class Build<S>(
    val initial: S,
    val serializer: KSerializer<S>,
    val sends: (ByteArray) -> List<ByteArray> = { listOf(it) },
    val reads: (ByteArray) -> ByteArray? = { it },
)

/** A [Seam] for a member that runs [build]. Notes each frame of the member's own that it sends. */
private class BuildSeam(
    private val delegate: Seam,
    private val build: Build<*>,
    /** Notes a frame. False once the member has sent so many that it will never stop, and the frame is lost. */
    private val sent: (ByteArray) -> Boolean,
    private val refused: () -> Unit,
    /** Who is out of the room now. Nothing passes between them and the others, and neither sees the other. */
    private val away: StateFlow<Set<PeerId>>,
    override val peers: StateFlow<Roster>,
) : Seam by delegate {
    /** While true, nothing reaches this member. */
    var deaf = false

    override val incoming: Flow<Swatch> = delegate.incoming.mapNotNull { frame ->
        when {
            deaf || !reaches(frame.sender) -> null
            else -> build.reads(frame.toByteArray()).also { if (it == null) refused() }
                ?.let { Swatch(it, frame.sender, frame.sequence) }
        }
    }

    override suspend fun broadcast(payload: ByteArray) {
        if (sent(payload)) build.sends(payload).forEach { delegate.broadcast(it) }
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (sent(payload) && reaches(peer)) build.sends(payload).forEach { delegate.sendTo(peer, it) }
    }

    private fun reaches(peer: PeerId?): Boolean = selfId !in away.value && peer !in away.value
}

/**
 * Three members in one room: [older] runs the current build unless told otherwise, and the two in
 * [newer] run a build made up for the test. After a release nothing can change how it treats a newer
 * build, so this is where the current one shows it (#4572).
 */
internal class VersionRoom<S : Quilted<S>>(
    private val test: TestScope,
    olderBuild: Build<S>,
    newerBuild: Build<S>,
    /** Whether a member may be [Member.away]. It costs each change of the roster a few steps on the way. */
    private val comesAndGoes: Boolean = false,
    /** What is between a member and the room: nothing, or a link that loses frames. */
    private val link: (Seam) -> Seam = { it },
) {
    inner class Member(val name: String, private val raw: Seam, build: Build<S>, seed: Int) {
        val sentKinds = mutableListOf<String>()
        var refused = 0
            private set
        private val seam = BuildSeam(link(raw), build, { frame ->
            sentKinds += kindOf(frame)
            sentKinds.size < ENDLESS
        }, { refused++ }, absent, roster(raw))
        val quilter = Quilter(
            replica = ReplicaId(name),
            seam = seam,
            initial = build.initial,
            stateSerializer = build.serializer,
            scope = test.backgroundScope,
            config = QuilterConfig(antiEntropyInterval = ROUND, expectVirtualTime = true),
            clock = virtualClock(test.backgroundScope),
            random = Random(seed),
        )
        val id: PeerId get() = raw.selfId
        val state: S get() = quilter.state.value
        var deaf by seam::deaf

        /** Whether it is out of the room. The others see it go and come back, and it sees them do the same. */
        var away: Boolean
            get() = id in absent.value
            set(value) {
                check(comesAndGoes) { "the rig: this room keeps its members" }
                absent.value = if (value) absent.value + id else absent.value - id
            }
    }

    private val absent = MutableStateFlow<Set<PeerId>>(emptySet())

    private fun roster(raw: Seam): StateFlow<Roster> =
        if (!comesAndGoes) {
            raw.peers.asRosterOf(raw.selfId)
        } else {
            combine(raw.peers, absent) { there, gone -> visible(raw.selfId, there, gone) }
                .stateIn(test.backgroundScope, SharingStarted.Eagerly, visible(raw.selfId, raw.peers.value, absent.value))
        }

    private fun visible(self: PeerId, there: Set<PeerId>, gone: Set<PeerId>): Roster = if (self in gone) Roster(self) else Roster(self, there - gone)

    private val loom = InMemoryLoom()
    private lateinit var olderMember: Member
    private var newerMembers: List<Member> = emptyList()
    private val olderBuild = olderBuild
    private val newerBuild = newerBuild

    val older: Member get() = olderMember
    val newer: List<Member> get() = newerMembers
    val all: List<Member> get() = newer + older

    suspend fun open(): VersionRoom<S> {
        val first = Member("new-1", loom.host(Pattern("versions")), newerBuild, seed = 1)
        admitOlder()
        newerMembers = listOf(first, Member("new-2", loom.join(InMemoryTag("new-2")), newerBuild, seed = 3))
        settle()
        return this
    }

    /** The two newer members only. The older one comes with [admitOlder]. */
    suspend fun openWithoutOlder(): VersionRoom<S> {
        openWithFirst()
        admitSecond()
        settle()
        return this
    }

    suspend fun openWithFirst() {
        newerMembers = listOf(Member("new-1", loom.host(Pattern("versions")), newerBuild, seed = 1))
    }

    suspend fun admitSecond() {
        newerMembers = newer + Member("new-2", loom.join(InMemoryTag("new-2")), newerBuild, seed = 3)
    }

    suspend fun admitOlder() {
        olderMember = Member("old", loom.join(InMemoryTag("old")), olderBuild, seed = 2)
    }

    /** How many whole states the newer members send while [during] runs. */
    fun wholeStatesFromNewer(during: () -> Unit): Int = fromNewer(WHOLE_STATES, during)

    /** How many deltas, new ones and replays, the newer members send while [during] runs. */
    fun deltasFromNewer(during: () -> Unit): Int = fromNewer(setOf("delta"), during)

    private fun fromNewer(kinds: Set<String>, during: () -> Unit): Int {
        val before = newer.map { it.sentKinds.size }
        during()
        return newer.zip(before).sumOf { (member, sent) -> member.sentKinds.drop(sent).count { it in kinds } }
    }

    /** For a test with many rooms: an open one costs time in every later minute. */
    fun close(): Unit = all.forEach { it.quilter.close() }

    fun settle() {
        test.testScheduler.advanceTimeBy(1_000)
        test.runCurrent()
    }

    /** Enough anti-entropy rounds that every pair has compared digests, in each direction. */
    fun rounds(count: Int = 20) {
        repeat(count) {
            test.testScheduler.advanceTimeBy(ROUND.inWholeMilliseconds)
            test.runCurrent()
        }
    }

    /**
     * What is wrong with the room once nobody writes any more, in words, or nothing. A healthy room
     * agrees, holds no delta back for an ack, and then sends no whole state in [rounds] rounds.
     */
    fun problems(): List<String> {
        rounds()
        val before = all.associateWith { it.sentKinds.size }
        rounds()
        val wholeStates = all.flatMap { it.sentKinds.drop(before.getValue(it)) }.count { it in WHOLE_STATES }
        return buildList {
            if (all.map { it.state }.toSet().size > 1) add(DISAGREE)
            all.filter { it.quilter.pendingDeltasForTest.isNotEmpty() }.forEach { add("${it.name} $UNACKED") }
            if (wholeStates > 0) add(STATES_GO_ROUND)
            all.filter { it.sentKinds.size >= ENDLESS }.forEach { add("${it.name} $NEVER_STOPS") }
        }
    }

    private fun kindOf(frame: ByteArray): String = frame.decodeToString(2, 2 + (frame[1] - TEXT))

    companion object {
        const val DISAGREE = "the members disagree"
        const val UNACKED = "keeps deltas that nobody acks"
        const val STATES_GO_ROUND = "whole states go round for ever"
        const val NEVER_STOPS = "sends without a pause"
        private val ROUND = 1.minutes
        val WHOLE_STATES = setOf("fullState", "stateReply")
        private const val TEXT = 0x60

        /** Many times what a member sends in the longest session here. Virtual time stands still in an endless exchange. */
        private const val ENDLESS = 5_000
    }
}

/**
 * Entries that are only added, each with a dot and a note. The current build and a made-up one write
 * it in the same bytes, and differ in [rules].
 */
internal class Entries(val notes: Map<Dot, String>, private val rules: Rules) : Quilted<Entries> {

    /**
     * @property tie the note kept when one dot has two, which no build should ever write.
     * @property failure what merging a state with this note throws, if anything.
     */
    class Rules(
        val keeps: (Dot, String) -> Boolean = { _, _ -> true },
        val failure: (String) -> Throwable? = { null },
        val tie: (String, String) -> String = { mine, _ -> mine },
    )

    override fun piece(other: Entries): Entries {
        other.notes.values.firstNotNullOfOrNull(rules.failure)?.let { throw it }
        val joined = (notes.keys + other.notes.keys).associateWith { dot ->
            val mine = notes[dot]
            val theirs = other.notes[dot]
            if (mine != null && theirs != null && mine != theirs) rules.tie(mine, theirs) else mine ?: theirs.orEmpty()
        }
        return Entries(joined.filter { (dot, note) -> rules.keeps(dot, note) }, rules)
    }

    override fun causalDots(): Set<Dot> = notes.keys

    /** [note] as the next entry of [author]. */
    fun plus(author: ReplicaId, note: String): Patch<Entries> = Patch(Entries(mapOf(next(author) to note), rules))

    fun next(author: ReplicaId): Dot = Dot(author, 1L + (notes.keys.filter { it.replica == author }.maxOfOrNull { it.seq } ?: 0L))

    fun with(more: Map<Dot, String>): Entries = Entries(notes + more, rules)

    override fun equals(other: Any?): Boolean = other is Entries && notes == other.notes

    override fun hashCode(): Int = notes.hashCode()

    override fun toString(): String = notes.toString()

    @Serializable
    private class Wire(val entries: List<Entry>)

    @Serializable
    private class Entry(val author: String, val seq: Long, val note: String)

    class Serializer(private val rules: Rules = Rules()) : KSerializer<Entries> {
        override val descriptor: SerialDescriptor = Wire.serializer().descriptor

        override fun serialize(encoder: Encoder, value: Entries) = encoder.encodeSerializableValue(
            Wire.serializer(),
            Wire(value.notes.entries.sortedBy { it.key }.map { (dot, note) -> Entry(dot.replica.value, dot.seq, note) }),
        )

        override fun deserialize(decoder: Decoder): Entries = Entries(
            decoder.decodeSerializableValue(Wire.serializer()).entries.associate { Dot(ReplicaId(it.author), it.seq) to it.note },
            rules,
        )
    }

    companion object {
        /** A build with [rules] for these states, and frames as [Build] says. */
        fun build(
            rules: Rules = Rules(),
            sends: (ByteArray) -> List<ByteArray> = { listOf(it) },
            reads: (ByteArray) -> ByteArray? = { it },
        ): Build<Entries> = Build(Entries(emptyMap(), rules), Serializer(rules), sends, reads)
    }
}

private val FIELD_NOBODY_KNOWS =
    Cbor.encodeToByteArray(String.serializer(), "nobodyKnows") + Cbor.encodeToByteArray(Long.serializer(), 7L)

/** [frame] with a field that this build does not know, at the end of the message. */
internal fun withUnknownField(frame: ByteArray): ByteArray = spliced(frame, openMaps = 2)

/** A state's bytes with a field that this build does not know, at the end of its outermost map. */
internal fun stateWithUnknownField(state: ByteArray): ByteArray = spliced(state, openMaps = 1)

/** Both forms end in one break byte for each map or list still open there. */
private fun spliced(bytes: ByteArray, openMaps: Int): ByteArray {
    val end = bytes.size - openMaps
    check((end until bytes.size).all { bytes[it] == (-1).toByte() }) { "the rig: not an open map at the end" }
    return bytes.copyOf(end) + FIELD_NOBODY_KNOWS + bytes.copyOfRange(end, bytes.size)
}

/** A frame of a kind that this build does not know. */
internal fun unknownKind(name: String): ByteArray =
    byteArrayOf(0x9F.toByte()) + Cbor.encodeToByteArray(String.serializer(), name) +
        byteArrayOf(0xBF.toByte()) + FIELD_NOBODY_KNOWS + byteArrayOf(-1, -1)

/** This message with its state's bytes and `needs` changed, or itself if it carries no state. */
internal fun QuiltMessage.withState(change: (ByteArray) -> ByteArray, needs: (ByteArray) -> Int): QuiltMessage = when (this) {
    is QuiltMessage.Delta -> QuiltMessage.Delta(sender, seq, change(delta), needs(delta))
    is QuiltMessage.FullState -> QuiltMessage.FullState(sender, change(state), upThrough, needs(state), collectedThrough)
    is QuiltMessage.StateReply -> QuiltMessage.StateReply(sender, change(state), upThrough, needs(state), collectedThrough)
    else -> this
}
