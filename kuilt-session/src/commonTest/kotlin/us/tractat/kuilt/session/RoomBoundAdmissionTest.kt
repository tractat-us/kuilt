@file:OptIn(
    us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class,
    us.tractat.kuilt.identity.IdentityInternalApi::class,
)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.identity.Challenge
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.ProtocolVersion
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A2 (#1172): admission is bound to room identity. A host admits a joiner only when the
 * joiner's [AdmitMessage.Hello.targetRoom] agrees with the host's own
 * [Pattern.roomKey] — or names no room at all (permissive).
 *
 * The gate is fully exercised with a **single host** per [InMemoryLoom]: the joiner
 * broadcasts its Hello on the flat mesh, the host receives it, and the gate accepts or
 * rejects based on the target. (Raw multi-room on one `InMemoryLoom` is forbidden by the
 * #1184 second-`host()` guard; multi-room *isolation* on a shared substrate is proven
 * separately by `MultiRoomIsolationTest` over `InMemoryRoomFabric` — not duplicated here.)
 */
class RoomBoundAdmissionTest {
    /** The number the next fake device gets: every store made in a test is a new device, so no two
     * rooms share a key unless a test hands one store to both. */
    private var nextDevice = 0

    private fun factory(loom: InMemoryLoom, scope: CoroutineScope) =
        SeamRoomFactory(loom, scope, clock = { kotlin.time.Instant.fromEpochMilliseconds(0L) }, deviceKeyStore = fakeKeyStore(nextDevice++), actAs = { ActAs.Device }, deviceId = { "test-device" })

    /**
     * Match → admitted. A joiner whose target room equals the host's [Pattern.roomKey]
     * completes the handshake normally.
     */
    @Test
    fun `joiner whose target room matches the host is admitted`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope)
                .host(Pattern("HostA", roomKey = "room-A"), memberName = "HostA", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

            val joiner = factory(loom, backgroundScope)
                .join(InMemoryTag("Bob", roomKey = "room-A"), memberName = "Bob")

            val hostRoster = host.roster.first { it.size == 1 }
            val joinerRoster = joiner.roster.first { it.isNotEmpty() }

            assertAll(
                { assertEquals("Bob", hostRoster.single().identity.displayName) },
                { assertEquals("HostA", joinerRoster.single().identity.displayName) },
            )

            joiner.leave()
            host.leave()
        }

    /**
     * The #1172 property, proven with one host: a joiner whose target room differs from the
     * host's own key is **not** admitted — the host roster stays empty and the joiner observes
     * a loud [AdmitMessage.Reject] (`"room-mismatch: …"`), never a silent drop (a silent drop
     * reproduces the #1172-adjacent hang). One host suffices: the mismatched Hello reaches the
     * host on the flat mesh and the gate rejects it.
     */
    @Test
    fun `joiner whose target room mismatches the host is rejected`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostA", roomKey = "room-A"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

            // Drive the joiner at the wire level so the Reject is directly observable.
            val joinerSeam = loom.join(InMemoryTag("Bob", roomKey = "room-B"))
            joinerSeam.broadcast(
                AdmitMessage.encode(
                    // A complete current Hello, so it clears the protocol gate and the v3 key check,
                    // which run first (#1994, #3210): the subject here is the room gate.
                    currentHello(displayName = "Bob", sessionId = "session-bob", targetRoom = "room-B"),
                ),
            )

            val reply = joinerSeam.incoming.first { AdmitMessage.decode(it.toByteArray()) is AdmitMessage.Reject }
            val reject = AdmitMessage.decode(reply.toByteArray()) as AdmitMessage.Reject

            // Let any errant admit land before asserting the host roster stayed empty.
            delay(100)

            assertAll(
                {
                    assertTrue(
                        reject.reason.startsWith("room-mismatch"),
                        "expected a room-mismatch Reject, got: ${reject.reason}",
                    )
                },
                { assertEquals(emptySet(), host.roster.value, "host must not admit a mismatched-room joiner") },
            )

            joinerSeam.close()
            host.leave()
        }

    /**
     * Permissive-null policy (pinned so it can't silently flip). A joiner that names no
     * target room (`InMemoryTag.roomKey == null`, the default for every existing fabric)
     * is admitted — the transport is trusted to have bound the room.
     */
    @Test
    fun `joiner with null target room is admitted`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope)
                .host(Pattern("Alice", roomKey = "room-A"), memberName = "Alice", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

            // roomKey defaults null
            val joiner = factory(loom, backgroundScope)
                .join(InMemoryTag("Bob"), memberName = "Bob")

            val hostRoster = host.roster.first { it.size == 1 }
            val joinerRoster = joiner.roster.first { it.isNotEmpty() }

            assertAll(
                { assertEquals("Bob", hostRoster.single().identity.displayName) },
                { assertEquals("Alice", joinerRoster.single().identity.displayName) },
            )

            joiner.leave()
            host.leave()
        }

    // ── F4 against a host with no room key (#4086) ────────────────────────────

    /**
     * #4086: a host with no room key has nothing to check a Hello's target against, so it signs no
     * target, whatever the Hello named. Before the fix it echoed the joiner's target unchecked, and a
     * joiner that asked for room A took that as the host vouching for room A (ProVerif F4 void).
     */
    @Test
    fun `a host with no room key signs no target whatever the Hello named`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostB"), admission = open())

            val challenge = challengeFor(loom, targetRoom = "room-A")

            assertAll(
                { assertEquals(2, challenge.version, "rig: a current Hello gets the version-2 challenge, which carries a target") },
                { assertEquals(null, challenge.targetRoom, "a host with no room key must not vouch for the room the Hello named") },
            )
            host.leave()
        }

    /** The control for the test above: a host whose room key the target matches signs that target. */
    @Test
    fun `a host with a room key signs the target it checked`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostA", roomKey = "room-A"), admission = open())

            val challenge = challengeFor(loom, targetRoom = "room-A")

            assertAll(
                { assertEquals(2, challenge.version, "rig: a version-2 challenge") },
                { assertEquals("room-A", challenge.targetRoom, "the host signs the target it checked against its own room") },
            )
            host.leave()
        }

    /**
     * The #4086 scenario end to end: a joiner asks for room A, and its Hello reaches an honest host of
     * another session that has no room key. The host signs no target, so the joiner refuses its
     * challenge and is never admitted: it times out, and neither roster holds the other.
     */
    @Test
    fun `a joiner that named a room is not admitted by a host with no room key`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostB"), memberName = "HostB", admission = open())

            val joiner = factory(loom, backgroundScope).join(InMemoryTag("Bob", roomKey = "room-A"), memberName = "Bob")

            val failed = withTimeoutOrNull(SeamRoomFactory.DEFAULT_ADMIT_TIMEOUT + 5.seconds) {
                joiner.events.first { it is MembershipEvent.AdmissionFailed }
            }

            assertAll(
                { assertEquals(AdmissionFailure.TimedOut, (failed as? MembershipEvent.AdmissionFailed)?.reason, "the joiner refuses the challenge and times out, got $failed") },
                { assertEquals(emptySet(), host.roster.value, "the host admitted nobody") },
                { assertEquals(emptySet(), joiner.roster.value, "the joiner is in no room") },
            )
            host.leave()
        }

    private fun open() = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache())

    /** Sends a current Hello naming [targetRoom] from a bare seam on [loom], and decodes the challenge it draws. */
    private suspend fun challengeFor(loom: InMemoryLoom, targetRoom: String): Challenge {
        val joinerSeam = loom.join(InMemoryTag("Bob", roomKey = targetRoom))
        joinerSeam.broadcast(AdmitMessage.encode(currentHello(displayName = "Bob", targetRoom = targetRoom)))
        val frame = joinerSeam.incoming.first { AdmitMessage.decode(it.toByteArray()) is AdmitMessage.Challenge }
        val statement = (AdmitMessage.decode(frame.toByteArray()) as AdmitMessage.Challenge).statement
        joinerSeam.close()
        return checkNotNull(Challenge.decode(statement)) { "the host's challenge decodes" }
    }
}
