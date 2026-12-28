package us.tractat.kuilt.conformance

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.identity.InMemoryDeviceKeyStore
import us.tractat.kuilt.identity.PersonaCache
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant

/**
 * Runs [RoomConformanceSuite]'s five fault-injection-gated obligations, its twenty-six return rows and its three persona rows, against a harness that
 * declares [RoomConformanceSuite.FaultInjection.Unsupported] — **the first time in this suite's
 * life that its skip path has been executed at all** (#2306).
 *
 * That is the second half of the gap the issue names, and the half a `*Gap()` hook alone would not
 * have closed. Before this file the suite had exactly one subclass, the reference, which takes the
 * [RoomConformanceSuite.FaultInjection.Supported] arm on every test; the other arm had never run,
 * so nothing had ever checked that a harness taking it *survives the suite* rather than throwing an
 * `IndexOutOfBoundsException`, wedging on a wait that cannot be satisfied, or leaking a coroutine
 * into `UncompletedCoroutinesError`. An escape hatch nobody has walked through is not a proven
 * escape hatch.
 *
 * Two directions, and both matter:
 *  - a **blank** tracking URL fails every gated obligation — this is the one runtime hole the sealed
 *    fixture leaves, since `Unsupported("")` is the only way left to write a declaration that
 *    declares nothing;
 *  - a **real** tracking URL lets all thirty-six skip cleanly, which is the survivability check above.
 *
 * ## Why `jvmTest` and not `commonTest`
 *
 * These tests call the suite's `@Test` methods **directly** and assert on whether they throw. Those
 * methods return `TestResult`, which is a `typealias` for `Unit` on JVM and Kotlin/Native but a
 * `Promise` on JS/wasm — so on a browser target the call would return a pending promise, the body
 * would not have run yet, and [assertFailsWith] would pass by observing no exception. That is a
 * vacuously-green shape, so the file lives where the typealias makes the check real.
 *
 * The harness is an **anonymous** [RoomConformanceSuite] built by a factory, not a named subclass —
 * a named concrete subclass inherits the suite's `@Test` methods and the JUnit4 runner would try to
 * run the whole suite against it, which is not what is under test here.
 */
class RoomConformanceGapDeclarationTest {

    /**
     * A suite whose harness cannot fault-inject and declares [trackingUrl] as the reason.
     *
     * The factories are real [SeamRoomFactory]s over a plain [InMemoryLoom] — not fakes. The four
     * obligations below bail before they build a room, so nothing here needs to work; but a harness
     * that could not even be *constructed* would make the skip path pass for the wrong reason, and a
     * real factory is no more expensive than a stub.
     */
    private fun unsupported(trackingUrl: String): RoomConformanceSuite =
        object : RoomConformanceSuite() {
            override fun newHarness(scope: CoroutineScope): RoomHarness {
                var clockMs = 0L
                val clock: () -> Instant = { Instant.fromEpochMilliseconds(clockMs) }
                val loom = InMemoryLoom()
                // One device per factory, as [RoomHarness] requires: a shared store would make the
                // joiner a second tab of the host's device.
                fun factory() = SeamRoomFactory(
                    loom = loom,
                    scope = scope,
                    clock = clock,
                    deviceKeyStore = InMemoryDeviceKeyStore(),
                    actAs = { ActAs.Device },
                    deviceId = { "test-device" },
                    heartbeatConfig = fastHeartbeatConfig,
                )
                return RoomHarness(
                    hostFactory = factory(),
                    joinerFactory = factory(),
                    faults = FaultInjection.Unsupported(trackingUrl),
                    clock = clock,
                    advanceClock = { ms -> clockMs += ms },
                    newPersonaCache = { PersonaCache.inMemory(64) },
                )
            }

            override fun newReturnHarness(scope: TestScope): ReturnFixture = ReturnFixture.Unsupported(trackingUrl)

            override suspend fun newPersonaHarness(scope: TestScope): PersonaFixture = PersonaFixture.Unsupported(trackingUrl)
        }

