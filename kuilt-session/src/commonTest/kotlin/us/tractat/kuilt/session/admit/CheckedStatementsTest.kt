@file:OptIn(IdentityInternalApi::class, TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.HostMemberNotice
import us.tractat.kuilt.identity.HostRosterEntryV2
import us.tractat.kuilt.identity.HostRun
import us.tractat.kuilt.identity.HostWelcomeV3
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.MemberGoodbye
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Only what its signer signed becomes a statement a judge will take. */
class CheckedStatementsTest {
    private val host = fakeDeviceKey(1)
    private val admission = AdmissionId(HostRun(ByteArray(HostRun.SIZE)), 1)

    /** [host]'s name, and somebody else's signature. */
    private val forger = object : DeviceKey by host {
        override suspend fun sign(message: ByteArray): ByteArray = fakeDeviceKey(2).sign(message)
    }

    private val junk = byteArrayOf(1, 2, 3)

    private suspend fun entry(by: DeviceKey) =
        HostRosterEntryV2.sign(by, "room", "ann", watcherKey.id, null, "Ann", "s", null, false, null, admission, null).wire

    private suspend fun notice(by: DeviceKey) = HostMemberNotice.sign(by, "room", admission, "ann", 1, HostMemberNotice.News.Left).wire

    private suspend fun goodbye(by: DeviceKey) = MemberGoodbye.sign(by, "room", watcherKey.id, hello(1), null).wire

    @Test
    fun v19NoForgeryWhatTheHostDidNotSignIsNoStatement() = runTest {
        val checks = mapOf(
            "entry" to HostSaid.Entry.check(entry(forger), statementScheme),
            "notice" to HostSaid.Notice.check(notice(forger), statementScheme),
            "goodbye" to CheckedGoodbye.check(goodbye(forger), statementScheme),
            "welcome" to checkWelcome(by = forger),
            "junk entry" to HostSaid.Entry.check(junk, statementScheme),
            "junk notice" to HostSaid.Notice.check(junk, statementScheme),
            "junk goodbye" to CheckedGoodbye.check(junk, statementScheme),
            "a notice as an entry" to HostSaid.Entry.check(notice(host), statementScheme),
        )
        assertAll(*checks.map { (name, check) -> { assertIs<StatementCheck.Refused>(check, name); Unit } }.toTypedArray())
    }

    @Test
    fun whatItsSignerSignedPassesWithItsSizeOnTheWire() = runTest {
        val entry = entry(host)
        val notice = notice(host)
        val checkedEntry = HostSaid.Entry.check(entry, statementScheme).passed()
        val checkedNotice = HostSaid.Notice.check(notice, statementScheme).passed()
        CheckedGoodbye.check(goodbye(host), statementScheme).passed()
        checkWelcome().passed()
        assertAll(
            { assertEquals(entry.size, checkedEntry.size) },
            { assertEquals(notice.size, checkedNotice.size) },
        )
    }

    @Test
    fun aWelcomeForAnotherExchangeIsRefused() = runTest {
        val persona = checkNotNull(PersonaId.parse("persona:z" + "1".repeat(32)))
        val checks = mapOf(
            "another host key" to checkWelcome(by = fakeDeviceKey(2)),
            "another room" to checkWelcome(roomId = "elsewhere"),
            "another host persona" to checkWelcome(hostPersona = persona),
            "another joiner" to checkWelcome(joiner = fakeDeviceKey(3).id),
            "another joiner persona" to checkWelcome(joinerPersona = persona),
            "another Hello" to checkWelcome(joinerNonce = hello(3)),
            "another challenge" to checkWelcome(hostNonce = hello(3)),
        )
        assertAll(*checks.map { (name, check) -> { assertIs<StatementCheck.Refused>(check, name); Unit } }.toTypedArray())
    }

    /** A `Welcome` signed [by] a host, checked against [host]'s challenge to the watcher. */
    private suspend fun checkWelcome(
        by: DeviceKey = host,
        roomId: String = "room",
        hostPersona: PersonaId? = null,
        joiner: DidKey = watcherKey.id,
        joinerPersona: PersonaId? = null,
        joinerNonce: ByteArray = hello(1),
        hostNonce: ByteArray = hello(2),
    ): StatementCheck<CheckedWelcome> {
        val challenge = Challenge.signV2(host, null, "room", null, "host", WATCHER, hello(1), hello(2))
        val welcome = HostWelcomeV3.sign(
            by, roomId, joiner, hostPersona, joinerPersona, joinerNonce, hostNonce, admission, null, null, null, 1, emptyList(), "Host", "s",
        )
        return CheckedWelcome.check(welcome.wire, challenge, watcherKey.id, null, statementScheme)
    }
}
