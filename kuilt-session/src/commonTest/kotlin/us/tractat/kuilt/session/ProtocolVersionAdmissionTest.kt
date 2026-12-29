@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import kotlin.time.Duration.Companion.seconds
import us.tractat.kuilt.identity.RevocationList
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.identity.test.fakePersonaCache
import us.tractat.kuilt.session.admit.AdmissionPolicy
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.session.admit.HelloWireForm
import us.tractat.kuilt.session.admit.HostAdmission
import us.tractat.kuilt.session.admit.ProtocolVersion
import us.tractat.kuilt.session.admit.RejectCode
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// not wire vectors: frames of builds from before the floor, which this one refuses

/**
 * Protocol-version negotiation in the admit handshake (#1569). A host compares a joiner's
 * declared range, [AdmitMessage.Hello.versions], against its own ([ProtocolVersion.SUPPORTED])
 * and, on a mismatch, rejects at admit time with [RejectCode.ProtocolMismatch] — terminal, so the
 * joiner surfaces it through [AdmissionFailure.Rejected] and stops rather than retrying a version
 * it can never speak.
 *
 * The gate is exercised with a **single host** per [InMemoryLoom], exactly as
 * [RoomBoundAdmissionTest] does for the room-key gate: the joiner broadcasts its `Hello` on the
 * flat mesh, the host receives it, and the gate accepts or rejects on the declared version.
 */
class ProtocolVersionAdmissionTest {
    /** The number the next fake device gets: every store made in a test is a new device, so no two
     * rooms share a key unless a test hands one store to both. */
    private var nextDevice = 0

    private fun factory(loom: InMemoryLoom, scope: CoroutineScope) =
        SeamRoomFactory(loom, scope, clock = { kotlin.time.Instant.fromEpochMilliseconds(0L) }, deviceKeyStore = fakeKeyStore(nextDevice++), actAs = { ActAs.Device }, deviceId = { "test-device" })

    /**
     * The #1569 property: a joiner declaring a protocol version outside the host's supported range
     * is **not** admitted — the host roster stays empty and the joiner observes a loud
     * [AdmitMessage.Reject] carrying [RejectCode.ProtocolMismatch], never a silent drop.
     */
    @OptIn(HelloWireForm::class)
    @Test
    fun `joiner on an unsupported protocol version is rejected with ProtocolMismatch`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostA"), admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

            // Drive the joiner at the wire level so the Reject is directly observable, announcing a
            // version far beyond anything this build supports.
            val joinerSeam = loom.join(InMemoryTag("Bob"))
            joinerSeam.broadcast(
                AdmitMessage.encode(
                    AdmitMessage.Hello(
                        displayName = "Bob",
                        sessionId = "session-bob",
                        protocolVersion = ProtocolVersion.CURRENT + 999,
                        oldestVersion = ProtocolVersion.CURRENT + 999,
                    ),
                ),
            )

            val reply = joinerSeam.incoming.first { AdmitMessage.decode(it.toByteArray()) is AdmitMessage.Reject }
            val reject = AdmitMessage.decode(reply.toByteArray()) as AdmitMessage.Reject

            // Let any errant admit land before asserting the host roster stayed empty.
            delay(100)

            assertAll(
                { assertEquals(RejectCode.ProtocolMismatch, reject.code, "expected a protocol-mismatch code") },
                { assertTrue(!reject.code.retryable, "a protocol mismatch is terminal, not retryable") },
                { assertEquals(emptySet(), host.roster.value, "host must not admit an unsupported-version joiner") },
            )