    private val tracked = "https://github.com/tractat-us/kuilt/issues/2306"

    // ── A blank declaration declares nothing, and every gated obligation says so ──

    @Test
    fun blankTrackingUrlFailsThePartitionObligation() {
        val suite = unsupported("")
        assertFailsWith<AssertionError> { suite.partitionedAndRecoveredFireOnLivenessTransitions() }
    }

    @Test
    fun blankTrackingUrlFailsTheHostLostObligation() {
        val suite = unsupported("")
        assertFailsWith<AssertionError> { suite.hostLostIsTerminalBroadcastIsNoOp() }
    }

    @Test
    fun blankTrackingUrlFailsTheTeardownFixturePrecondition() {
        val suite = unsupported("")
        assertFailsWith<AssertionError> { suite.theTeardownFaultReallyFires() }
    }

    @Test
    fun blankTrackingUrlFailsTheFailingTeardownIdempotencyObligation() {
        val suite = unsupported("")
        assertFailsWith<AssertionError> { suite.leaveIsIdempotentEvenWhenTeardownFails() }
    }

    @Test
    fun blankTrackingUrlFailsTheSlowTeardownCancellationObligation() {
        val suite = unsupported("")
        assertFailsWith<AssertionError> { suite.leaveDoesNotMintACancellationWhenTeardownIsSlow() }
    }

    /**
     * The return rows (#3159, Task 1.9) are gated by their own fixture, [ReturnFixture], which this
     * harness declares [ReturnFixture.Unsupported] with the same URL. A blank one fails every row.
     */
    @Test
    fun blankTrackingUrlFailsEveryReturnRow() {
        val suite = unsupported("")
        assertAll(
            { assertFailsWith<AssertionError> { suite.returnRestoresHeldSeatSameId() } },
            { assertFailsWith<AssertionError> { suite.resumeWithinWindowFiresResumed() } },
            { assertFailsWith<AssertionError> { suite.differentKeyOnLiveIdIsRefused() } },
            { assertFailsWith<AssertionError> { suite.aDifferentKeyOnAPartitionedIdReleasesTheSeat() } },
            { assertFailsWith<AssertionError> { suite.aPartitionedIdTakenUnderAnotherKeyRefusesTheMembersReturn() } },
            { assertFailsWith<AssertionError> { suite.processRebuiltInsideWindowRestores() } },
            { assertFailsWith<AssertionError> { suite.processRebuiltWithFreshIdRestores() } },
            { assertFailsWith<AssertionError> { suite.aSecondLiveProcessGetsAnAdditionalSeat() } },
            { assertFailsWith<AssertionError> { suite.aJoinerPresentingTheHostsKeyGetsAJoinerSeat() } },
            { assertFailsWith<AssertionError> { suite.aReturnAfterTheSeatWentIsReadmitted() } },
            { assertFailsWith<AssertionError> { suite.aReadmittedJoinerDropsAPeerWhoLeftDuringTheOutage() } },
            { assertFailsWith<AssertionError> { suite.anAwayJoinerHearsASupersedeThroughItsRosterRebuild() } },
            { assertFailsWith<AssertionError> { suite.returnInsideGrantNoVetting() } },
            { assertFailsWith<AssertionError> { suite.expiredGrantIsVetted() } },
            { assertFailsWith<AssertionError> { suite.revokedSubjectIsVetted() } },
            { assertFailsWith<AssertionError> { suite.aPlantedGoodPassLetsTheDeviceInUnvetted() } },
            { assertFailsWith<AssertionError> { suite.grantForAnotherRoomIsIgnored() } },
            { assertFailsWith<AssertionError> { suite.grantForAnotherSubjectIsIgnored() } },
            { assertFailsWith<AssertionError> { suite.untrustedIssuerIsIgnored() } },
            { assertFailsWith<AssertionError> { suite.aPassTheHostDidNotSignIsIgnored() } },
            { assertFailsWith<AssertionError> { suite.aProcessUnderASupersededIdEndsSuperseded() } },
            { assertFailsWith<AssertionError> { suite.aRenewalTheLinkLostStillLetsTheDeviceBackUnvetted() } },
            { assertFailsWith<AssertionError> { suite.aLostRenewalPushedOutOfTheHostsRecordIsVetted() } },
            { assertFailsWith<AssertionError> { suite.aLostRenewalRevokedSinceItWasSignedIsVetted() } },
            { assertFailsWith<AssertionError> { suite.aReturnAfterTheLostRenewalRanOutIsVetted() } },
            { assertFailsWith<AssertionError> { suite.anotherKeyUnderTheIdGainsNothingFromALostRenewal() } },
        )
    }

