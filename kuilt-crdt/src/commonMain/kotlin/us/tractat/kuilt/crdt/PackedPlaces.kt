package us.tractat.kuilt.crdt

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** What [PlacesSerializer] writes: every author named, once, and the numbers that place each author's elements. */
@Serializable
internal class PackedPlaces(
    @SerialName("by") val authors: List<ReplicaId>,
    @SerialName("at") val numbers: LongArray,
)

/**
 * The places of compacted elements, in few bytes and in one order, so that equal maps give equal bytes (#4750).
 *
 * [PackedPlaces.authors] is sorted and holds every author that an id or a place names. [PackedPlaces.numbers] then
 * has one group for each of them, in that order: how many runs follow, and the runs, by seq and then by Lamport time.
 *
 * A run is elements that one author typed one after another. Each takes the place [following] the one before, with the
 * same step in Lamport time. The step is there because the clock grows by more than one when somebody else types at the same
 * time. A run is written as:
 *
 * - the Lamport time and the seq of its first element, less those of the last element of the run before. Zero is
 *   taken off for an author's first run.
 * - its [head]: the length, and what the place needs beside the ids in it.
 * - the step, if there is more than one element.
 * - the ids that the first element's place names. Each is `0` for none, `1` for the head of the list, or `2` plus
 *   the author's index, with the Lamport time taken from the element's own, and the seq, which is taken from
 *   the element's own if one author wrote both.
 *
 * Differences wrap around, so any id can be written.
 *
 * A run stops at [MAX_RUN] elements and a further one follows. So a few bytes cannot ask for a million elements: an
 * input holds at most [MAX_RUN] for each [MIN_RUN_NUMBERS] of its numbers. This is checked before anything is made of a run.
 */
internal abstract class PlacesSerializer<Id : Comparable<Id>, P>(private val listHead: Id) : KSerializer<Map<Id, P>> {

    protected abstract fun id(lamport: Long, author: ReplicaId, seq: Long): Id
    protected abstract fun lamportOf(id: Id): Long
    protected abstract fun authorOf(id: Id): ReplicaId
    protected abstract fun seqOf(id: Id): Long

    /** The ids that [place] names, always as many of them. */
    protected abstract fun namedBy(place: P): List<Id?>

    /** The place that names [named], of an element whose run has [head]. */
    protected abstract fun place(named: List<Id?>, head: Long): P

    /** How many ids a place names. */
    protected abstract val names: Int

    /** A run's [length] and what else [place] needs of [first]. */
    protected abstract fun head(length: Int, first: P): Long
    protected abstract fun lengthOf(head: Long): Long

    /** The place of an element typed right after [previous], in a run that began at [first]. */
    protected abstract fun following(previous: Id, first: P): P

    final override val descriptor: SerialDescriptor = PackedPlaces.serializer().descriptor

    final override fun serialize(encoder: Encoder, value: Map<Id, P>): Unit =
        encoder.encodeSerializableValue(PackedPlaces.serializer(), pack(value))

    final override fun deserialize(decoder: Decoder): Map<Id, P> =
        Unpacking(decoder.decodeSerializableValue(PackedPlaces.serializer())).places()

    private fun pack(places: Map<Id, P>): PackedPlaces {
        val byAuthor = places.keys.groupBy { authorOf(it) }
        val authors = (byAuthor.keys + places.values.flatMap { namedBy(it) }.mapNotNull(::authorNamed))
            .distinct().sortedBy { it.value }
        val indexOf = authors.withIndex().associate { (index, author) -> author to index }
        val out = LongList()
        for (author in authors) {
            val ids = byAuthor[author].orEmpty().sortedWith(compareBy<Id> { seqOf(it) }.thenBy { lamportOf(it) })
            val runs = runsOf(ids, places)
            out.add(runs.size.toLong())
            var lamport = 0L
            var seq = 0L
            for (run in runs) {
                val id = run.first()
                val first = places.getValue(id)
                out.add(lamportOf(id) - lamport)
                out.add(seqOf(id) - seq)
                out.add(head(run.size, first))
                if (run.size > 1) out.add(lamportOf(run[1]) - lamportOf(id))
                namedBy(first).forEach { out.addName(it, id, indexOf) }
                lamport = lamportOf(run.last())
                seq = seqOf(run.last())
            }
        }
        return PackedPlaces(authors, out.toLongArray())
    }

    private fun authorNamed(id: Id?): ReplicaId? = if (id == null || id == listHead) null else authorOf(id)

    private fun LongList.addName(named: Id?, own: Id, indexOf: Map<ReplicaId, Int>) {
        when (named) {
            null -> add(NONE)
            listHead -> add(HEAD)
            else -> {
                val author = authorOf(named)
                add(FIRST_AUTHOR + indexOf.getValue(author))
                add(lamportOf(own) - lamportOf(named))
                add(if (author == authorOf(own)) seqOf(own) - seqOf(named) else seqOf(named))
            }
        }
    }

    /** [ids] of one author, by seq, cut into runs. */
    private fun runsOf(ids: List<Id>, places: Map<Id, P>): List<List<Id>> {
        val runs = ArrayList<List<Id>>()
        var start = 0
        while (start < ids.size) {
            val first = places.getValue(ids[start])
            var end = start + 1
            while (end < ids.size && end - start < MAX_RUN && continues(ids, start, end, first, places)) end++
            runs += ids.subList(start, end)
            start = end
        }
        return runs
    }