            joinerSeam.close()
            host.leave()
        }

    /**
     * The #1994 inversion of the old permissive-null policy. A joiner whose `Hello` carries **no**
     * version predates #1569 and is therefore *definitionally* incapable of relaying between spokes
     * of a star fabric, so it is now **refused** with a terminal [RejectCode.ProtocolMismatch]
     * rather than admitted as legacy — leaving `null` permissive would re-admit exactly the
     * population the v2 bump exists to exclude.
     *
     * This test previously pinned the opposite ("a version-less hello must admit"). It is inverted
     * rather than deleted so the policy flip stays visible and cannot silently flip back.
     */
    @OptIn(HelloWireForm::class)
    @Test
    fun `version-less joiner is refused since protocol version 2`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostA"), memberName = "HostA", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

            val legacySeam = loom.join(InMemoryTag("Bob"))
            legacySeam.broadcast(
                AdmitMessage.encode(
                    // protocolVersion defaults to null — the legacy, version-less form.
                    AdmitMessage.Hello(displayName = "Bob", sessionId = "session-bob"),
                ),
            )

            val reply = legacySeam.incoming.first { AdmitMessage.decode(it.toByteArray()) is AdmitMessage.Reject }
            val reject = AdmitMessage.decode(reply.toByteArray()) as AdmitMessage.Reject

            // Positive control: the same host admits a joiner that DOES declare the current version,
            // so the roster assertion below is attributable to the gate and not to an inert host.
            val currentSeam = loom.join(InMemoryTag("Carol"))
            currentSeam.helloAndProve(currentHello("Carol"))
            val admitted = host.roster.first { it.size == 1 }

            assertAll(
                { assertEquals(RejectCode.ProtocolMismatch, reject.code, "a version-less hello must be refused") },
                { assertTrue(!reject.code.retryable, "a protocol mismatch is terminal, not retryable") },
                {
                    assertEquals(
                        "Carol",
                        admitted.single().identity.displayName,
                        "only the version-declaring joiner is admitted",
                    )
                },
            )

            legacySeam.close()
            currentSeam.close()
            host.leave()
        }

    /**
     * The version alone gets a Hello refused (#2117). This frame carries a key and a nonce and no
     * version key at all, so nothing else is missing: a decoder that filled the gap with the current
     * version would have the host challenge this joiner. It is raw bytes, since this build's encoder
     * would follow such a change and hide it.
     */
    @Test
    fun `a frame with a key and a nonce but no version is refused`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostA"), memberName = "HostA", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            val frame = (
                "619f6568656c6c6fbf6b646973706c61794e616d65634164616973657373696f6e496463732d31636b657978396469643a6b" +
                    "65793a7a446e616557646d794b465a72686176384b6664667659366f4c6147677072564b594654366864726e454d34315169" +
                    "357a6b6a6f696e65724e6f6e636550000102030405060708090a0b0c0d0e0fffff"
                ).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            val hello = AdmitMessage.decode(frame) as AdmitMessage.Hello

            val joiner = loom.join(InMemoryTag("Ada"))
            joiner.broadcast(frame)
            val reject = withTimeoutOrNull(5.seconds) { firstReject(joiner) }

            assertAll(
                { assertEquals(TEST_KEY_A, hello.key, "rig: the frame names a key") },
                { assertEquals(AdmitMessage.Hello.JOINER_NONCE_SIZE, hello.joinerNonce?.size, "rig: and a nonce") },
                { assertEquals(RejectCode.ProtocolMismatch, reject?.code, "refused for its missing version") },
                { assertEquals(emptySet(), host.roster.value) },
            )
            joiner.close()
            host.leave()
        }

    /**
     * A v2 joiner, sending the bytes a v2 build sends (a version of 2, no key, no nonce), is told
     * [RejectCode.ProtocolMismatch] (#3210). It is not dropped: the Hello still decodes, because the
     * key and nonce are optional on the wire, so the gate reads its version and answers. Were either
     * field required, the decode would fail, the host would say nothing, and the wait below would
     * time out.
     *
     * The frame is [GOLDEN_V2_HELLO_HEX], captured from the v2 encoder, not a Hello this build
     * encodes: a v2 peer does not run this build's encoder, and an encoder change (one that writes
     * an explicit null, say) would otherwise change the sender along with the receiver.
     */
    @Test
    fun `a v2 joiner is refused with ProtocolMismatch`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostA"), memberName = "HostA", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

            val v2Seam = loom.join(InMemoryTag("Bob"))
            v2Seam.broadcast(GOLDEN_V2_HELLO_HEX.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
            val reject = withTimeoutOrNull(5.seconds) { firstReject(v2Seam) }

            assertAll(
                { assertEquals(RejectCode.ProtocolMismatch, reject?.code, "a v2 hello must be answered, not dropped") },
                { assertEquals(emptySet(), host.roster.value, "host must not admit a v2 joiner") },
            )
            v2Seam.close()
            host.leave()
        }

    /**
     * A Hello declaring v3 must carry both the device key and the joiner nonce; one missing either is
     * refused with [RejectCode.ProtocolMismatch], since it does not speak the version it declares
     * (#3210). The control is a third joiner sending both, which the same host admits.
     */
    @Test
    fun `a v3 hello missing its key or its nonce is refused with ProtocolMismatch`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostA"), memberName = "HostA", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))

            val keyless = loom.join(InMemoryTag("Keyless"))
            keyless.broadcast(AdmitMessage.encode(currentHello("Keyless").copy(key = null)))
            val keylessReject = withTimeoutOrNull(5.seconds) { firstReject(keyless) }

            val nonceless = loom.join(InMemoryTag("Nonceless"))
            nonceless.broadcast(AdmitMessage.encode(currentHello("Nonceless").copy(joinerNonce = null)))
            val noncelessReject = withTimeoutOrNull(5.seconds) { firstReject(nonceless) }

            val complete = loom.join(InMemoryTag("Carol"))
            complete.helloAndProve(currentHello("Carol"))
            val admitted = host.roster.first { it.isNotEmpty() }
            delay(100)

            assertAll(
                { assertEquals(RejectCode.ProtocolMismatch, keylessReject?.code, "a keyless v3 hello is refused") },
                { assertEquals(RejectCode.ProtocolMismatch, noncelessReject?.code, "a nonceless v3 hello is refused") },
                {
                    assertEquals(
                        setOf("Carol"),
                        host.roster.value.map { it.identity.displayName }.toSet(),
                        "only the complete hello is admitted (control: ${admitted.map { it.identity.displayName }})",
                    )
                },
            )
            keyless.close()
            nonceless.close()
            complete.close()
            host.leave()
        }

    private suspend fun firstReject(seam: Seam): AdmitMessage.Reject =
        seam.incoming
            .mapNotNull { AdmitMessage.decode(it.toByteArray()) as? AdmitMessage.Reject }
            .first()

    /**
     * A joiner written by hand, whose author names no version, is admitted (#2117): the constructor
     * for a Hello to send states [ProtocolVersion.SUPPORTED]. A host that refused it would leave the
     * roster empty and the wait below would time out.
     */
    @Test
    fun `a hand-built hello that names no version is admitted`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostA"), memberName = "HostA", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            val joiner = loom.join(InMemoryTag("Bob"))
            val hello = AdmitMessage.Hello(
                displayName = "Bob",
                sessionId = "session-bob",
                key = TEST_KEY_A,
                joinerNonce = ByteArray(AdmitMessage.Hello.JOINER_NONCE_SIZE),
            )

            val admitted = withTimeoutOrNull(5.seconds) {
                joiner.helloAndProve(hello)
                host.roster.first { it.isNotEmpty() }
            }

            assertEquals(listOf("Bob"), admitted?.map { it.identity.displayName }, "the host admits it")
            joiner.close()
            host.leave()
        }

    /**
     * The happy path: a joiner on the current protocol version — the normal `join()` path, which now
     * states [ProtocolVersion.SUPPORTED] in its `Hello` — completes the handshake normally.
     */
    @Test
    fun `joiner on the current protocol version is admitted`() =
        runTest {
            val loom = InMemoryLoom()
            val host = factory(loom, backgroundScope).host(Pattern("HostA"), memberName = "HostA", admission = HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), fakePersonaCache()))
            val joiner = factory(loom, backgroundScope).join(InMemoryTag("Bob"), memberName = "Bob")

            val hostRoster = host.roster.first { it.size == 1 }
            val joinerRoster = joiner.roster.first { it.isNotEmpty() }

            assertAll(
                { assertEquals("Bob", hostRoster.single().identity.displayName) },
                { assertEquals("HostA", joinerRoster.single().identity.displayName) },
            )

            joiner.leave()
            host.leave()
        }
}
