@file:OptIn(ExperimentalSerializationApi::class)

package us.tractat.kuilt.examples.roompeer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.LWWMap
import us.tractat.kuilt.crdt.LWWRegister
import us.tractat.kuilt.crdt.LWWTimestampSource
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaOp
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.quilter.RgaGcCoordinator
import us.tractat.kuilt.session.Room
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a member shares with its room: an [Rga] and an [LWWMap], each in a [Quilter] of its own. It says what they hold
 * after each change: `list` with the elements an app reads, the number of elements that are still in the log, removed
 * ones too, and `map` with its entries.
 *
 * [breaks] names the [Broken] rule that makes it into a kuilt that a test has to go red on.
 */
internal fun dataCommands(
    room: Room,
    scope: CoroutineScope,
    breaks: String?,
    say: (String, String) -> Unit,
): Map<String, suspend (String) -> Unit> = SharedData(room, scope, breaks?.let(Broken::valueOf), say).commands

/** What a broken kuilt does. */
private enum class Broken(val mutes: String? = null) {
    SENDS_NO_ACK(mutes = "ack"),
    SENDS_NO_DELIVERED(mutes = "delivered"),
    IGNORES_CLEAN_UPS,
    WRITES_A_MAP_BACKWARDS,
    ADDS_A_FIELD_TO_A_MAP,
    REPEATS_A_DELTA,
}

private class SharedData(
    room: Room,
    private val scope: CoroutineScope,
    broken: Broken?,
    private val say: (String, String) -> Unit,
) {
    private val self = ReplicaId(room.selfId.value)
    private val timestamps = LWWTimestampSource(System::currentTimeMillis)
    private val list = Shared(WatchedSeam(room.channel("list"), broken), Rga.empty(), listSerializer(broken))
    private val map = Shared(WatchedSeam(room.channel("map"), broken), LWWMap.empty(), mapSerializer(broken))

    private var cleaning: RgaGcCoordinator<String>? = null

    /** One [Quilter], and what it sends. */
    private inner class Shared<S : Quilted<S>>(val seam: WatchedSeam, initial: S, serializer: KSerializer<S>) {
        val quilter = Quilter(replica = self, seam = seam, initial = initial, stateSerializer = serializer, scope = scope, config = CONFIG)

        /** Waits for [count] more digests to go out. What went wrong meanwhile, in words, with [name] in front, or nothing. */
        suspend fun rounds(name: String, count: Int): List<String> {
            val sent = seam.sentDuring(count)
            val acked = quilter.universalAckFlow.value
            return buildList {
                if (sent.states > 0) add("$name:$SENDS_STATES")
                if (sent.deltas > 0) add("$name:$SENDS_DELTAS")
                if (acked < seam.numbered) add("$name:$NOT_ACKED")
            }
        }
    }

    init {
        say("running", "kuilt-quilter ${jarOf(Quilter::class.java)}")
        say("running", "kuilt-crdt ${jarOf(Rga::class.java)}")
        saying("list") { list.quilter.state.map { rga -> "${rga.toList().joinToString(",")} ${rga.operations().count { it is RgaOp.Insert }}" }.collect(it) }
        saying("map") { map.quilter.state.map { held -> held.entries.entries.map { "${it.key}=${it.value}" }.sorted().joinToString(",") }.collect(it) }
    }

    private fun saying(word: String, collect: suspend ((String) -> Unit) -> Unit) =
        scope.launch(start = CoroutineStart.UNDISPATCHED) { collect { say(word, it) } }

    val commands: Map<String, suspend (String) -> Unit> = mapOf(
        // Behind the last element.
        "add" to { element -> list.quilter.mutate { rga -> patch(rga.insertAt(self, rga.toList().size, element).second) } },
        "remove-last" to { list.quilter.mutate { rga -> patch(checkNotNull(rga.removeAt(rga.toList().lastIndex)).second) } },
        // `key=value`.
        "set" to { entry ->
            map.quilter.mutate { held ->
                timestamps.advancePast(held)
                held.set(self, timestamps.next(), entry.substringBefore('='), entry.substringAfter('='))
            }
        },
        // The next delta of the list is lost on the way, to everybody.
        "lose" to { list.seam.loseNext { say("lost", "delta") } },
        // From now on, and until `rest`, this member removes from the log what everybody has seen removed.
        "purge" to { cleaning = list.quilter.run { RgaGcCoordinator(state, cutFrontier, deliveredLocal, ::apply, scope = scope) } },
        "rest" to {
            checkNotNull(cleaning).close()
            say("rests", "")
        },
        "rounds" to { count ->
            val wrong = coroutineScope {
                listOf(async { list.rounds("list", count.toInt()) }, async { map.rounds("map", count.toInt()) }).awaitAll().flatten()
            }
            say("rounds", wrong.joinToString(",").ifEmpty { "quiet" })
        },
    )

    private fun patch(op: RgaOp<String>): Patch<Rga<String>> = Patch(Rga.empty<String>().apply(op))

    companion object {
        /** What can be wrong once nobody writes any more. */
        const val SENDS_STATES = "sends-whole-states"
        const val SENDS_DELTAS = "repeats-deltas"
        const val NOT_ACKED = "keeps-deltas"

        /** Short rounds, so that a test sees many of them. Each other time that a member waits is a few rounds. */
        private val CONFIG = QuilterConfig(
            antiEntropyInterval = 100.milliseconds,
            resendRetryInterval = 500.milliseconds,
            dominatedDigestBackstop = 200.milliseconds,
        )
    }
}