    /** The persona rows are gated by [PersonaFixture], declared [PersonaFixture.Unsupported] with the same URL. A blank one fails each. */
    @Test
    fun blankTrackingUrlFailsThePersonaRows() {
        val suite = unsupported("")
        assertAll(
            { assertFailsWith<AssertionError> { suite.everyMemberSeesMemberPersona() } },
            { assertFailsWith<AssertionError> { suite.revokedPersonaDeviceKeyIsRefusedOnceAnyDeviceCarriedTheRevocation() } },
            { assertFailsWith<AssertionError> { suite.twoPersonasOnOneDeviceSendNothingInCommon() } },
            { assertFailsWith<AssertionError> { suite.twoPersonasOnOneDeviceSendNothingInCommonAcrossReconnect() } },
            { assertFailsWith<AssertionError> { suite.anonymousRoomsAreUnlinkableByCoPlayers() } },
        )
    }

    /**
     * A persona rig the harness supports, whose two-persona capture is a declared gap: the shape of a
     * harness that can make a room act as a persona but cannot see the bytes below its rooms. A blank
     * URL fails the two-persona row on the declaration itself; a real one lets it skip cleanly.
     */
    private fun captureUnsupported(trackingUrl: String): RoomConformanceSuite =
        object : RoomConformanceSuite() {
            override fun newReturnHarness(scope: TestScope): ReturnFixture = ReturnFixture.Unsupported(tracked)

            override suspend fun newPersonaHarness(scope: TestScope): PersonaFixture =
                PersonaFixture.Supported(scope.referencePersonaHarness(TwoPersonaCapture.Unsupported(trackingUrl)))
        }

    @Test
    fun blankTrackingUrlFailsTheTwoPersonaRowUnderASupportedPersonaRig() {
        val suite = captureUnsupported("")
        val failures = listOf(
            assertFailsWith<AssertionError> { suite.twoPersonasOnOneDeviceSendNothingInCommon() },
            assertFailsWith<AssertionError> { suite.twoPersonasOnOneDeviceSendNothingInCommonAcrossReconnect() },
        )
        failures.forEach { failure ->
            assertTrue(
                "TwoPersonaCapture.Unsupported was declared with a blank trackingUrl" in failure.message.orEmpty(),
                "expected the blank declaration to be what failed, got: ${failure.message}",
            )
        }
    }

    @Test
    fun aDeclaredTwoPersonaGapSkipsUnderASupportedPersonaRig() {
        val suite = captureUnsupported(tracked)
        suite.twoPersonasOnOneDeviceSendNothingInCommon()
        suite.twoPersonasOnOneDeviceSendNothingInCommonAcrossReconnect()
    }

    /** A persona rig the harness supports, whose anonymous-rooms capture is a declared gap (#4285). */
    private fun anonymousRoomsUnsupported(trackingUrl: String): RoomConformanceSuite =
        object : RoomConformanceSuite() {
            override fun newReturnHarness(scope: TestScope): ReturnFixture = ReturnFixture.Unsupported(tracked)

            override suspend fun newPersonaHarness(scope: TestScope): PersonaFixture =
                PersonaFixture.Supported(scope.referencePersonaHarness(anonymousRooms = AnonymousRoomsCapture.Unsupported(trackingUrl)))
        }

