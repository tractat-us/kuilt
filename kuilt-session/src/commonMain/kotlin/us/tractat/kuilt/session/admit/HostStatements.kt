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
import kotlin.time.Duration

private val logger = KotlinLogging.logger("us.tractat.kuilt.session.admit.HostStatements")

/**
 * **Host only.** Counts what a host says, so its members can tell news from an old copy of it: each
 * admission in this [run], and each notice about one. The other half is [HostStatementJudge]; the rules are
 * `docs/architecture/host-statements.md`.
 *
 * Not thread-safe: the room calls it under its own lock, where a number and the frame's place on every lane
 * are taken together. Nothing here suspends. The signing does, and is launched on [scope].
 *
 * @param run this room's own, drawn when it starts: what keeps a restarted host's admission 1 from being
 *   taken for the old one.
 * @param signBudget how long one signature may take before its notice goes unsent.
 */
internal class HostStatements(
    private val host: DeviceKey,
    private val roomId: String,
    private val run: HostRun,
    private val scope: CoroutineScope,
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

    /** Starts signing [notice], and returns it at once. */
    fun sign(notice: HostNotice): HostNotice {
        scope.launch {
            val wire = withTimeoutOrNull(signBudget) { signed(notice) }
            if (wire == null) logger.warn { "room.notice.unsigned $notice: it is not sent; the next welcome's list repairs it" }
            notice.settle(wire)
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

    /** The wire of [notice] once it is signed, or `null` when it could not be: a statement nobody signed is not sent. */
    suspend fun wireOf(notice: HostNotice): ByteArray? = withTimeoutOrNull(signBudget) { notice.outcome() }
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

    internal fun settle(signed: ByteArray?) {
        wire.complete(signed)
    }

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