    private fun continues(ids: List<Id>, start: Int, at: Int, first: P, places: Map<Id, P>): Boolean {
        val previous = ids[at - 1]
        val id = ids[at]
        val step = lamportOf(ids[start + 1]) - lamportOf(ids[start])
        return seqOf(id) == seqOf(previous) + 1 &&
            lamportOf(id) - lamportOf(previous) == step &&
            places.getValue(id) == following(previous, first)
    }

    private inner class Unpacking(private val packed: PackedPlaces) {
        private var at = 0

        fun places(): Map<Id, P> {
            val authors = packed.authors
            for (i in 1 until authors.size) {
                if (authors[i - 1].value >= authors[i].value) refuse("its authors are not in order")
            }
            val places = LinkedHashMap<Id, P>()
            for (author in authors) readRuns(author, places)
            if (at != packed.numbers.size) refuse("${packed.numbers.size - at} numbers are left over")
            return places
        }

        private fun readRuns(author: ReplicaId, places: MutableMap<Id, P>) {
            val runs = next()
            if (runs !in 0L..(packed.numbers.size - at) / MIN_RUN_NUMBERS) refuse("it claims $runs runs of $author")
            var lamport = 0L
            var seq = 0L
            for (run in 0L until runs) {
                lamport += next()
                seq += next()
                val head = next()
                val length = lengthOf(head)
                if (length !in 1L..MAX_RUN) refuse("it claims a run of $length elements")
                val step = if (length > 1L) next() else 0L
                val firstId = id(lamport, author, seq)
                val first = place(List(names) { readName(firstId) }, head)
                add(places, firstId, first)
                var id = firstId
                repeat(length.toInt() - 1) {
                    val place = following(id, first)
                    lamport += step
                    seq++
                    id = id(lamport, author, seq)
                    add(places, id, place)
                }
            }
        }

        private fun add(places: MutableMap<Id, P>, id: Id, place: P) {
            if (places.put(id, place) != null) refuse("$id has two places")
        }

        private fun readName(own: Id): Id? = when (val author = next()) {
            NONE -> null
            HEAD -> listHead
            else -> {
                if (author !in FIRST_AUTHOR until FIRST_AUTHOR + packed.authors.size) refuse("there is no author $author")
                val replica = packed.authors[(author - FIRST_AUTHOR).toInt()]
                val lamport = lamportOf(own) - next()
                val seq = next()
                id(lamport, replica, if (replica == authorOf(own)) seqOf(own) - seq else seq)
            }
        }

        private fun next(): Long = if (at < packed.numbers.size) packed.numbers[at++] else refuse("it is cut short")
    }

    protected companion object {
        /** The most elements that one run holds. */
        const val MAX_RUN: Int = 32

        /** The fewest numbers that a run takes: Lamport time, seq, head and one name. */
        const val MIN_RUN_NUMBERS: Int = 4

        const val NONE: Long = 0L
        const val HEAD: Long = 1L
        const val FIRST_AUTHOR: Long = 2L

        fun refuse(why: String): Nothing = throw SerializationException("this is no record of compacted elements: $why")
    }
}

/** A growing list of longs that boxes none. */
private class LongList {
    private var items = LongArray(16)
    private var size = 0

    fun add(item: Long) {
        if (size == items.size) items = items.copyOf(size * 2)
        items[size++] = item
    }

    fun toLongArray(): LongArray = items.copyOf(size)
}

/** The places of an [Rga]: each element's predecessor. */
internal object RgaPlacesSerializer : PlacesSerializer<RgaId, RgaId>(RgaId.HEAD) {
    override val names: Int get() = 1
    override fun id(lamport: Long, author: ReplicaId, seq: Long): RgaId = RgaId(lamport, author, seq)
    override fun lamportOf(id: RgaId): Long = id.lamport
    override fun authorOf(id: RgaId): ReplicaId = id.replicaId
    override fun seqOf(id: RgaId): Long = id.seq
    override fun namedBy(place: RgaId): List<RgaId?> = listOf(place)
    override fun place(named: List<RgaId?>, head: Long): RgaId = named.single() ?: refuse("an element has no predecessor")
    override fun head(length: Int, first: RgaId): Long = length.toLong()
    override fun lengthOf(head: Long): Long = head
    override fun following(previous: RgaId, first: RgaId): RgaId = previous
}

/** The places of a [Fugue]. A run's head is twice its length, and one more if its first element is a right child. */
internal object FuguePlacesSerializer : PlacesSerializer<FugueId, FuguePlace>(FugueId.HEAD) {
    override val names: Int get() = 2
    override fun id(lamport: Long, author: ReplicaId, seq: Long): FugueId = FugueId(lamport, author, seq)
    override fun lamportOf(id: FugueId): Long = id.lamport
    override fun authorOf(id: FugueId): ReplicaId = id.replicaId
    override fun seqOf(id: FugueId): Long = id.seq
    override fun namedBy(place: FuguePlace): List<FugueId?> = listOf(place.parent, place.rightOrigin)
    override fun place(named: List<FugueId?>, head: Long): FuguePlace =
        FuguePlace(named[0] ?: refuse("an element has no parent"), if (head and 1L == 1L) FugueSide.Right else FugueSide.Left, named[1])

    override fun head(length: Int, first: FuguePlace): Long = 2L * length + if (first.side == FugueSide.Right) 1L else 0L
    override fun lengthOf(head: Long): Long = head shr 1
    override fun following(previous: FugueId, first: FuguePlace): FuguePlace = FuguePlace(previous, FugueSide.Right, first.rightOrigin)
}