    @Test
    fun blankTrackingUrlFailsTheAnonymousRoomsRowUnderASupportedPersonaRig() {
        val failure = assertFailsWith<AssertionError> { anonymousRoomsUnsupported("").anonymousRoomsAreUnlinkableByCoPlayers() }
        assertTrue(
            "AnonymousRoomsCapture.Unsupported was declared with a blank trackingUrl" in failure.message.orEmpty(),
            "expected the blank declaration to be what failed, got: ${failure.message}",
        )
    }

    @Test
    fun aDeclaredAnonymousRoomsGapSkipsUnderASupportedPersonaRig() {
        anonymousRoomsUnsupported(tracked).anonymousRoomsAreUnlinkableByCoPlayers()
    }

    // ── The payload-limit rows (#4630) ──

    /** A suite that answers [RoomConformanceSuite.newPayloadLimitHarness] with [fixture], or leaves it alone when that is `null`. */
    private fun payloadLimits(fixture: ((TestScope) -> PayloadLimitFixture)?): RoomConformanceSuite =
        object : RoomConformanceSuite() {
            override fun newReturnHarness(scope: TestScope): ReturnFixture = ReturnFixture.Unsupported(tracked)

            override suspend fun newPersonaHarness(scope: TestScope): PersonaFixture = PersonaFixture.Unsupported(tracked)

            override fun newPayloadLimitHarness(scope: TestScope): PayloadLimitFixture =
                fixture?.invoke(scope) ?: super.newPayloadLimitHarness(scope)
        }

    /** The hook has a default, so a harness may never have heard of it. Its rows then fail, and name the hook. */
    @Test
    fun aHarnessThatSaysNothingAboutPayloadLimitsFailsBothRows() {
        val suite = payloadLimits(fixture = null)
        val failures = listOf(
            assertFailsWith<AssertionError> { suite.aPayloadFillingTheBudgetArrivesDirectly() },
            assertFailsWith<AssertionError> { suite.aPayloadFillingTheBudgetArrivesThroughARelay() },
        )
        failures.forEach { failure ->
            assertTrue("newPayloadLimitHarness" in failure.message.orEmpty(), "expected the message to name the hook, got: ${failure.message}")
        }
    }

    @Test
    fun aDeclaredPayloadLimitGapSkipsBothRows() {
        val suite = payloadLimits { PayloadLimitFixture.Unsupported(tracked) }
        suite.aPayloadFillingTheBudgetArrivesDirectly()
        suite.aPayloadFillingTheBudgetArrivesThroughARelay()
    }

    /** A harness that limits its frames and has no star: the direct row runs, and the relayed one is gated on its own declaration. */
    private fun withoutAStar(trackingUrl: String, onDirect: () -> Unit = {}): RoomConformanceSuite = payloadLimits { scope ->
        val rig = ReferencePayloadLimitRig(scope)
        PayloadLimitFixture.Supported(PayloadLimitHarness({ rig.direct().also { onDirect() } }, RelayedRoute.Unsupported(trackingUrl)))
    }

    @Test
    fun blankTrackingUrlFailsTheRelayedRowUnderASupportedLimit() {
        val failure = assertFailsWith<AssertionError> { withoutAStar("").aPayloadFillingTheBudgetArrivesThroughARelay() }
        assertTrue(
            "RelayedRoute.Unsupported was declared with a blank trackingUrl" in failure.message.orEmpty(),
            "expected the blank declaration to be what failed, got: ${failure.message}",
        )
    }

    @Test
    fun aDeclaredStarGapSkipsOnlyTheRelayedRow() {
        var directRuns = 0
        val suite = withoutAStar(tracked, onDirect = { directRuns++ })
        suite.aPayloadFillingTheBudgetArrivesDirectly()
        suite.aPayloadFillingTheBudgetArrivesThroughARelay()
        assertEquals(1, directRuns, "the direct row still ran")
    }

    // ── A declared gap skips cleanly — the survivability half ──

