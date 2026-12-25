@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.HostMemberNotice
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.HostRun
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.session.LeaveReason
import us.tractat.kuilt.session.RoomLock
import kotlin.time.Duration

private val logger = KotlinLogging.logger("us.tractat.kuilt.session.admit.HostStatements")

/**
 * **Host only.** Counts what a host says, so its members can tell news from an old copy of it: each
 * admission in this [run], and each notice about one. The other half is [HostStatementJudge]; the rules are
 * `docs/architecture/host-statements.md`.
 *
 * Not thread-safe: the room calls it under its own lock, where a number and the frame's place on every lane
 * are taken together. Only the signing suspends. It is launched on [scope] once the lock is let go: a signer is
 * the app's code, and on an unconfined scope a launch would run it on the spot.
 *
 * @param run this room's own, drawn when it starts: what keeps a restarted host's admission 1 from being
 *   taken for the old one.
 * @param lock the room's.
 * @param signBudget how long one signature may take before its notice goes unsent.
 */
internal class HostStatements(
    private val host: DeviceKey,
    private val roomId: String,
    private val run: HostRun,
    private val scope: CoroutineScope,
    private val lock: RoomLock,
    private val signBudget: Duration,
) {
    /** How many admissions there have been. */
    var admitted: Long = 0
        private set

    /** The next admission. */
    fun admit(): NumberedAdmission = NumberedAdmission(AdmissionId(run, ++admitted))

    /** The next notice about [admission], which sits under [peerId]. Not signed until [sign]. */
    fun notice(admission: NumberedAdmission, peerId: PeerId, news: News): HostNotice =
        HostNotice(admission.id, peerId, admission.nextNotice(), news).also { admission.lastNotice = it }

    /** The notice after [old], about the same admission: its seat has passed on again, to [by]. */
    fun supersededAgain(old: HostNotice, by: PeerId): HostNotice =
        sign(HostNotice(old.admission, old.peerId, old.number + 1, News.Superseded(by.value)))

    /** Signs [notice] once the caller has let the room's lock go, and returns it at once. */
    fun sign(notice: HostNotice): HostNotice {
        lock.afterRelease {
            scope.launch { settle(notice, withTimeoutOrNull(signBudget) { signed(notice) }) }
        }
        return notice
    }

    private suspend fun signed(notice: HostNotice): ByteArray? = try {
        HostMemberNotice.sign(host, roomId, notice.admission, notice.peerId.value, notice.number, notice.news).wire
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        logger.warn(failure) { "room.notice.sign-failed $notice" }
        null
    }

    /**
     * The wire of [notice] once it is signed, or `null` when it could not be: a statement nobody signed is not
     * sent.
     *
     * Whoever has waited [signBudget] in vain settles it as unsigned for everybody, whatever the signer still
     * does. So no member is told of a change that another is not, because its own wait began later.
     */
    suspend fun wireOf(notice: HostNotice): ByteArray? {
        val done = withTimeoutOrNull(signBudget) {
            notice.outcome()
            true
        }
        if (done == null) settle(notice, null)
        return notice.outcome()
    }

    private fun settle(notice: HostNotice, wire: ByteArray?) {
        if (notice.settle(wire) && wire == null) logger.warn { "room.notice.unsigned $notice: it is not sent; the next welcome's list repairs it" }
    }
}

/** One admission as its host counts it: which one it is, and how many notices there have been about it. */
internal class NumberedAdmission(val id: AdmissionId) {
    /** The latest notice, or `null` before the first. */
    var lastNotice: HostNotice? = null
        internal set

    /** The number of [lastNotice], 0 for none: what a welcome lists. */
    val notices: Int get() = lastNotice?.number ?: 0

    internal fun nextNotice(): Int = notices + 1
}

/** One thing a host has to say about an admission, and its signature once there is one. */
internal class HostNotice(val admission: AdmissionId, val peerId: PeerId, val number: Int, val news: News) {
    private val wire = CompletableDeferred<ByteArray?>()

    /** Settles this for everybody who waits for it, and says whether nobody had yet. */
    internal fun settle(signed: ByteArray?): Boolean = wire.complete(signed)

    internal suspend fun outcome(): ByteArray? = wire.await()

    override fun toString(): String = "peer=${peerId.value} admission=${admission.number} notice=$number news=$news"
}

/** What a host tells the others of a seat that ended for [this]. */
internal fun LeaveReason.asNews(): News = when (this) {
    is LeaveReason.PartitionExpired -> News.Expired
    is LeaveReason.Superseded -> News.Superseded(by.value)
    // A member that only this host could not keep: to the others it is simply gone.
    is LeaveReason.Normal, is LeaveReason.Error, is LeaveReason.Unobserved -> News.Left
}
