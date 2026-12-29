@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlin.uuid.ExperimentalUuidApi::class)

package us.tractat.kuilt.otel

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.StoreKey
import kotlin.time.Instant
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger("us.tractat.kuilt.otel.Author")

private val cbor = Cbor { alwaysUseByteString = true }

/**
 * The id that ids are counted under in one store, as kept beside what was counted: a log (#4768), or the spans and
 * their clock (#4769).
 *
 * [replica] is the id the exporter was given when the count began. A store that was copied to another device
 * still names the first one here, so the second does not count under the first one's [author].
 */
@Serializable
internal class StoredAuthor(val replica: ReplicaId, val author: ReplicaId) {
    fun encoded(): ByteArray = cbor.encodeToByteArray(serializer(), this)
}

/** One read of a [StoredAuthor] under a key of its own. */
internal sealed interface AuthorRead {
    /** [author] is what the key held. Without one, [undecodable] says whether the key held anything. */
    class Landed(private val author: StoredAuthor?, private val undecodable: Boolean) : AuthorRead {
        /**
         * Who goes on counting for [replica] in state that decoded, or `null` when it has to be a new author.
         *
         * Nothing stored means a build before #4768 and #4769 wrote the state, under the plain [replica]: a build that
         * uses another author stores it first.
         *
         * An author made for another replica is not used, since that device may still count under it. Nor is one that the
         * state [holds] no id of. An older build may have lost this author's state and begun its own, which leaves the
         * key behind, and the count would then start from too low.
         */
        fun authorFor(replica: ReplicaId, holds: (ReplicaId) -> Boolean): ReplicaId? = when {
            undecodable -> null
            author == null -> replica
            author.replica == replica && holds(author.author) -> author.author
            else -> null
        }
    }

    class Refused(val cause: Throwable) : AuthorRead
}

/** Read [key]. A cancellation the [store] minted is a refused read; only the caller's own propagates (#3388). */
internal suspend fun readAuthor(store: DurableStore, key: StoreKey): AuthorRead {
    val bytes = try {
        store.read(key)
    } catch (cause: Throwable) {
        currentCoroutineContext().ensureActive()
        return AuthorRead.Refused(cause)
    } ?: return AuthorRead.Landed(author = null, undecodable = false)
    return runCatchingCancellable { cbor.decodeFromByteArray(StoredAuthor.serializer(), bytes) }.fold(
        onSuccess = { AuthorRead.Landed(it, undecodable = false) },
        onFailure = { cause ->
            logger.warn(cause) { "${key.name}: does not decode; counting under a new id" }
            AuthorRead.Landed(author = null, undecodable = true)
        },
    )
}

private const val RADIX = 36

/** Digits for the start time: milliseconds since 1970 up to the year 5188. */
private const val TIME_DIGITS = 9
private const val TIME_LIMIT = 101_559_956_668_416L // 36^9

/** Random digits, 36 bits: they only have to tell apart counts that began in one millisecond, or by a wrong clock. */
private const val RANDOM_DIGITS = 7
private const val RANDOM_LIMIT = 78_364_164_096UL // 36^7

private val authorEnd = Regex("~[0-9a-z]{${TIME_DIGITS + RANDOM_DIGITS}}$")

/**
 * An id for [replica] to count under from [now] on: the given id, a `~`, the time and some random digits.
 *
 * The time counts **down**, so a later log has the lower id. An `Rga` reads the higher of two elements at one place
 * first, and every log's first record stands at the front, so a later log is read after an earlier one.
 * Two logs that begin in one millisecond sort by their random digits, so by chance. A clock that is wrong costs the
 * order too. Neither repeats an id, since the random digits do not depend on the time.
 */
internal fun freshAuthor(replica: ReplicaId, now: Instant, random: Uuid): ReplicaId {
    val left = TIME_LIMIT - 1 - now.toEpochMilliseconds().coerceIn(0L, TIME_LIMIT - 1)
    val time = left.toString(RADIX).padStart(TIME_DIGITS, '0')
    // The low 16 bits of the first half hold the fixed version number.
    val digits = random.toLongs { high, _ -> ((high.toULong() shr 16) % RANDOM_LIMIT).toString(RADIX) }.padStart(RANDOM_DIGITS, '0')
    return ReplicaId("${replica.value}~$time$digits")
}

/**
 * Whether [id] is the plain [replica] or could be a [freshAuthor] of its: one `~` and 16 digits more.
 *
 * A plain name may hold a `~` itself. `a~2` is no id of `a`, and its own are `a~2~…`. Only a plain name that is
 * `a~` and 16 such digits is taken for one of `a`'s, so use this only where counting one id too many does no harm.
 */
internal fun mayCountFor(id: ReplicaId, replica: ReplicaId): Boolean =
    id == replica || id.value.replace(authorEnd, "") == replica.value

/**
 * [sequence] with each device's records in the order its logs began, in the places that device holds.
 *
 * List order does not say which of a device's logs is the older. A device that drops its own oldest records leaves
 * the rest at the front of the list, ahead of an earlier log that dropped nothing. So a window cut in list order would
 * keep that earlier log and drop the new records. Records of one log keep their order, and so does a device
 * with one log. A log under the plain id is from before #4768, and the oldest.
 */
internal fun olderLogsFirst(sequence: List<RgaId>): List<RgaId> {
    val deviceOf = sequence.mapTo(HashSet()) { it.replicaId }.associateWith { it.value.replace(authorEnd, "") }
    if (deviceOf.values.toSet().size == deviceOf.size) return sequence
    // The plain id first, and then the highest, since the time in it counts down.
    val oldestLogFirst = compareByDescending<RgaId> { it.replicaId.value == deviceOf[it.replicaId] }
        .thenByDescending { it.replicaId }
    val left = sequence.groupBy { deviceOf[it.replicaId] }.mapValues { (_, ids) -> ids.sortedWith(oldestLogFirst).iterator() }
    return sequence.map { left.getValue(deviceOf[it.replicaId]).next() }
}
