@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.HostMemberNotice
import us.tractat.kuilt.identity.HostRosterEntryV2
import us.tractat.kuilt.identity.HostWelcomeV3
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.KeyScheme
import us.tractat.kuilt.identity.MemberGoodbye
import us.tractat.kuilt.identity.PersonaId

/**
 * What one check of a statement's bytes came to: the statement, or why there is none. How much was checked is
 * what [T] says: a [HostClaim] has only been read, and any other has had its signature checked.
 */
internal sealed interface StatementCheck<out T> {
    /** It holds, as far as [T] was checked. */
    class Passed<out T>(val statement: T) : StatementCheck<T>

    /** Not a statement to act on, for [reason]. */
    class Refused(val reason: String) : StatementCheck<Nothing>
}

/**
 * What a frame claims its host said about one member: read, with no signature checked. So it can be a reason
 * to refuse the frame, before the cost of a signature check ([HostStatementJudge.whyNot]), and never a reason
 * to act on it. [verified] makes it a [HostSaid].
 */
internal sealed interface HostClaim {
    val roomId: String
    val hostKey: DidKey
    val admission: AdmissionId

    /** How many bytes it was on the wire. */
    val size: Int

    /** @throws IllegalStateException when [scheme] cannot run on this platform at all. */
    suspend fun verified(scheme: KeyScheme): StatementCheck<HostSaid>

    /** That somebody is a member. */
    class Entry private constructor(val entry: HostRosterEntryV2, override val size: Int) : HostClaim {
        override val roomId: String get() = entry.roomId
        override val hostKey: DidKey get() = entry.hostKey
        override val admission: AdmissionId get() = entry.admission

        override suspend fun verified(scheme: KeyScheme): StatementCheck<HostSaid.Entry> = HostSaid.Entry.check(this, scheme)

        companion object {
            fun read(wire: ByteArray): StatementCheck<Entry> =
                HostRosterEntryV2.decode(wire)?.let { StatementCheck.Passed(Entry(it, wire.size)) }
                    ?: StatementCheck.Refused("the roster entry does not decode")
        }
    }

    /** That something happened to a member. */
    class Notice private constructor(val notice: HostMemberNotice, override val size: Int) : HostClaim {
        override val roomId: String get() = notice.roomId
        override val hostKey: DidKey get() = notice.hostKey
        override val admission: AdmissionId get() = notice.admission

        override suspend fun verified(scheme: KeyScheme): StatementCheck<HostSaid.Notice> = HostSaid.Notice.check(this, scheme)

        companion object {
            fun read(wire: ByteArray): StatementCheck<Notice> =
                HostMemberNotice.decode(wire)?.let { StatementCheck.Passed(Notice(it, wire.size)) }
                    ?: StatementCheck.Refused("the notice does not decode")
        }
    }
}

/**
 * What a host said about one member, with its signature checked.
 *
 * This is the only form [HostStatementJudge] takes, so an unsigned claim cannot reach it. [Entry] and
 * [Notice] have private constructors, and the one caller of each is its own `check`, which verifies
 * first. A new subtype would not compile past the judge's exhaustive `when`s.
 *
 * The signature is by the key the statement names as its host's, which can be anybody's. Whether that
 * is this member's host is the judge's to say, and it says so of every statement.
 */
internal sealed interface HostSaid {
    /** What was read, which the signature now stands behind. */
    val claim: HostClaim

    /** Somebody is a member. */
    class Entry private constructor(override val claim: HostClaim.Entry) : HostSaid {
        companion object {
            /** @throws IllegalStateException when [scheme] cannot run on this platform at all. */
            suspend fun check(claim: HostClaim.Entry, scheme: KeyScheme): StatementCheck<Entry> {
                if (!claim.entry.isSignedByHost(scheme)) return StatementCheck.Refused("the host key the roster entry names did not sign it")
                return StatementCheck.Passed(Entry(claim))
            }
        }
    }

    /** Something happened to a member. */
    class Notice private constructor(override val claim: HostClaim.Notice) : HostSaid {
        companion object {
            /** @throws IllegalStateException when [scheme] cannot run on this platform at all. */
            suspend fun check(claim: HostClaim.Notice, scheme: KeyScheme): StatementCheck<Notice> {
                if (!claim.notice.isSignedByHost(scheme)) return StatementCheck.Refused("the host key the notice names did not sign it")
                return StatementCheck.Passed(Notice(claim))
            }
        }
    }
}

/**
 * A direct `Welcome` its host signed for the exchange this member took part in. The private constructor's
 * one caller is [check].
 *
 * A signature alone would say too little here, since anyone can sign a `Welcome` with a key of their own.
 * So the check also holds it to the challenge this member answered, which is what proved the host's key.
 *
 * It reads the signed bytes and nothing else. What travels beside them on the frame, the pass and the host's
 * persona statements, is for the caller to check, as [KeyAdmission.checkWelcome] does.
 */
internal class CheckedWelcome private constructor(val welcome: HostWelcomeV3) {
    companion object {
        /**
         * Checks [wire] against [challenge], the one this member answered as [joiner], acting for
         * [joinerPersona].
         *
         * @throws IllegalStateException when [scheme] cannot run on this platform at all.
         */
        suspend fun check(
            wire: ByteArray,
            challenge: Challenge,
            joiner: DidKey,
            joinerPersona: PersonaId?,
            scheme: KeyScheme,
        ): StatementCheck<CheckedWelcome> {
            val welcome = HostWelcomeV3.decode(wire) ?: return StatementCheck.Refused("the welcome does not decode")
            val fault = when {
                welcome.hostKey != challenge.hostKey -> "it names another host key than the challenge"
                welcome.roomId != challenge.roomId -> "it names another room than the challenge"
                welcome.hostPersona != challenge.hostPersona -> "it names another host persona than the challenge"
                welcome.joinerKey != joiner -> "it admits another key"
                welcome.joinerPersona != joinerPersona -> "it admits another persona"
                !welcome.joinerNonce.contentEquals(challenge.joinerNonce) -> "it answers another Hello"
                !welcome.hostNonce.contentEquals(challenge.hostNonce) -> "it names another challenge"
                else -> null
            }
            if (fault != null) return StatementCheck.Refused(fault)
            if (!welcome.isSignedByHost(scheme)) return StatementCheck.Refused("the challenge key did not sign it")
            return StatementCheck.Passed(CheckedWelcome(welcome))
        }
    }
}

/**
 * A `Goodbye` signed by the member it names: the only form [SeatedExchange.judge] takes. The private
 * constructor's one caller is [check].
 */
internal class CheckedGoodbye private constructor(val goodbye: MemberGoodbye) {
    companion object {
        /** @throws IllegalStateException when [scheme] cannot run on this platform at all. */
        suspend fun check(wire: ByteArray, scheme: KeyScheme): StatementCheck<CheckedGoodbye> {
            val goodbye = MemberGoodbye.decode(wire) ?: return StatementCheck.Refused("the goodbye does not decode")
            if (!goodbye.isSignedByMember(scheme)) return StatementCheck.Refused("the member key the goodbye names did not sign it")
            return StatementCheck.Passed(CheckedGoodbye(goodbye))
        }
    }
}