    /**
     * All thirty-six gated obligations skip without throwing, without hanging and without leaking a
     * coroutine, so a harness that genuinely cannot partition its links can still subclass this
     * suite. Deliberately **one** test over all thirty-six rather than thirty-six: what is under assertion is
     * that the declared-gap path is survivable as a whole, and a per-obligation split would report
     * thirty-six identical greens for one property.
     *
     * Note what this cannot do: it cannot tell a harness that *truly* cannot fault-inject from one
     * that could and declared otherwise. Nothing at this layer can — the declaration is a claim
     * about the harness's own reach, and there is no capability on [us.tractat.kuilt.session.RoomFactory]
     * to check it against. What the arm buys is that the claim is written down and attributable.
     */
    @Test
    fun aDeclaredGapSkipsEveryGatedObligationCleanly() {
        val suite = unsupported(tracked)
        suite.partitionedAndRecoveredFireOnLivenessTransitions()
        suite.hostLostIsTerminalBroadcastIsNoOp()
        suite.theTeardownFaultReallyFires()
        suite.leaveIsIdempotentEvenWhenTeardownFails()
        suite.leaveDoesNotMintACancellationWhenTeardownIsSlow()
        suite.returnRestoresHeldSeatSameId()
        suite.resumeWithinWindowFiresResumed()
        suite.differentKeyOnLiveIdIsRefused()
        suite.aDifferentKeyOnAPartitionedIdReleasesTheSeat()
        suite.aPartitionedIdTakenUnderAnotherKeyRefusesTheMembersReturn()
        suite.processRebuiltInsideWindowRestores()
        suite.processRebuiltWithFreshIdRestores()
        suite.aSecondLiveProcessGetsAnAdditionalSeat()
        suite.aJoinerPresentingTheHostsKeyGetsAJoinerSeat()
        suite.aReturnAfterTheSeatWentIsReadmitted()
        suite.aReadmittedJoinerDropsAPeerWhoLeftDuringTheOutage()
        suite.anAwayJoinerHearsASupersedeThroughItsRosterRebuild()
        suite.returnInsideGrantNoVetting()
        suite.expiredGrantIsVetted()
        suite.revokedSubjectIsVetted()
        suite.aPlantedGoodPassLetsTheDeviceInUnvetted()
        suite.grantForAnotherRoomIsIgnored()
        suite.grantForAnotherSubjectIsIgnored()
        suite.untrustedIssuerIsIgnored()
        suite.aPassTheHostDidNotSignIsIgnored()
        suite.aProcessUnderASupersededIdEndsSuperseded()
        suite.aRenewalTheLinkLostStillLetsTheDeviceBackUnvetted()
        suite.aLostRenewalPushedOutOfTheHostsRecordIsVetted()
        suite.aLostRenewalRevokedSinceItWasSignedIsVetted()
        suite.aReturnAfterTheLostRenewalRanOutIsVetted()
        suite.anotherKeyUnderTheIdGainsNothingFromALostRenewal()
        suite.everyMemberSeesMemberPersona()
        suite.revokedPersonaDeviceKeyIsRefusedOnceAnyDeviceCarriedTheRevocation()
        suite.twoPersonasOnOneDeviceSendNothingInCommon()
        suite.twoPersonasOnOneDeviceSendNothingInCommonAcrossReconnect()
        suite.anonymousRoomsAreUnlinkableByCoPlayers()
    }

    // ── The forging hooks inside a supported return rig (#3710) ──

    /**
     * A suite whose return rig is the reference, so [ReturnFixture.Supported], but whose two forging
     * hooks and its renewal-losing hook are declared gaps with [trackingUrl]: the shape of a harness
     * over a real fabric that can drop and heal its links but cannot rewrite a Proof, choose a
     * process's peer id, or lose one kind of frame on a link that stays up.
     */
    private fun forgingUnsupported(trackingUrl: String): RoomConformanceSuite =
        object : RoomConformanceSuite() {
            override fun newReturnHarness(scope: TestScope): ReturnFixture = ReturnFixture.Supported(
                scope.referenceReturnHarness(
                    passPlanting = { PassPlanting.Unsupported(trackingUrl) },
                    reusedIdLaunch = { ReusedIdLaunch.Unsupported(trackingUrl) },
                    renewalLoss = { RenewalLoss.Unsupported(trackingUrl) },
                ),
            )

