@file:OptIn(IdentityInternalApi::class, TestOnlyKeyScheme::class)

package us.tractat.kuilt.session.admit

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.AdmissionId
import us.tractat.kuilt.identity.DeviceKey
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.HostRun
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.MemberGoodbye
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDeviceKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The host's rule for a `Goodbye`: `docs/architecture/host-statements.md` § *How a member judges*, at its end. */
class SeatedExchangeTest {
    private val host = fakeDeviceKey(1).id
    private val ann = fakeDeviceKey(2)
    private val seat = admission(run = 1, number = 4)

    private fun admission(run: Int, number: Long) = AdmissionId(HostRun(ByteArray(HostRun.SIZE) { run.toByte() }), number)

    /** Ann's seat, given by the exchange of `hello(2)`. */
    private fun seated(open: ByteArray? = null) = SeatedExchange("room", host, ann.id, seat, gaveSeat = hello(2), open = open)

    private suspend fun goodbye(
        after: Int,
        by: DeviceKey = ann,
        roomId: String = "room",
        to: DidKey = host,
        admission: AdmissionId? = seat,
    ) = CheckedGoodbye.check(MemberGoodbye.sign(by, roomId, to, hello(after), admission).wire, statementScheme).passed()

    @Test
    fun oneSaidAfterTheExchangeThatGaveTheSeatEndsIt() = runTest {
        val named = goodbye(after = 2)
        // Ann left before the Welcome told it which admission it has.
        val unnamed = goodbye(after = 2, admission = null)
        assertAll(
            { assertEquals<GoodbyeVerdict>(GoodbyeVerdict.Left(endsOpenExchange = false), seated().judge(named)) },
            { assertEquals<GoodbyeVerdict>(GoodbyeVerdict.Left(endsOpenExchange = false), seated().judge(unnamed)) },
        )
    }

    @Test
    fun oneHeldBackUntilItsMemberIsBackInTheSameSeatIsRefused() = runTest {
        val old = goodbye(after = 1)
        assertAll(
            { assertIs<GoodbyeVerdict.Refused>(seated().judge(old)) },
            { assertIs<GoodbyeVerdict.Refused>(seated(open = hello(3)).judge(old)) },
        )
    }

    @Test
    fun oneSaidDuringAnOpenExchangeEndsThatToo() = runTest {
        val said = goodbye(after = 3)
        assertAll(
            { assertEquals<GoodbyeVerdict>(GoodbyeVerdict.Left(endsOpenExchange = true), seated(open = hello(3)).judge(said)) },
            { assertIs<GoodbyeVerdict.Refused>(seated().judge(said), "with no such exchange open, it names nothing") },
        )
    }

    @Test
    fun oneSaidBeforeTheOpenExchangeEndsTheSeatAndNotTheExchange() = runTest {
        assertEquals<GoodbyeVerdict>(GoodbyeVerdict.Left(endsOpenExchange = false), seated(open = hello(3)).judge(goodbye(after = 2)))
    }

    @Test
    fun oneAboutAnotherSeatIsRefused() = runTest {
        val others = mapOf(
            "another key" to goodbye(after = 2, by = fakeDeviceKey(3)),
            "another room" to goodbye(after = 2, roomId = "elsewhere"),
            "another host" to goodbye(after = 2, to = fakeDeviceKey(3).id),
            "another admission" to goodbye(after = 2, admission = admission(run = 1, number = 3)),
            "another run" to goodbye(after = 2, admission = admission(run = 2, number = 4)),
        )
        assertAll(*others.map { (name, said) -> { assertIs<GoodbyeVerdict.Refused>(seated().judge(said), name); Unit } }.toTypedArray())
    }
}
