@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.identity.PersonaId
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Instant

/**
 * What a [MembershipEvent] prints as. The room logs every event it emits by its string form, at INFO,
 * on every device in the room, and an app may send that log on. So the text says which seat an event
 * is about and never who sits in it (#4566).
 *
 * The whole text of each variant is pinned, not only the absence of the values, so a field added to a
 * variant reds here and is read before it ships. `RoomEventLogRedactionTest` (JVM) checks that
 * [membershipEventTexts] misses no variant, and reads the line a real room logs. A runbook matches on
 * the `Partitioned(…)` and `WindowOpened(…)` text, so do not change either to fix a red.
 */
class MembershipEventTextTest {
    @Test
    fun everyVariantPrintsExactlyThis() = assertAll(
        *membershipEventTexts().map { (event, text) -> { assertEquals(text, event.toString()) } }.toTypedArray(),
    )

    @Test
    fun aMemberSaysWhichFieldsItHasAndNotWhatTheyHold() {
        val bare = Member(
            id = PeerId("seat-b"),
            identity = MemberIdentity(displayName = NAME, sessionId = SESSION),
            key = KEY,
            liveness = Liveness.Partitioned(since = AT, windowExpiresAt = LATER),
        )
        assertAll(
            { assertEquals("MemberIdentity(deviceId=none)", bare.identity.toString()) },
            { assertEquals("MemberIdentity(deviceId=set)", fullMember().identity.toString()) },
            {
                assertEquals(
                    "Member(id=PeerId(value=seat-b), identity=MemberIdentity(deviceId=none), " +
                        "liveness=Partitioned(since=1970-01-01T00:00:01Z, windowExpiresAt=1970-01-01T00:00:31Z), " +
                        "principal=none, persona=none, actingFor=none)",
                    bare.toString(),
                )
            },
        )
    }

    @Test
    fun noVariantPrintsAValueThatNamesAPlayer() {
        val member = fullMember()
        val naming = listOf(NAME, SESSION, DEVICE, KEY.value, PRINCIPAL, PERSONA.value, PERSON.value)
        val texts = membershipEventTexts().map { (event, _) -> event.toString() } + member.toString() + member.identity.toString()
        assertAll(
            *naming.map { value -> { assertFalse(texts.any { value in it }, "$value is in ${texts.filter { value in it }}") } }.toTypedArray(),
        )
    }
}

private const val NAME = "Bob-the-display-name"
private const val SESSION = "bobs-session"
private const val DEVICE = "bobs-device"
private const val PRINCIPAL = "bobs-account"
private val KEY = fakeDidKey(7)
private val PERSONA = checkNotNull(PersonaId.parse("persona:z" + "1".repeat(32)))
private val PERSON = checkNotNull(PersonaId.parse("persona:z" + "1".repeat(31) + "2"))
private val AT = Instant.fromEpochSeconds(1)
private val LATER = Instant.fromEpochSeconds(31)

/** A member with every field set, each to a value no other field holds. */
private fun fullMember() = Member(
    id = PeerId("seat-b"),
    identity = MemberIdentity(displayName = NAME, sessionId = SESSION, deviceId = DEVICE),
    key = KEY,
    liveness = Liveness.Connected,
    principal = Principal(PRINCIPAL),
    persona = PERSONA,
    actingFor = PERSON,
)

/** At least one event of every [MembershipEvent] variant, with the exact text it prints as. */
internal fun membershipEventTexts(): List<Pair<MembershipEvent, String>> {
    val seat = PeerId("seat-b")
    val joined = "member=Member(id=PeerId(value=seat-b), identity=MemberIdentity(deviceId=set), liveness=Connected, " +
        "principal=attested, persona=set, actingFor=set)"
    val at = "at=1970-01-01T00:00:01Z"
    return listOf(
        MembershipEvent.Joined(fullMember()) to "Joined($joined, returning=null)",
        MembershipEvent.Joined(fullMember(), ReturningMark(PeerId("seat-a"))) to
            "Joined($joined, returning=ReturningMark(previousId=PeerId(value=seat-a)))",
        MembershipEvent.Left(seat, LeaveReason.Normal) to "Left(peerId=PeerId(value=seat-b), reason=Normal)",
        MembershipEvent.Partitioned(seat, AT, ReconnectReason.LinkTimeout, FabricAvailability.Available) to
            "Partitioned(peerId=PeerId(value=seat-b), $at, reason=LinkTimeout, localFabric=Available)",
        MembershipEvent.Partitioned(seat, AT, ReconnectReason.TransportClosed, FabricAvailability.Unavailable("wifi off")) to
            "Partitioned(peerId=PeerId(value=seat-b), $at, reason=TransportClosed, localFabric=Unavailable(reason=wifi off))",
        MembershipEvent.Recovered(seat, AT) to "Recovered(peerId=PeerId(value=seat-b), $at)",
        MembershipEvent.WindowOpened(seat, LATER) to "WindowOpened(peerId=PeerId(value=seat-b), expiresAt=1970-01-01T00:00:31Z)",
        MembershipEvent.Resumed(seat) to "Resumed(peerId=PeerId(value=seat-b))",
        MembershipEvent.Readmitted(seat) to "Readmitted(peerId=PeerId(value=seat-b))",
        MembershipEvent.HostLost(AT, FailureReason.WindowExpired, FabricAvailability.Available) to
            "HostLost($at, reason=WindowExpired, localFabric=Available)",
        MembershipEvent.LocalFabricLost(AT, "wifi off") to "LocalFabricLost($at, reason=wifi off)",
        MembershipEvent.LocalFabricRestored(AT) to "LocalFabricRestored($at)",
        MembershipEvent.AdmissionFailed(AdmissionFailure.TimedOut, AT) to "AdmissionFailed(reason=TimedOut, $at)",
    )
}