            override suspend fun newPersonaHarness(scope: TestScope): PersonaFixture = PersonaFixture.Unsupported(trackingUrl)
        }

    /** A blank declaration of any of the three hooks fails each row it gates, as a blank [ReturnFixture] does. */
    @Test
    fun blankTrackingUrlFailsEveryForgingRow() {
        val suite = forgingUnsupported("")
        assertAll(
            { assertFailsWith<AssertionError> { suite.aPlantedGoodPassLetsTheDeviceInUnvetted() } },
            { assertFailsWith<AssertionError> { suite.grantForAnotherRoomIsIgnored() } },
            { assertFailsWith<AssertionError> { suite.grantForAnotherSubjectIsIgnored() } },
            { assertFailsWith<AssertionError> { suite.untrustedIssuerIsIgnored() } },
            { assertFailsWith<AssertionError> { suite.aPassTheHostDidNotSignIsIgnored() } },
            { assertFailsWith<AssertionError> { suite.aProcessUnderASupersededIdEndsSuperseded() } },
            { assertFailsWith<AssertionError> { suite.aRenewalTheLinkLostStillLetsTheDeviceBackUnvetted() } },
            { assertFailsWith<AssertionError> { suite.aLostRenewalPushedOutOfTheHostsRecordIsVetted() } },
            { assertFailsWith<AssertionError> { suite.aLostRenewalRevokedSinceItWasSignedIsVetted() } },
            { assertFailsWith<AssertionError> { suite.aReturnAfterTheLostRenewalRanOutIsVetted() } },
            { assertFailsWith<AssertionError> { suite.anotherKeyUnderTheIdGainsNothingFromALostRenewal() } },
        )
    }

    /**
     * A tracked declaration of all three hooks skips the eleven rows they gate without throwing, hanging or
     * leaking a coroutine, inside a return rig that is otherwise supported: the rows gate on the hook
     * before they build a room.
     */
    @Test
    fun aDeclaredForgingGapSkipsItsRowsCleanly() {
        val suite = forgingUnsupported(tracked)
        suite.aPlantedGoodPassLetsTheDeviceInUnvetted()
        suite.grantForAnotherRoomIsIgnored()
        suite.grantForAnotherSubjectIsIgnored()
        suite.untrustedIssuerIsIgnored()
        suite.aPassTheHostDidNotSignIsIgnored()
        suite.aProcessUnderASupersededIdEndsSuperseded()
        suite.aRenewalTheLinkLostStillLetsTheDeviceBackUnvetted()
        suite.aLostRenewalPushedOutOfTheHostsRecordIsVetted()
        suite.aLostRenewalRevokedSinceItWasSignedIsVetted()
        suite.aReturnAfterTheLostRenewalRanOutIsVetted()
        suite.anotherKeyUnderTheIdGainsNothingFromALostRenewal()
    }

    // ── The ungated obligations are unaffected by the declaration ──

    /**
     * A declared fault-injection gap excuses **only** the obligations that need to break a link. The
     * rest of the suite still runs against such a harness — checked here on the room-id property
     * ([RoomConformanceSuite.joinerLearnsHostRoomIdOnAdmission]), one plain membership property, and
     * `Room.leave`'s documented obligations, which are ungated core precisely because no fabric
     * may excuse them (#2501).
     *
     * Without this, a future change that widened the gap to cover the whole suite would be green
     * here and nobody would notice that "declares a gap" had quietly become "opts out".
     */
    @Test
    fun aDeclaredGapDoesNotExcuseTheUngatedObligations() {
        val suite = unsupported(tracked)
        suite.joinerLearnsHostRoomIdOnAdmission()
        suite.leaveNormalFiresLeftEventAndShrinksRoster()
        suite.leaveIsIdempotent()
        suite.leaveDoesNotReportFailureAsCancellation()
        suite.channelStateTornAfterLeave()
    }
}
