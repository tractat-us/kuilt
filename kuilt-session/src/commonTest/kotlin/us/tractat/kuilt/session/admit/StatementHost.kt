@file:OptIn(IdentityInternalApi::class, TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.HostMemberNotice
import us.tractat.kuilt.identity.HostMemberNotice.News
import us.tractat.kuilt.identity.HostRosterEntryV2
import us.tractat.kuilt.identity.HostRun
import us.tractat.kuilt.identity.HostWelcomeV3
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.LiveAdmission
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import kotlin.random.Random

internal val statementScheme = FakeKeyScheme(Random(0))

/** The member whose judge is under test: its key, and the peer id it goes by. */
internal val watcherKey = fakeDeviceKey(100)
internal const val WATCHER = "watcher"

internal fun hello(n: Int) = ByteArray(Challenge.NONCE_SIZE) { n.toByte() }

internal fun <T> StatementCheck<T>.passed(): T = when (this) {
    is StatementCheck.Passed -> statement
    is StatementCheck.Refused -> throw AssertionError("the statement was refused: $reason")
}

/** The statement on [wire], read and then verified, as a member does it. */
internal suspend fun entryOf(wire: ByteArray): StatementCheck<HostSaid.Entry> = when (val claim = HostClaim.Entry.read(wire)) {
    is StatementCheck.Passed -> claim.statement.verified(statementScheme)
    is StatementCheck.Refused -> claim
}

internal suspend fun noticeOf(wire: ByteArray): StatementCheck<HostSaid.Notice> = when (val claim = HostClaim.Notice.read(wire)) {
    is StatementCheck.Passed -> claim.statement.verified(statementScheme)
    is StatementCheck.Refused -> claim
}

/**
 * Signs what a host in one run says, and runs each statement through its real check, as a member would.
 * It says whatever it is told to: a test decides what is true.
 */
internal class StatementHost(run: Int = 1, key: Int = 1, private val roomId: String = "room") {
    private val key = fakeDeviceKey(key)
    private val run = HostRun(ByteArray(HostRun.SIZE) { run.toByte() })

    /** The watcher answered this host's challenge for its latest `Hello`. */
    fun challenged(judge: HostStatementJudge) = judge.answered(roomId, key.id)

    fun id(admission: Long) = AdmissionId(run, admission)

    suspend fun entry(admission: Long, peer: String): HostSaid.Entry = entryOf(
        HostRosterEntryV2.sign(
            host = key,
            roomId = roomId,
            peerId = peer,
            memberKey = fakeDeviceKey(7).id,
            memberPersona = null,
            displayName = peer,
            sessionId = "session-$admission",
            deviceId = null,
            returning = false,
            previousPeerId = null,
            admission = id(admission),
            actingFor = null,
        ).wire,
    ).passed()

    suspend fun notice(admission: Long, peer: String, number: Int, news: News): HostSaid.Notice =
        noticeOf(HostMemberNotice.sign(key, roomId, id(admission), peer, number, news).wire).passed()

    /** The answer to the `Hello` that carried [nonce], seating the watcher as [own]. */
    suspend fun welcome(nonce: ByteArray, own: Long, admitted: Long, vararg live: LiveAdmission): CheckedWelcome {
        val hostNonce = hello(99)
        val challenge = Challenge.signV3(key, null, roomId, null, ProtocolVersion.SUPPORTED, ProtocolVersion.SUPPORTED, "host", WATCHER, nonce, hostNonce)
        val welcome = HostWelcomeV3.sign(
            host = key,
            roomId = roomId,
            joinerKey = watcherKey.id,
            hostPersona = null,
            joinerPersona = null,
            joinerNonce = nonce,
            hostNonce = hostNonce,
            admission = id(own),
            returnKind = null,
            previousPeerId = null,
            grant = null,
            admitted = admitted,
            live = live.toList(),
            hostDisplayName = "Host",
            hostSessionId = "host-session",
        )
        return CheckedWelcome.check(welcome.wire, challenge, watcherKey.id, null, statementScheme).passed()
    }
}

/** What a room that does as [HostVerdict] says shows of one member. */
internal data class Shown(val admission: Long, val pausedUntil: Long? = null)

/** A room's roster, kept by nothing but applying verdicts. It refuses one that makes no sense. */
internal class ShownRoster {
    private val shown = LinkedHashMap<String, Shown>()

    val members: Map<String, Shown> get() = shown.toMap()

    fun apply(verdicts: List<HostVerdict>): List<HostVerdict> {
        check(verdicts.isNotEmpty()) { "no verdict" }
        for (verdict in verdicts) {
            when (verdict) {
                is HostVerdict.Added -> check(shown.put(verdict.entry.peerId, Shown(verdict.entry.admission.number)) == null) { "$verdict, who is here" }
                is HostVerdict.Dropped -> check(shown.remove(verdict.peerId.value)?.admission == verdict.admission) { "$verdict, who is not here" }
                is HostVerdict.Paused -> change(verdict.peerId.value, verdict.untilEpochMillis)
                is HostVerdict.Unpaused -> change(verdict.peerId.value, null)
                is HostVerdict.Seated, is HostVerdict.SeatTaken, HostVerdict.Held, HostVerdict.Noted, HostVerdict.SayHelloAgain, is HostVerdict.Refused -> Unit
            }
        }
        return verdicts
    }

    private fun change(peer: String, pausedUntil: Long?) {
        shown[peer] = checkNotNull(shown[peer]) { "$peer is not here" }.copy(pausedUntil = pausedUntil)
    }
}