/** How many messages of each kind. */
private data class Sent(val states: Int = 0, val deltas: Int = 0)

/** A [Seam] that notes what its [Quilter] sends, can be [broken], and can lose a delta. */
private class WatchedSeam(private val seam: Seam, private val broken: Broken?) : Seam by seam {
    private val lock = Any()
    private val deltas = mutableSetOf<List<Byte>>()
    private var sent = Sent()
    private var digests = 0
    private var waiting: Pair<Int, CompletableDeferred<Unit>>? = null

    /** What to call when the next delta is lost. It is not lost while this is null. */
    private var losing: (() -> Unit)? = null

    fun loseNext(lost: () -> Unit) = synchronized(lock) { losing = lost }

    /** How many deltas have been numbered. A replay is the same bytes again. */
    val numbered: Int get() = synchronized(lock) { deltas.size }

    override suspend fun broadcast(payload: ByteArray) {
        if (passes(payload)) seam.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (passes(payload)) seam.sendTo(peer, payload)
        if (broken == Broken.REPEATS_A_DELTA && kindOf(payload) == "vectorDigest") {
            synchronized(lock) { deltas.firstOrNull() }?.let { broadcast(it.toByteArray()) }
        }
    }

    private fun passes(frame: ByteArray): Boolean = synchronized(lock) {
        val kind = kindOf(frame)
        when (kind) {
            "delta" -> {
                sent = sent.copy(deltas = sent.deltas + 1)
                if (deltas.add(frame.asList())) losing?.let { lost ->
                    losing = null
                    lost()
                    return@synchronized false
                }
            }
            "fullState", "stateReply" -> sent = sent.copy(states = sent.states + 1)
            "vectorDigest" -> {
                digests++
                waiting?.let { (until, done) -> if (digests >= until) done.complete(Unit) }
            }
        }
        kind != broken?.mutes
    }

    /** What goes out while [count] digests do. */
    suspend fun sentDuring(count: Int): Sent {
        val done = CompletableDeferred<Unit>()
        val before = synchronized(lock) {
            waiting = digests + count to done
            sent
        }
        done.await()
        return synchronized(lock) { Sent(sent.states - before.states, sent.deltas - before.deltas) }
    }

    /** A message is a CBOR list of its kind, as a text of fewer than 24 bytes, and its fields. */
    private fun kindOf(frame: ByteArray): String = frame.decodeToString(2, 2 + (frame[1] - SHORT_TEXT))

    private companion object {
        const val SHORT_TEXT = 0x60
    }
}

private fun listSerializer(broken: Broken?): KSerializer<Rga<String>> {
    val real = Rga.wireSerializer(String.serializer())
    return if (broken == Broken.IGNORES_CLEAN_UPS) WithoutCleanUps(real) else real
}

/** Reads a list as [real] does, less what it says of a clean-up. */
private class WithoutCleanUps(private val real: KSerializer<Rga<String>>) : KSerializer<Rga<String>> by real {
    override fun deserialize(decoder: Decoder): Rga<String> =
        real.deserialize(decoder).operations().filterNot { it is RgaOp.Compact }.fold(Rga.empty()) { list, op -> list.apply(op) }
}

private fun mapSerializer(broken: Broken?): KSerializer<LWWMap<String, String>> {
    val real = LWWMap.serializer(String.serializer(), String.serializer())
    return when (broken) {
        Broken.WRITES_A_MAP_BACKWARDS -> Rewritten(real, Cells.serializer()) { it.copy(cells = it.cells.entries.reversed().associate { cell -> cell.toPair() }) }
        Broken.ADDS_A_FIELD_TO_A_MAP -> Rewritten(real, CellsAndMore.serializer()) { CellsAndMore(it.cells) }
        else -> real
    }
}

/** An [LWWMap] on the wire. */
@Serializable
private data class Cells(val cells: Map<String, LWWRegister<String>>)

@Serializable
private data class CellsAndMore(val cells: Map<String, LWWRegister<String>>, @Required val more: Int = 1)

/** Writes a map as [real] does, and then [change]d. It reads as [real] does. */
private class Rewritten<W>(
    private val real: KSerializer<LWWMap<String, String>>,
    private val changed: KSerializer<W>,
    private val change: (Cells) -> W,
) : KSerializer<LWWMap<String, String>> by real {
    override fun serialize(encoder: Encoder, value: LWWMap<String, String>) {
        val cells = Cbor.decodeFromByteArray(Cells.serializer(), Cbor.encodeToByteArray(real, value))
        encoder.encodeSerializableValue(changed, change(cells))
    }
}
