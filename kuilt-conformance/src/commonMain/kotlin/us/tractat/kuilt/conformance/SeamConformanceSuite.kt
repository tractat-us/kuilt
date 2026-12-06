package us.tractat.kuilt.conformance

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.ChosenHostId
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.SendHold
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertIsNot
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Reusable contract test suite for [Loom] implementations.
 *
 * Subclass and implement [newLoomPair] to bind any fabric under test.
 * Every [Test] in this class encodes a required invariant of the seam
 * contract — a conforming implementation must pass all of them.
 *
 * Lives in `commonMain` of `:kuilt-conformance` (not a module's `commonTest`)
 * so every fabric adapter can subclass it from its own test source set —
 * realising the "one conformance suite, every fabric passes it" invariant.
 *
 * Provide a fresh host/joiner pair per test via [newLoomPair]:
 *  - `.first`  hosts via [Loom.host] (i.e. `weave(Rendezvous.New(pattern))`).
 *  - `.second` joins via [Loom.join] with [joinTag] (i.e. `weave(Rendezvous.Existing(joinTag()))`).
 *
 * In-process radio fabrics return the **same** instance twice: `(loom, loom)`.
 * Role-split fabrics (websocket, mdns, webrtc, multipeer) return **distinct**
 * host/joiner Looms wired to reach each other.
 *
 * **That difference is load-bearing, not incidental, so it is declared** — via [joinerRosterOrigin]
 * (#2591). When both ends read one backend's roster, the joiner is holding the host's id because the
 * fixture put it there, and every joiner-side obligation is satisfied by construction; the arm a
 * harness names is what tells a reader whether a green meant anything. See [JoinerRosterOrigin].
 *
 * ## Capabilities & gaps
 *
 * Not every fabric can honor every corner of the contract — a browser WebRTC data
 * channel cannot throw synchronously on a torn send, a relay-only fabric never
 * delivers peer-to-peer. Rather than let each fabric carry bespoke `@Ignore`
 * overrides, every subclass declares one [SeamCapabilities] value via [capabilities]
 * and, for every `false` flag, an issue-tracking URL via [capabilityGaps].
 *
 * There is **no skip API** in common `kotlin-test` — an obligation that early-returns
 * reports **PASS**, which is worse than a JVM-visible `@Ignore`. So a gap is *not* made
 * loud by skipping. Two things make it loud instead:
 *  - [everyFalseCapabilityDeclaresAGap] fails the suite if any `false` flag has no URL.
 *  - Task 1.8's rendered capability matrix surfaces the declared gaps.
 *
 * The **core** obligations (host yields a usable seam, broadcast delivery, order,
 * peers≥2, close-idempotency, both Woven-state invariants, close→Torn,
 * absent-peer throw, self-send refusal, close-does-not-mint-a-cancellation) are **ungated** — no
 * capability flag can suppress them. That
 * structural guarantee is pinned by [SeamConformanceUngatedCoreTest], which drives the
 * core obligations through a harness whose [capabilities] would betray any read.
 *
 * [wovenSeamCapabilityIsHonest] is a **flag-selected** obligation — a third kind. It reads
 * [SeamCapabilities.reportsLiveCapability] (so it is not core) but never early-returns: the flag
 * picks which assertion applies, so no capability value can make it vacuous.
 *
 * Only the capability-specific obligations gate in-body on their **own** flag:
 *  - [incomingCompletesWhenSeamCloses] ↔ [SeamCapabilities.terminatesIncomingOnClose]
 *  - [stateStaysTornAfterClose] ↔ [SeamCapabilities.staysTornAfterClose]
 *  - [sendOnTornSeamThrows] ↔ [SeamCapabilities.throwsOnSendToTorn]
 *  - [sendToDeliversToNamedPeer] ↔ [SeamCapabilities.supportsSendTo]
 *  - [peersCollapseToSelfIdWhenTorn] ↔ [SeamCapabilities.collapsesPeersOnTear]
 *  - [survivorStopsAdvertisingADepartedPeer] ↔ [SeamCapabilities.reportsPeerLoss]
 *
 * Every flag on [SeamCapabilities] now appears in that list or is a selector ([SeamCapabilities.reportsLiveCapability],
 * above) — with one deliberate exception, [SeamCapabilities.securesTransport], which is a standing
 * *declaration* no property can read because the suite has no wire tap. Its own KDoc argues that and
 * names what holds a fabric to it instead. Keeping the set closed is the point: publishing a
 * capability value subscribes a fabric to every case selected on it, so a flag with **zero** cases
 * charges the [everyFalseCapabilityDeclaresAGap] toll, delivers no coverage, and invites a reader
 * auditing the matrix to infer coverage that does not exist. That is what #2304 found on three flags,
 * one of which ([SeamCapabilities] no longer declares it) was actively contradicted by ungated core.
 *
 * There is a **third** gating mechanism alongside *core (ungated)* and *capability-gated*:
 * **harness-hook-gated**. [incomingCompletesOnInjectedMidSessionDeath] runs only when a harness
 * overrides [injectMidSessionDeath] to actually drop the transport — a capability of the *harness*,
 * not the *fabric*. Its silent-skip is made accountable exactly as a capability gap is: every harness
 * declares an [ObligationDeclaration] via [midSessionDeathDeclaration], enforced by
 * [midSessionDeathDeclarationIsHonest]. The same shape governs [injectMembershipDrain]
 * (a peer leaving without a tear), [injectDuplicatePeerId], [injectBlankPeerId], and [injectSelfDial] (a peer dialling its own advertisement, the
 * #1466 class) — each opt-in, each tracked-by-default via its own `*Declaration()` and
 * `*DeclarationIsHonest` meta-test rather than a required abstract every fabric would have to implement.
 *
 * Those declarations were a `String?` until #2568 — a tracking URL or `null` — which had **two** states
 * for **three** situations and no way at all to say *this obligation does not apply to this fabric, by
 * design*. Nine of the sixteen harnesses tracked under the mid-session-death umbrella were exactly
 * that, and the framing invited a contributor burning the list down to "fix" `kuilt-nw` by
 * re-introducing tear-on-peer-loss (undoing #1513, breaking redial). [ObligationDeclaration] adds the
 * two by-design arms — and, because an "I cannot reach this state" opt-out otherwise just moves the
 * vacuity one level up, **checks** them against the injection hook rather than believing them. Its
 * KDoc carries the arm-by-arm contract and what each arm cannot detect.
 *
 * A **fourth** selects on a value the fabric already publishes rather than on any declaration:
 * [payloadOfExactlyTheBudgetIsCarried] and [overBudgetAddressedSendIsRefusedNotLeaked] run exactly
 * when [Seam.maxPayloadBytes] is non-null, because a fabric reporting `null` has made no promise to
 * keep. That is the one gating input a fabric cannot get wrong by *declaring* wrong — but it can
 * still stay silent while enforcing a ceiling internally, so the same tracked-by-default umbrella
 * applies ([payloadBudgetGap] / [payloadBudgetObligationIsTrackedWhenUnpublished], #2069). Unusually,
 * that pairing binds in **both** directions: publishing a budget requires the gap to be *cleared*,
 * so the declaration cannot be left behind as an opt-out.
 *
 * ## Continuous contract monitor
 *
 * [connectedPair] launches a background collector that asserts `selfId ∈ peers` on a live (not
 * [SeamState.Torn]) seam for the whole test — every obligation test is thereby also a monitor.
 * [peersReportsSelfIdAndAtLeastTwoAfterJoin] only samples the invariant once at the end of a join; the
 * monitor watches it across the whole test. **Honest limit:** `peers` is a [kotlinx.coroutines.flow.StateFlow],
 * so the collector observes the *latest* value at each resumption, not every intermediate write — a
 * **persistent** `selfId ∉ peers` on a live seam (the #1466 failure — a survivor's roster collapsing to
 * {theOtherPeer} while it stays Woven) is reliably caught, but a purely transient sub-scheduling drop that
 * is overwritten before the collector resumes may be missed. There is no stronger primitive against a
 * StateFlow; the monitor raises the floor from "sampled once" to "sampled continuously".
 * It checks the published roster, not the remote bindings: a fabric that always publishes
 * `registry.peers + selfId` satisfies it even if a defect binds self as a remote. See
 * [selfDialIsRejected] for the corresponding roster and state-observation limits.
 *
 * This suite is deliberately fixed at **two** Looms (ADR-001) and has no positive
 * N-peer/mesh obligation; roster convergence, sender-attributed broadcast, directed
 * routing, peer-leave, and dial dedup across three or more peers are covered by the
 * sibling `MeshConformanceSuite`, which every [SeamCapabilities.meshDelivery] fabric
 * supporting ≥3 peers must also subclass.
 *
 * ## Weaving timing invariant
 *
 * The invariant "a frame sent while [SeamState.Weaving] is not silently dropped"
 * is **not** asserted in this suite because all current harnesses produce
 * instant-[SeamState.Woven] seams: relay fabrics (WebSocket, InMemory) weave at
 * construction, and the Multipeer fake fires its peer-connected callback
 * synchronously during `weave()`, so no harness actually starts [SeamState.Weaving]
 * by the time [newLoomPair] returns. Asserting a `Weaving` precondition here would
 * produce a vacuously-passing test on every fabric.
 *
 * The enforcement point for this invariant is [DelayedWovenLoomTest], which uses
 * [DelayedWovenLoom] — a test-only harness that holds the seam in [SeamState.Weaving]
 * until [DelayedWovenSeam.markWoven] is called explicitly — to reproduce the
 * radio-fabric timing window deterministically. Radio fabric conformance harnesses
 * that fire their connected event asynchronously should run their own equivalent of
 * [DelayedWovenLoomTest] to confirm frames are not dropped in the window.
 */
public abstract class SeamConformanceSuite {

    /**
     * Provide a fresh host/joiner Loom pair per test.
     *  - `.first`  hosts via host(pattern)  (weave(Rendezvous.New(pattern)))
     *  - `.second` joins via join(joinTag()) (weave(Rendezvous.Existing(joinTag())))
     * In-process radio fabrics return the SAME instance twice: (loom, loom).
     * Role-split fabrics return DISTINCT host/joiner Looms wired to reach each other.
     */
    public abstract fun newLoomPair(): Pair<Loom, Loom>

    /**
     * This fabric's declared behaviour against the seam contract.
     *
     * **Abstract on purpose — there is no `FULL` default.** Every fabric must declare
     * its capabilities intentionally (a fabric that is fully conforming declares
     * [SeamCapabilities.FULL] explicitly). A `false` flag here MUST carry a matching
     * issue URL in [capabilityGaps] or [everyFalseCapabilityDeclaresAGap] fails.
     */
    public abstract fun capabilities(): SeamCapabilities

    /**
     * Issue-tracking URL for every `false` flag in [capabilities], keyed by the
     * capability's canonical name (see [SeamCapabilities.falseFlags]).
     *
     * A fully-conforming fabric returns `emptyMap()`. A fabric with a gap MUST list a
     * URL for each `false` flag — the gap is declared and trackable, never silent.
     */
    public abstract fun capabilityGaps(): Map<String, String>

    /**
     * Scope-aware variant used by every [runTest]-based test below. Stateless fabrics
     * ignore [testScope] — the default delegates to the no-arg [newLoomPair].
     *
     * **Started/stateful seam implementations override this** to start their background
     * work (inbound loops, timers, view managers) on `testScope.backgroundScope`, whose
     * coroutines are cancelled before `runTest`'s terminal time-advance. Starting such a
     * seam on the test's structured scope would either block the test (structured-
     * concurrency join) or spin its terminal `advanceUntilIdle` on a re-arming timer; the
     * `backgroundScope` is the only correct home. A seam started here may also read virtual
     * time from `testScope.testScheduler`.
     */
    public open fun newLoomPair(testScope: TestScope): Pair<Loom, Loom> = newLoomPair()

    /**
     * Where this harness's **joiner** gets the remote peer in its `Seam.peers` — i.e. whether the
     * joiner half of [peersReportsSelfIdAndAtLeastTwoAfterJoin] can fail here at all.
     *
     * **Abstract on purpose, and non-nullable — there is no default arm.** A default would be an
     * "I cannot reach this state" opt-out, and an opt-out moves the vacuity one level up where it is
     * harder to see: the next fabric added would inherit whichever arm the base picked without anyone
     * deciding, which is precisely how #2591 stayed invisible. Two arms, no default, forces the one
     * sentence of thought that catches it — *would this obligation still be green if my join path did
     * nothing?* [JoinerRosterOrigin] carries the full argument and states what each arm cannot detect.
     *
     * This is a **harness** fact, not a fabric [SeamCapabilities] flag: the same fabric folded into one
     * process declares [JoinerRosterOrigin.FilledByConstruction] while its two-device deployment would
     * be [JoinerRosterOrigin.TheJoinPath]. Nothing about the transport changes; only what the fixture
     * can prove does. [joinerRosterOriginIsDeclaredAndHonest] charges each arm the price of a sentence
     * — the declaration itself is not machine-checkable, and that KDoc says why.
     */
    public abstract fun joinerRosterOrigin(): JoinerRosterOrigin

    /** The advertisement the joiner uses. Defaults to the in-memory tag. */
    public open fun joinTag(): Tag = InMemoryTag("joiner")

    /**
     * The advertisement the joiner uses to reach a host woven as [hostId], for
     * [chosenSelfIdIsHonouredAtBothEnds]. Defaults to [joinTag].
     *
     * Override it where the advertisement names the host's id, as a WebSocket advertisement's
     * server peer id or a Bonjour service name does: the host there presents [hostId], so a tag
     * still naming the loom's own id would send the joiner to nobody.
     */
    public open fun joinTag(hostId: PeerId): Tag = joinTag()

    /**
     * Whether this harness's looms honour a [Rendezvous.selfId] the caller chooses, and if not, the
     * URL tracking the gap. `null` means they do, and [chosenSelfIdIsHonouredAtBothEnds] runs.
     *
     * The default is `null`: every fabric honours a chosen id except Multipeer, whose joiner invites
     * from the browser that discovered its host, and that browser carries the loom's own id.
     * Multipeer's harnesses declare [CapabilityGaps.CHOSEN_SELF_ID] instead of moving, because the
     * module is being removed (#4187). The rendezvous contract gives a loom no way to decline the id
     * it was given, so no new harness should declare it. A gap is still checked the other way: a
     * harness whose ends already present their chosen ids fails until it clears the gap. The hook
     * goes with the last harness that declares one.
     */
    public open fun chosenSelfIdGap(): String? = null

    /**
     * How many frames this harness's **own join path** has already delivered into the HOST's
     * `incoming` by the time a test body starts. Zero for every harness whose `join()` moves no
     * application frames; the joiner→host delivery obligations (#2601) drop exactly this many
     * before reading what the test itself sent.
     *
     * ## Why this exists at all
     *
     * `Seam.incoming` carries whatever arrived, and nothing in the contract says a freshly-woven
     * host's flow is empty. A harness may legitimately need the joiner to *speak* before it is a
     * member — `MuxServerLoomConformanceTest`'s hub admits a connection on its first frame for a
     * room, so its `join()` sends one empty announce frame and waits to be registered. That frame
     * is real, it is delivered, and it sits at the head of the hub's `incoming`. Until an
     * obligation collected the host's flow *for content*, nobody had to know.
     *
     * Without this declaration the three delivery rows read that announce frame as the joiner's
     * payload and fail with `Got []` on a fabric that is behaving perfectly — the #2601 lifecycle
     * slice's "measurement bug wearing a defect's clothes", one row over.
     *
     * ## Why a COUNT, and why it cannot be used to hide a defect
     *
     * A count is checkable from both sides and a filter is not. Declare too **few** and the
     * obligation reads a handshake frame as the payload and reds; declare too **many** and it eats
     * the frame the test sent and waits for one that will never come, which is the wedge the rig's
     * probes pin. Neither direction is silently green — whereas "skip frames that don't look like
     * mine" would swallow a fabric that duplicated, reordered or corrupted a frame and call it a
     * pass.
     *
     * ## What it cannot detect
     *
     * It says nothing about *which* frames those are, only how many. A harness whose join path
     * delivers one frame stays honest here whether that frame is an empty announce or a corrupted
     * payload, so a defect confined entirely to the handshake frames is invisible to these rows —
     * it belongs to whatever obligation covers the handshake, not to a delivery row.
     */
    public open fun joinHandshakeFramesAtHost(): Int = 0

    /**
     * Inject a **mid-session transport death** under **both** [host] and [joiner] — the way a real
     * fabric dies when the underlying connection drops rather than being closed by the application.
     * Return `true` if the harness performed the injection; `false` (the default) means "this harness
     * cannot inject death", and [incomingCompletesOnInjectedMidSessionDeath] early-returns without
     * asserting.
     *
     * This is a **harness** capability, not a fabric [SeamCapabilities] flag — only a harness with a
     * handle on the transport under the seam (e.g. an in-memory mesh over a `connectionPair`) can drop
     * it out from under a live session. An overriding harness drops the underlying connection(s) so
     * **each** side observes a remote disconnect (not a local `close()`), then returns `true`. Because
     * the seam is peer-symmetric, a 2-peer transport death is symmetric: both ends latch
     * [SeamState.Torn] and both `incoming` flows complete — which is what
     * [incomingCompletesOnInjectedMidSessionDeath] asserts. A harness that overrides this to `true`
     * MUST also declare [ObligationDeclaration.Proven] via [midSessionDeathDeclaration] — or, if its
     * fabric answers an injected death differently on purpose,
     * [ObligationDeclaration.NotApplicable.ContractDiffers], which is the arm that *watches* the
     * deviation happen.
     */
    public open suspend fun injectMidSessionDeath(host: Seam, joiner: Seam): Boolean = false

    /**
     * What this harness says about the mid-session-death obligation — the accountability analog of
     * [capabilityGaps] for the [injectMidSessionDeath] hook, and since #2568 a four-armed
     * [ObligationDeclaration] rather than a two-state `String?`.
     *
     * The base default is [ObligationDeclaration.Gap] on the umbrella ([CapabilityGaps.MID_SESSION_DEATH]):
     * an un-overridden harness (one that leaves [injectMidSessionDeath] at its default `false`) is
     * *tracked by default*, never silently green. [midSessionDeathDeclarationIsHonest] enforces the
     * pairing between whichever arm is declared and what the hook actually does — including the two
     * by-design arms, which are checked rather than believed. See [ObligationDeclaration].
     */
    public open fun midSessionDeathDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.MID_SESSION_DEATH)

    /**
     * Inject a **mid-session membership drain**: drop [joiner] from [host]'s peer set mid-session
     * **without** tearing [host]'s seam — `host.peers` shrinks while `host.state` stays
     * [SeamState.Woven]. Return `true` if the harness performed the injection; `false` (the default)
     * means "this harness cannot inject a drain", and [peersDrainWithoutTearOnInjectedMembershipDrain]
     * early-returns without asserting.
     *
     * This is the **distinct event** from [injectMidSessionDeath] (#1466): a transport *tear* latches
     * [SeamState.Torn] under **both** ends; a membership *drain* leaves the survivor [SeamState.Woven]
     * and only shrinks its roster. A strictly-2-peer mesh cannot honour this — losing its only link
     * IS a tear — so only an **N-peer** harness whose shared roster survives one peer leaving (e.g. the
     * reference `InMemoryLoom`, where a leaver's `close()` removes it from the shared `peers` while the
     * other seam stays Woven) can prove it. An overriding harness drops [joiner] from the roster,
     * leaving [host] Woven, then returns `true`, and MUST also declare [ObligationDeclaration.Proven]
     * via [membershipDrainDeclaration].
     */
    public open suspend fun injectMembershipDrain(host: Seam, joiner: Seam): Boolean = false

    /**
     * What this harness says about the membership-drain obligation — the accountability analog of
     * [midSessionDeathDeclaration] for the [injectMembershipDrain] hook.
     *
     * The base default is [ObligationDeclaration.Gap] on the umbrella ([CapabilityGaps.MEMBERSHIP_DRAIN]):
     * an un-overridden harness (one that leaves [injectMembershipDrain] at its default `false`) is
     * tracked by default, never silently green. [membershipDrainDeclarationIsHonest] enforces the
     * pairing. See [ObligationDeclaration] for what each arm costs and what it cannot detect.
     */
    public open fun membershipDrainDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.MEMBERSHIP_DRAIN)

    /**
     * Inject a **self-dial at BOTH ends**: make [host] *and* [joiner] each resolve a connection whose
     * remote identity is its OWN [Seam.selfId] — the #1466 class. A symmetric advertise+browse fabric
     * is delivered its own advertisement (real Bonjour/mDNS/`NWBrowser` returns a device's own service
     * to its own browser), dials it, and the resulting connection resolves to `selfId`. Each seam's
     * self-connection guard MUST drop its own. Return `true` only if the harness injected at **both**
     * ends; `false` (the default) means "this harness cannot inject a self-dial", and
     * [selfDialIsRejected] early-returns without asserting.
     *
     * **Both ends, and why the hook took only a host until #2601.** A role-split fabric ships two
     * different `Seam` implementations behind one harness, so a self-dial proven on `host` proves at
     * most half of what the harness ships — and the other half is what a joining device runs. Taking
     * both ends is what makes the joiner arms of [selfDialIsRejected] reachable at all; it is the same
     * shape [injectMidSessionDeath] and [injectMembershipDrain] already have, so no harness meets a
     * new concept. Every in-tree harness that declared [ObligationDeclaration.Proven] could inject at
     * both ends, so widening it cost no coverage — but a future harness that can dial only one end
     * must return `false` and declare a [ObligationDeclaration.Gap] rather than injecting one end and
     * returning `true`, which would make the other end's arms silently vacuous.
     *
     * **The honest limit.** The suite cannot check that a harness really dialled the end it was
     * handed: a *correctly* guarded self-dial leaves no trace at either end, by construction, which is
     * the same reason [selfDialDeclaration] has no refutation for its `NotConstructible` arm. A
     * harness that dials the host twice and returns `true` is indistinguishable from one that dials
     * both. What the signature buys is that the joiner is *named* — an omission has to be written.
     * The hook receives the pair after hosting and joining, not a fresh, peerless seam. A green
     * [selfDialIsRejected] therefore does not prove that self-dial cannot cause the first
     * [SeamState.Weaving] to [SeamState.Woven] transition; its KDoc also names the roster blind spot.
     *
     * This is a **harness** capability, not a fabric [SeamCapabilities] flag — mirroring
     * [injectMidSessionDeath]. Only a harness that can make a live seam see a connection to its own
     * `selfId` (e.g. the `FakeNwRadio` self-endpoint delivery added for #1485) can prove it; a
     * relay/2-peer harness with no self-discovery cannot self-dial at all and leaves this `false`.
     * It is deliberately **opt-in** rather than a required abstract: a required hook would force every
     * fabric subclass to implement a self-dial many structurally cannot perform. Accountability is
     * preserved exactly as [injectMidSessionDeath]'s is — an un-overriding harness is *tracked*, never
     * silently green, via [selfDialDeclaration] and [selfDialDeclarationIsHonest].
     *
     * A harness that overrides this to `true` MUST also declare [ObligationDeclaration.Proven] via
     * [selfDialDeclaration].
     */
    public open suspend fun injectSelfDial(host: Seam, joiner: Seam): Boolean = false

    /**
     * Offer each end a distinct newcomer claiming its incumbent's id, then disconnect the newcomer.
     * Return `true` only when both injections fired. The rig must assert distinct device handles,
     * count actual collision refusals, and check the roster while the newcomer is still connected.
     * Counting offered callbacks or inspecting the final roster alone does not prove a refusal.
     * The suite then checks incumbent delivery at both ends. Defaults to no injection.
     */
    public open suspend fun injectDuplicatePeerId(host: Seam, joiner: Seam): Boolean = false

    /**
     * Offer each end a newcomer announcing a blank id, then disconnect it. As with
     * [injectDuplicatePeerId], the rig must count actual blank refusals and check the roster
     * before disconnect, so accepting then removing a blank entry cannot pass.
     */
    public open suspend fun injectBlankPeerId(host: Seam, joiner: Seam): Boolean = false

    /**
     * Whether [injectDuplicatePeerId] can exercise the obligation. `NotConstructible` cross-checks
     * the hook and requires a reason; there is no universal stimulus to refute that reason.
     *
     * @sample us.tractat.kuilt.conformance.samples.identityInjectionHarness
     */
    public open fun duplicatePeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.DUPLICATE_PEER_ID)

    /** Same declaration contract as [duplicatePeerIdDeclaration], for blank announcements. */
    public open fun blankPeerIdDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.BLANK_PEER_ID)

    /**
     * What this harness says about the self-dial obligation — the accountability analog of
     * [midSessionDeathDeclaration] for the [injectSelfDial] hook.
     *
     * The base default is [ObligationDeclaration.Gap] on the umbrella ([CapabilityGaps.SELF_DIAL]): an
     * un-overridden harness (one that leaves [injectSelfDial] at its default `false`) is tracked by
     * default, never silently green. [selfDialDeclarationIsHonest] enforces the pairing.
     *
     * **No refutation, and deliberately said out loud** — as for [membershipDrainDeclaration]. Refuting
     * a [ObligationDeclaration.NotApplicable.NotConstructible] reason needs a stimulus the suite can
     * apply unaided, and only [midSessionDeathDeclaration] has one (making the counterpart depart). A
     * self-dial has no universal stimulus at all, so that arm here buys the hook-consistency check and
     * the prose toll and nothing else. No in-tree harness declares it for this obligation today; if one
     * does, its reason is all a reader gets.
     */
    public open fun selfDialDeclaration(): ObligationDeclaration =
        ObligationDeclaration.Gap(CapabilityGaps.SELF_DIAL)

    /**
     * Make [joiner] **depart** [host]'s session — the stimulus
     * [ObligationDeclaration.NotApplicable.NotConstructible] is refuted with on
     * [midSessionDeathDeclaration]: that arm's reason is always some form of *"a peer going away here
     * is a drain, not a tear"*, and the suite makes a peer go away and watches.
     *
     * Returns `true` if the harness performed a departure. The default closes [joiner], which is the
     * universal one — **but a harness whose handed-back joiner cannot depart by being closed MUST
     * override this with the stimulus its own declared reason names.** That is not hypothetical and it
     * is why this hook exists: `MuxServerLoomConformanceTest` hands back a `NamedMux` channel view,
     * and a per-channel close is a **local unsubscribe with no wire representation** — it ends that
     * view and reaches the base connection, and therefore the survivor, not at all. So
     * `joiner.close()` departs nobody (#2665), and the harness's reason names *"killing the client's
     * base seam"*, a different stimulus entirely. Under the default the refutation would have
     * concluded "the survivor stayed live" from a stimulus that never landed.
     *
     * (Under #2372 that view did not even reach `Torn`, so the hole was two deep; the view now latches
     * its own terminal state, and this half of it — that closing one channel is invisible to the other
     * end — survives untouched. Fixing the local half did not fix this one.)
     *
     * [midSessionDeathDeclarationIsHonest] therefore asserts the departure **was observed in the
     * survivor's roster** before concluding anything from the absence of a tear. A harness that cannot
     * make its counterpart depart cannot refute the arm, and must declare
     * [ObligationDeclaration.Gap] instead.
     */
    protected open suspend fun departCounterpart(host: Seam, joiner: Seam): Boolean {
        joiner.close()
        return true
    }

    /**
     * Tracking URL for **why this fabric names no frame ceiling** — the accountability analog of
     * [midSessionDeathDeclaration] for [us.tractat.kuilt.core.Seam.maxPayloadBytes] (#2069).
     *
     * **Deliberately still a `String?`, and not an [ObligationDeclaration] (#2568).** The other three
     * hooks were converted because their two states could not express "by design"; this one is a
     * different animal on every axis that made the conversion worth it. Its selector is a *value the
     * fabric publishes* rather than a harness hook, so there is no injection whose return value could
     * cross-check an arm — [ObligationDeclaration.NotApplicable.ContractDiffers] has nothing to
     * demonstrate and [ObligationDeclaration.NotApplicable.NotConstructible] nothing to refute, which
     * would leave both arms as exactly the self-certified opt-out that type exists to refuse. Its
     * default is a *doc anchor*, not an issue umbrella, precisely because `null` is usually the honest
     * answer here rather than a shortfall (see below) — so there is no false-gap population to migrate,
     * which is what #2568 was about. And the pairing already binds in **both** directions, which is the
     * accountability the by-design arms were added to supply elsewhere: publishing a number requires
     * this to be cleared, so it cannot be left behind as an opt-out.
     *
     * The base default is a **non-null** umbrella ([CapabilityGaps.PAYLOAD_BUDGET]), so a fabric
     * that publishes nothing is *declared*, never silently green; a fabric that publishes a number
     * MUST override this to `null`/blank, and is then held to that number by
     * [payloadOfExactlyTheBudgetIsCarried] and [overBudgetAddressedSendIsRefusedNotLeaked].
     * [payloadBudgetObligationIsTrackedWhenUnpublished] enforces the pairing in **both**
     * directions.
     *
     * **This is deliberately not a [SeamCapabilities] flag**, though #2069 first asked for one.
     * Every `false` flag there is a contract *shortfall* for which [everyFalseCapabilityDeclaresAGap]
     * demands a per-fabric issue URL — but `maxPayloadBytes == null` is the *honest* answer from a
     * fabric with no wire limit to name, so a flag would have demanded a permanently-open issue from
     * nearly every subclass of this suite. The hook's shared umbrella default costs those fabrics
     * nothing while still making the one real hazard — a fabric enforcing a ceiling it does not
     * publish — a declaration somebody has to write down.
     */
    public open fun payloadBudgetGap(): String? = CapabilityGaps.PAYLOAD_BUDGET

    /**
     * What this harness says about `Seam.flush` for the **current** pair. Called after the pair is
     * connected, so a [FlushFixture.Holdable] can hand back the holds on the link it just wove.
     *
     * The default says the fabric answers `FlushOutcome.Unsupported`, and
     * [flushDeclarationIsHonest] checks that it does. A default rather than an abstract member because
     * it cannot go stale in the flattering direction: a fabric that starts answering `Drained` reds
     * here until its harness picks an arm that holds it to that. The in-memory reference cannot exhibit
     * a held send, so [FlushFixture.Holdable] is what makes the suite able to fail; see [FlushFixture].
     */
    public open fun flushFixture(): FlushFixture = FlushFixture.Unsupported(CapabilityGaps.FLUSH)

    /**
     * Drive [newLoomPair] to a connected host/joiner pair and hand both live [Seam]s to
     * [block]. Hosts and joins **concurrently** — a role-split server Loom's host() suspends
     * until a joiner connects, so the two must run at once; in-process (loom, loom) fabrics
     * are unaffected. [block] runs inside the connecting `coroutineScope`.
     * It receives the seams only after both calls return; neither the block nor the monitors can
     * observe their earlier state transitions. This is not a fixture for self-dial before a real
     * peer joins (see [selfDialIsRejected]).
     */
    protected suspend fun TestScope.connectedPair(
        block: suspend CoroutineScope.(host: Seam, joiner: Seam) -> Unit,
    ): Unit = wovenPair(Rendezvous.New(Pattern("host")), Rendezvous.Existing(joinTag()), block)

    /** [connectedPair], weaving the host as [hostRendezvous] and the joiner as [joinerRendezvous]. */
    private suspend fun TestScope.wovenPair(
        hostRendezvous: Rendezvous,
        joinerRendezvous: Rendezvous,
        block: suspend CoroutineScope.(host: Seam, joiner: Seam) -> Unit,
    ) {
        val (hostLoom, joinerLoom) = newLoomPair(this)
        coroutineScope {
            val hostDeferred = async { hostLoom.weave(hostRendezvous) }
            val joinerDeferred = async { joinerLoom.weave(joinerRendezvous) }
            val host = hostDeferred.await()
            val joiner = joinerDeferred.await()
            // Continuous contract monitor (#1490): a LIVE seam must include its own selfId in its roster
            // for the whole test, not just the single snapshot `peersReportsSelfIdAndAtLeastTwoAfterJoin`
            // checks. This is the #1466 upgrade — the self-connection bug shrank a survivor's roster to
            // {theOtherPeer} while it stayed Woven. `peers` is a StateFlow, so the collector catches a
            // *persistent* self-eviction on a live seam, not necessarily a transient sub-scheduling drop
            // (see the class KDoc's "Continuous contract monitor" for the honest limit).
            val monitors = listOf(
                launch { monitorSelfAlwaysInPeers(host) },
                launch { monitorSelfAlwaysInPeers(joiner) },
            )
            try {
                block(host, joiner)
            } finally {
                monitors.forEach { it.cancel() }
                // Tear BOTH seams down at test end. A fabric that treats peer loss as *recoverable*
                // (e.g. NwSeam since #1513 re-forms Woven→Weaving instead of tearing) leaves the survivor
                // seam's background work re-arming — its redial loop keeps dialling the departed peer. If
                // that loop is not cancelled, runTest's terminal `advanceUntilIdle` spins on the re-arming
                // timer forever (an OOM/hang). close() cancels the seam's scope and is idempotent, so this
                // is safe for a seam a test already closed.
                //
                // BOUNDED best-effort cleanup: `withContext(NonCancellable)` shields it from the outer
                // cancellation so it always runs (even if `block` failed); `withTimeoutOrNull(2s)` bounds a
                // close() that can WEDGE on a dead transport (e.g. a WS close handshake) so one bad fabric
                // can't hang every conformance test; the `try`/`catch` tolerates a close error. A timeout or
                // error here is deliberately swallowed — teardown is best-effort, and any real close bug
                // surfaces in the dedicated close-obligation tests, not here.
                //
                // The guard sits OUTSIDE the bound and is a plain `catch (Throwable)`, not a
                // `runCatchingCancellable` inside it (#1803). `withTimeoutOrNull` already absorbs its OWN
                // timeout; what it rethrows is a `CancellationException` the fabric's `close` minted itself
                // (`e.coroutine !== coroutine`). Inside the shield ours is never cancelled, so that is the
                // only kind reachable — and letting it out would escape the whole `NonCancellable` block,
                // skip the second close, and throw from this `finally`, masking the test's real failure.
                withContext(NonCancellable) {
                    try {
                        withTimeoutOrNull(2.seconds) { host.close() }
                    } catch (_: Throwable) {
                        // Best-effort: the joiner below must still be torn down.
                    }
                    try {
                        withTimeoutOrNull(2.seconds) { joiner.close() }
                    } catch (_: Throwable) {
                        // Best-effort: teardown must never fail the test it is cleaning up after.
                    }
                }
            }
        }
    }

    /**
     * Assert `selfId ∈ peers` on a live (non-[SeamState.Torn]) [seam] for the whole test. Because `peers`
     * is a [kotlinx.coroutines.flow.StateFlow], this observes the latest value at each resumption, not
     * every write — a *persistent* live-seam self-eviction is reliably caught; a transient drop overwritten
     * before the collector resumes may be missed (see the class KDoc).
     *
     * **Scoped to non-Torn, and that scope is now narrower than it looks.** A Torn seam has left the
     * session, so this monitor says nothing about it — but [peersCollapseToSelfIdWhenTorn] does, and it
     * requires the *stronger* thing: a torn seam's roster is exactly `{ selfId }`, so `selfId` is in it
     * there too. What the scope actually buys is only that a fabric whose `peers` is a shared
     * mesh-registry view may drop the departed member from **other** seams' rosters, and that the two
     * obligations do not fight over the instant of the tear. (Until #1849 the reference `InMemoryLoom`
     * dropped `selfId` from its own torn seam's roster and this scope was what tolerated it; it no
     * longer does, and every fabric declaring `collapsesPeersOnTear = false` is a tracked bug.)
     */
    private suspend fun monitorSelfAlwaysInPeers(seam: Seam) {
        seam.peers.collect { peers ->
            if (seam.state.value !is SeamState.Torn) {
                assertTrue(
                    seam.selfId in peers,
                    "a live seam's peers must ALWAYS contain its own selfId (${seam.selfId.value}); " +
                        "got ${peers.map { it.value }}",
                )
            }
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Core obligations — UNGATED. No capability flag may suppress any of these.
    //
    //  Each is split into an `internal` body helper + a thin `@Test` wrapper. The
    //  body helper carries the assertions; the meta-test in the ungated-core test
    //  invokes the bodies against a hostile-`capabilities()` harness to prove the
    //  bodies never consult `capabilities()`. Keeping the helpers as plain
    //  `suspend fun (scope: TestScope)` (not member extensions) lets the meta-test
    //  compose them all inside ONE `runTest`, which is correct on wasmJs/JS where a
    //  bare per-obligation `runTest` returns an un-awaited Promise.
    // ─────────────────────────────────────────────────────────────────────────

    // ── (1) host yields a usable Seam with a non-empty selfId — BOTH ends ────
    //
    // **Both ends are checked (#2601), for the reason `sendToSelfIsRefused` gives:** a role-split
    // fabric is two different implementations behind one suite, so asserting only on `host` proves
    // at most half of what the harness under test actually ships — and the other half is the one a
    // joining phone runs.
    //
    // **Where the joiner arm can fail.** `selfId` is minted on the *join* path, which on every
    // role-split fabric is a different code path from the host's: a `LinkSeam` joiner takes the id
    // its handshake resolved, a `MeshSeam` host takes the one its Loom minted. The two ends of the
    // same fabric can and do disagree about where an id comes from, so this is not the
    // fixture-vacuity shape [JoinerRosterOrigin] describes — nothing about a shared in-process
    // backend makes an empty joiner id unreachable, because no fixture supplies the id at all.

    internal suspend fun runHostYieldsUsableSeam(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            assertAll(
                { assertFalse(host.selfId.value.isEmpty(), "host selfId must be non-empty") },
                { assertFalse(joiner.selfId.value.isEmpty(), "joiner selfId must be non-empty") },
            )
        }

    @Test
    public fun hostYieldsUsableSeamWithNonEmptySelfId(): TestResult =
        runTest { runHostYieldsUsableSeam(this) }

    // ── (2) broadcast delivers to the counterparty — in BOTH directions ─────
    //
    // **Both directions are checked (#2601), for the reason `sendToSelfIsRefused` gives:** a
    // role-split fabric is two different implementations behind one suite (websocket hosts a
    // `MeshSeam` and joins a `LinkSeam`), so a host-only broadcast proves at most half of what the
    // harness under test ships — and the untested half is the one a joining phone runs. Until this
    // row gained its second direction, no in-tree harness had ever carried a frame *from* a joiner.
    //
    // **The method keeps its `FromHost` name deliberately.** It is the identifier #2591 and #2601
    // name this row by, and a fabric's gap declarations and this suite's own cross-references key on
    // it; renaming it for accuracy would trade traceability for prose. The body is the contract.
    //
    // **Where the joiner arm can fail.** Nothing in any fixture delivers a frame — one has to
    // traverse whatever the joiner's outbound path is, and on every role-split fabric that path is
    // different code from the host's (a `LinkSeam` writes its socket; a `MeshSeam` fans out over a
    // registry). On a harness whose two ends share one in-process backend both directions run the
    // same dispatch, so the arm is *weak* there — not vacuous, since it is still the only thing
    // exercising the joiner's own send-side guards and its sender attribution, but weak, and
    // [joinerRosterOrigin]'s `FilledByConstruction` is where a harness says so.
    //
    // **Honest limit: a joiner that delivers NOTHING wedges rather than reds.** The await is
    // unbounded on purpose. A virtual-time bound here is the trap #2601's lifecycle slice hit on
    // `NwBridgeLoopbackConformanceTest`, whose weave runs on a real dispatcher: while the collector
    // waits on a real socket callback `runTest` finds nothing to run, spends the entire budget, and
    // reds a seam that was never broken. So a silent drop reports as `runTest`'s wedge backstop
    // rather than as a named assertion — proven, not merely claimed, by the wedge probes in
    // `SymmetricDeliveryObligationRigTest`.

    internal suspend fun runBroadcastDeliversToJoinedPeer(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            val receivedByJoiner = async { joiner.incoming.take(1).toList() }

            val toJoiner = byteArrayOf(10, 20, 30)
            host.broadcast(toJoiner)
            val joinerFrames = receivedByJoiner.await()

            // The reverse collector starts only after the forward direction has settled, so each
            // direction gets its own trajectory — the sequencing #2601 gave
            // `incomingCompletesWhenSeamCloses` while its waits still had virtual budgets. Distinct
            // payloads keep a cross-direction leak visible.
            val receivedByHost = async { host.incoming.drop(joinHandshakeFramesAtHost()).take(1).toList() }

            val toHost = byteArrayOf(40, 50, 60)
            joiner.broadcast(toHost)
            val hostFrames = receivedByHost.await()

            // Batched: a fabric failing the host direction would otherwise never reach the joiner
            // arms that are the point of this row. Indexed reads are null-safe so a short list reds
            // its own arm instead of throwing out of the batch.
            assertAll(
                { assertEquals(1, joinerFrames.size, "the host's broadcast must deliver exactly one frame") },
                {
                    assertTrue(
                        joinerFrames.firstOrNull()?.toByteArray()?.contentEquals(toJoiner) == true,
                        "payload must match",
                    )
                },
                { assertEquals(host.selfId, joinerFrames.firstOrNull()?.sender, "sender must be the host") },
                {
                    assertEquals(
                        1,
                        hostFrames.size,
                        "the JOINER's broadcast must reach the host — exactly one frame; got ${hostFrames.size}",
                    )
                },
                {
                    assertTrue(
                        hostFrames.firstOrNull()?.toByteArray()?.contentEquals(toHost) == true,
                        "the JOINER's broadcast must carry its payload to the host — a role-split " +
                            "fabric ships a different Seam on each end, so the host's outbound path " +
                            "proves nothing about this one (#2601). Got " +
                            "${hostFrames.firstOrNull()?.toByteArray()?.toList()}",
                    )
                },
                {
                    assertEquals(
                        joiner.selfId,
                        hostFrames.firstOrNull()?.sender,
                        "the JOINER's broadcast must be attributed to the joiner at the host",
                    )
                },
            )
        }

    @Test
    public fun broadcastFromHostDeliversToJoinedPeer(): TestResult =
        runTest { runBroadcastDeliversToJoinedPeer(this) }

    // ── (3) incoming preserves send order to a single collector ─────────────
    //
    // UNGATED CORE, and there is deliberately **no capability flag** for it (#2304). There used to be
    // one — `SeamCapabilities.ordersDelivery`, "FIFO to a single collector" — read by nothing, while
    // this obligation sat here in the ungated block. The contradiction was not merely cosmetic: a
    // fabric that declared `ordersDelivery = false` and supplied a gap URL, the whole documented
    // workflow for a shortfall, was still held to this property and still failed — so the flag's only
    // legitimate value was unreachable, and declaring it bought a permanently-open tracking issue and
    // nothing else. The flag was deleted rather than this obligation moved out of core, because
    // ordering is a property of the `Seam.incoming` CONTRACT rather than a transport-shaped
    // limitation a fabric may honestly lack: `incoming` is one flow of frames from one session, and a
    // consumer that must reorder them has been handed a different data structure. No in-tree fabric
    // declared it `false`. A fabric that cannot deliver in order is non-conforming, full stop.

    //
    // **Both directions are checked (#2601).** Ordering is a property of a *write path*, and a
    // role-split fabric has two of them: a client's single socket write loop and a server's per-peer
    // fan-out are different code, and one can batch, coalesce or parallelise while the other stays
    // FIFO. Asserting only host→joiner leaves the direction a joining phone actually drives untested.
    //
    // **Where the joiner arm can fail.** Sequence and delivery order are minted by the *receiving*
    // side's spool and produced by the *sending* side's write path, neither of which any fixture
    // supplies; on a role-split fabric the reverse path is a different implementation. The arm is
    // weak on a shared in-process harness, where both directions run one dispatch under one lock —
    // that is the [joinerRosterOrigin] vacuity shape one level over, and the same declaration
    // records it.
    //
    // **Same honest limit as (2):** the awaits are unbounded, so a joiner that delivers *nothing*
    // wedges rather than reds. See (2) for why a virtual-time bound is not the fix.

    internal suspend fun runIncomingPreservesSendOrder(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            val receivedByJoiner = async { joiner.incoming.take(5).toList() }

            repeat(5) { i -> host.broadcast(byteArrayOf(i.toByte())) }
            val joinerFrames = receivedByJoiner.await()

            // Reverse direction, started after the forward one settles — see (2). The payloads are
            // offset by [REVERSE_ORDER_BASE] so a frame that leaked across directions is legible in
            // the failure message rather than passing as the right index.
            val receivedByHost = async { host.incoming.drop(joinHandshakeFramesAtHost()).take(5).toList() }

            repeat(5) { i -> joiner.broadcast(byteArrayOf((REVERSE_ORDER_BASE + i).toByte())) }
            val hostFrames = receivedByHost.await()

            assertAll(
                { assertEquals(5, joinerFrames.size, "the host's five broadcasts must all arrive") },
                {
                    joinerFrames.forEachIndexed { i, f ->
                        assertTrue(
                            f.toByteArray().contentEquals(byteArrayOf(i.toByte())),
                            "host→joiner frame $i payload",
                        )
                    }
                },
                { assertEquals(5, hostFrames.size, "the joiner's five broadcasts must all arrive at the host") },
                {
                    hostFrames.forEachIndexed { i, f ->
                        assertTrue(
                            f.toByteArray().contentEquals(byteArrayOf((REVERSE_ORDER_BASE + i).toByte())),
                            "joiner→host frame $i payload — Seam.incoming is one ordered flow of frames " +
                                "from one session on BOTH ends, and the joiner's write path is a " +
                                "different implementation from the host's on every role-split fabric " +
                                "(#2601). Got ${f.toByteArray().toList()}",
                        )
                    }
                },
            )
        }

    @Test
    public fun incomingPreservesSendOrderToSingleCollector(): TestResult =
        runTest { runIncomingPreservesSendOrder(this) }

    // ── (4) peers reports selfId and ≥2 after a join — on BOTH ends ─────────
    //
    // `Seam.peers` is symmetric by contract: a `Seam` is "one peer's *symmetric* view of a session",
    // there is no client/server split at this layer, and `peers`' own KDoc makes `size > 1` the
    // reliable sentinel for "at least one remote peer is connected" without qualifying which end is
    // asking. Until #2591 the `≥ 2` half was asserted on the **host only** — the joiner was checked
    // for its own `selfId`, which a roster of exactly `{ selfId }` passes trivially. So a fabric whose
    // joiner never learns its counterparty *at all* was conformant.
    //
    // That is not hypothetical. A `:kuilt-nearby` joiner did exactly this on real hardware: `join()`
    // recorded its own id and the endpoint→peer binding but never put the **host's** `PeerId` into any
    // roster flow, so on two devices it reported `peers == { selfId }` forever, never left `Weaving`,
    // and could never complete `incoming` on a remote disconnect (`disconnectLoop`'s tear is gated on
    // `Woven`). Three shipped symptoms, and this suite was green throughout.
    //
    // **The obligation is "at least one REMOTE", not "the counterparty by id", and the weaker
    // statement is deliberate.** #2591 asked for the stronger one — each end contains the *other's*
    // `selfId` — and it is wrong as stated: a fabric may label a peer provisionally and reconcile the
    // real id asynchronously, so `joiner.selfId in host.peers` is simply false at the instant the pair
    // connects. `WebRTC`'s host is that fabric (it advertises a locally-minted `peer-…` until the ID
    // exchange completes), measured under #2304 and recorded on `survivorStopsAdvertisingADepartedPeer`
    // below. Given the `selfId ∈ peers` assertion alongside it, "advertises a non-self peer" is exactly
    // as strong as `size >= 2` and says what it means; the id-level statement belongs to an obligation
    // that can await reconciliation, not to this snapshot.
    //
    // **Where the joiner arm can and cannot fail — read `joinerRosterOrigin()` before trusting a
    // green.** On a harness whose two ends share one in-process backend the joiner's roster is filled
    // by construction, so this arm is satisfied whether or not the join path records anything. That
    // is the #2240/#2247 vacuity shape and it is what hid the Nearby defect for as long as it existed.
    // It is not silently tolerated here: every harness declares which case it is via
    // [joinerRosterOrigin], naming the mechanism that admits the remote or what fills the roster
    // instead, and [joinerRosterOriginIsDeclaredAndHonest] refuses a declaration that costs nothing.
    // See [JoinerRosterOrigin] for what each arm cannot detect.

    internal suspend fun runPeersReportsSelfIdAndAtLeastTwo(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            // Batched, because the four are independent facts about two different seams and a
            // sequential run would cost a reader three quarters of the diagnosis: a fabric failing on
            // the host never reaches the joiner assertions that are the point of this obligation.
            assertAll(
                { assertTrue(host.selfId in host.peers.value, "host peers must include its own selfId") },
                { assertTrue(joiner.selfId in joiner.peers.value, "joiner peers must include its own selfId") },
                {
                    assertTrue(
                        (host.peers.value - host.selfId).isNotEmpty(),
                        "the HOST must advertise at least one remote peer after a join (peers ≥ 2); got " +
                            "${host.peers.value.map { it.value }}, selfId ${host.selfId.value}",
                    )
                },
                {
                    assertTrue(
                        (joiner.peers.value - joiner.selfId).isNotEmpty(),
                        "the JOINER must advertise at least one remote peer after a join (peers ≥ 2) — " +
                            "Seam.peers is symmetric, so a joiner stuck at { selfId } has not joined " +
                            "anything it can name, however well the host sees it (#2591). It also never " +
                            "leaves Weaving and never completes incoming on a remote disconnect. Got " +
                            "${joiner.peers.value.map { it.value }}, selfId ${joiner.selfId.value}",
                    )
                },
            )
        }

    @Test
    public fun peersReportsSelfIdAndAtLeastTwoAfterJoin(): TestResult =
        runTest { runPeersReportsSelfIdAndAtLeastTwo(this) }

    // ── (5) close is idempotent — calling twice must not throw, on BOTH ends ─
    //
    // **Both ends are checked (#2601).** A role-split fabric ships a different `Seam` on each end,
    // and a close path that latches close-once on one is no evidence about the other.
    //
    // **The joiner is deliberately closed AFTER the host, and that is the harder path, not a
    // weaker one.** Its remote is already gone, which is exactly where an implementation reaches
    // for a bounded or retrying teardown and where a second close is most likely to find state the
    // first one moved. `closeDoesNotReportFailureAsCancellation` closes the joiner in the same
    // order and says the same thing about why.
    //
    // **Where the joiner arm can fail.** Nowhere is idempotency supplied by a fixture — it is a
    // property of the seam's own close-once latch, which every implementation writes for itself.
    // The in-process harnesses are not vacuous here; they simply happen to pass.

    internal suspend fun runCloseIsIdempotent(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            host.close()
            host.close() // must not throw
            joiner.close()
            joiner.close() // must not throw either
        }

    @Test
    public fun closeIsIdempotent(): TestResult =
        runTest { runCloseIsIdempotent(this) }

    // (6) removed: checking the variant of Loom.availability() was a tautology. The sealed
    // FabricAvailability type and the compiler's exhaustiveness check already cover the variants;
    // accepting all of them tests no availability behaviour. See #2554.

    // ── (7) state is Woven after host and joiner both return ─────────────────

    internal suspend fun runStateIsWovenAfterConnect(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            // Both sides must reach Woven — await in case a radio fabric needs a tick.
            assertIs<SeamState.Woven>(
                host.state.first { it is SeamState.Woven },
                "host state must be Woven",
            )
            assertIs<SeamState.Woven>(
                joiner.state.first { it is SeamState.Woven },
                "joiner state must be Woven",
            )
        }

    @Test
    public fun stateIsWovenAfterConnect(): TestResult =
        runTest { runStateIsWovenAfterConnect(this) }

    // ── (8) host state is Woven even before any peer joins ───────────────────

    internal suspend fun runHostStateIsWovenEvenAlone(scope: TestScope): Unit =
        scope.connectedPair { host, _ ->
            // Relay fabrics are Woven at construction; radio fabrics on first connect.
            // Either way, after the connection completes, host must be Woven.
            val hostState = host.state.first { it is SeamState.Woven }
            assertIs<SeamState.Woven>(hostState, "host state must be Woven")
        }

    @Test
    public fun hostStateIsWovenEvenAlone(): TestResult =
        runTest { runHostStateIsWovenEvenAlone(this) }

    // ── (9) close drives state to Torn(Normal) — on BOTH ends ───────────────
    //
    // **Both ends are checked (#2601), and this row was held back on #2372 until now.** `SeamState` is
    // symmetric — there is no client/server split at this layer — and a joiner that never latches
    // `Torn` wedges every `state.first { it is Torn }` waiter on the joining device while the host
    // looks perfectly healthy. That is the first of the three shipped `:kuilt-nearby` symptoms #2591
    // records. The arm was written and red on a real in-tree harness:
    // `MuxServerLoomConformanceTest` hands back a `NamedMux` channel view as its joiner, and
    // `MuxBase.ChannelView` used to delegate `state`/`peers` to a base connection that is still alive,
    // so `joiner.state` read `Woven` after `joiner.close()`. Since #2372 a channel view owns its own
    // `SeamState` and its own roster, so the hold is discharged and the arm lands here.
    //
    // Two sibling rows were held back by the same one value, and only that one, and land in the same
    // slice: `stateStaysTornAfterClose` and `peersCollapseToSelfIdWhenTorn`.
    //
    // What #2372 did NOT unblock is `survivorStopsAdvertisingADepartedPeer` on that harness: a
    // per-channel close still has no wire representation, so the hub keeps advertising a client that
    // told it nothing. Tracked separately as #2665 — do not read this comment as saying every mux gap
    // is closed.
    //
    // **The host's state is read BEFORE the joiner closes, and the deviation from the assertion this
    // comment used to prescribe is deliberate.** That sketch batched two `state.value` reads *after*
    // both closes, which would have made this row — UNGATED CORE — depend on the host's terminal
    // `Torn` surviving another seam's `close()`. That is a real and separate obligation, it is
    // `stateStaysTornAfterClose`, and it is **capability-gated** on `staysTornAfterClose`: a fabric
    // legitimately declaring that flag `false` would start failing ungated core here, for a property
    // it had declared a tracked gap on. Reading each end's state immediately after its own close keeps
    // the two obligations disjoint and keeps the host arm's meaning byte-identical to the host-only
    // form, which is what makes a red here attributable to the new direction.
    //
    // **The joiner is closed AFTER the host, and that is the harder path** — its remote is already
    // gone, which is where an implementation reaches for a bounded or retrying teardown.
    // `closeIsIdempotent` and `closeDoesNotReportFailureAsCancellation` close in the same order and
    // say the same thing about why.
    //
    // **Where the joiner arm can fail.** Nothing in a fixture supplies a `Torn` latch — it is the
    // seam's own close-once state write, which every implementation writes for itself, and a
    // role-split fabric writes twice. The arm is weakest on a harness whose two ends are one class
    // (it then re-proves the host's latch on a second instance) and strongest on a decorator or view
    // that delegates `state` to something still live — which is exactly the shape that red on
    // `MuxServerLoomConformanceTest`.

    internal suspend fun runCloseDrivesStateTornNormal(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            host.close()
            val hostState = host.state.value
            joiner.close()
            val joinerState = joiner.state.value

            // Batched: the two are independent facts about two different seams, and a sequential run
            // would cost a reader the joiner diagnosis that is the point of this arm.
            assertAll(
                { assertIs<SeamState.Torn>(hostState, "state must be Torn after close()") },
                {
                    assertIs<SeamState.Torn>(
                        joinerState,
                        "the JOINER's state must be Torn after close() too (#2601) — a role-split " +
                            "fabric ships a different Seam on each end, and a joiner that never " +
                            "latches Torn wedges every `state.first { it is Torn }` waiter on the " +
                            "joining device while the host looks healthy. Got $joinerState",
                    )
                },
            )
        }

    @Test
    public fun closeDrivesStateTornNormal(): TestResult =
        runTest { runCloseDrivesStateTornNormal(this) }

    // ── (10) sendTo an absent peer throws PeerNotConnected ───────────────────
    //
    // UNGATED CORE. An id no fabric has ever heard of must be reported as absent, not delivered to
    // whoever happens to be reachable.
    //
    // **Both ends are checked (#2601), and the joiner half is the one with a shipped counterexample.**
    // `sendToSelfIsRefused`'s comment records what a 2-peer link did before #2428: `LinkSeam` and
    // `WebRTCPeerLink` resolved "somebody" to *the remote*, because a link's wire has exactly one
    // addressee and no fabric-level roster stood between the call and the write. That is a **joiner**
    // shape — a role-split fabric hosts a `MeshSeam`, whose fan-out is keyed by id and structurally
    // cannot misdeliver, and joins a `LinkSeam`, whose write is unaddressed. So the half this row
    // never asserted is exactly the half where the failure lives.
    //
    // **Where the joiner arm can fail.** Nothing in a fixture supplies a refusal: it is the joiner's
    // own `peer !in _peers` guard, and there is no roster any harness can seed that contains
    // `phantom`. That makes this row unlike the roster obligations, whose joiner arms a shared
    // registry satisfies by construction ([JoinerRosterOrigin]) — a fixture can hand a joiner the
    // host's id, it cannot hand it a refusal. The arm is *weak* only in the narrower sense that a
    // harness whose two ends are one class re-proves the host's guard on a second instance, and
    // strongest where the joiner is a different implementation from the host.

    internal suspend fun runSendToAbsentPeerThrows(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            val phantom = PeerId("phantom-peer-not-in-session")

            // Captured rather than wrapped in `assertFailsWith`, for the reason
            // `runSendToSelfIsRefused` gives: [assertAll] takes plain (non-suspend) lambdas, so the
            // sends happen out here — and a seam that *completes* the send then reads as `null`
            // ("completed successfully"), which is the actual misdelivery this row forbids, rather
            // than as an opaque wrong-type mismatch. The host arm's meaning is unchanged: it still
            // says "the failure is a PeerNotConnected".
            val hostFailure = failureOf { host.sendTo(phantom, byteArrayOf(1)) }
            val joinerFailure = failureOf { joiner.sendTo(phantom, byteArrayOf(2)) }

            assertAll(
                {
                    assertIs<PeerNotConnected>(
                        hostFailure,
                        "sendTo an id that is in no roster must throw PeerNotConnected on the host. " +
                            "Got: ${hostFailure ?: "no exception — the send completed"}",
                    )
                },
                {
                    assertIs<PeerNotConnected>(
                        joinerFailure,
                        "sendTo an unaddressable id must throw PeerNotConnected on the JOINER too " +
                            "(#2601) — a role-split fabric joins a 2-peer link whose wire has exactly " +
                            "one addressee, so an unguarded joiner delivers the frame to the host and " +
                            "reports success. Got: " +
                            "${joinerFailure ?: "no exception — the send completed, i.e. it was misdelivered"}",
                    )
                },
            )
        }

    @Test
    public fun sendToAbsentPeerThrowsPeerNotConnected(): TestResult =
        runTest { runSendToAbsentPeerThrows(this) }

    // ── (10a) sendTo SELF is refused with IllegalArgumentException ───────────
    //
    // Contract from `Seam.sendTo`'s KDoc (#2428): an addressed send to this peer's own id is
    // refused with `IllegalArgumentException`. A self-send has no meaning at this layer —
    // `broadcast` is the loop-back surface — and the refusal is `require`, not [PeerNotConnected],
    // because `selfId` IS in `peers`: reporting the peer as absent would state something false.
    //
    // **The complement of `runSendToAbsentPeerThrows`, and the reason it did not cover this.** That
    // obligation addresses an id no fabric has ever heard of, so every implementation reaches its
    // roster miss and reports it. `selfId` passes the roster check on every fabric that keeps one,
    // and what happened next was whatever the implementation happened to do — three fabrics
    // (including the reference `InMemoryLoom`) refused with `require`, the rest did anything from a
    // misdelivery to the *other* peer (`LinkSeam`, `WebRTCPeerLink` — a 2-peer link resolves
    // "somebody" to the remote) to a false [PeerNotConnected] on a peer `peers` names. Both readings
    // were defensible against a contract that did not say, and nothing in this suite asked, so the
    // fabrics drifted apart in silence for as long as there have been fabrics.
    //
    // UNGATED CORE, deliberately, and #2428 turned down a capability flag for it. Every `false` flag
    // is an *opt-out*, and an opt-out is exactly the shape that let this drift: the first fabric that
    // found the guard inconvenient would declare the gap and the divergence would be back, tracked
    // instead of fixed. There is also no transport for which refusing is impossible — the check
    // reads two ids the seam already holds and never touches the wire.
    //
    // **Both ends are checked.** A role-split fabric is two different implementations behind one
    // suite (websocket hosts a `MeshSeam` and joins a `LinkSeam`), so asserting only on `host`
    // proves at most half of what the harness under test actually ships.
    //
    // **The preconditions are asserted, not assumed.** A refusal is a *throw*, and a seam that is
    // not live throws for reasons of its own — a `Torn` seam throws `IllegalStateException` from the
    // state check, and a harness whose pair never wove could satisfy this assertion without the
    // self-check existing at all. Pinning `Woven` and `selfId ∈ peers` first makes the rig prove it
    // fired.

    internal suspend fun runSendToSelfIsRefused(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            // Preconditions FIRST, and separately from the obligation: a green below means the
            // refusal was reached on a live seam whose roster really does name `selfId`.
            assertIs<SeamState.Woven>(
                host.state.first { it is SeamState.Woven },
                "precondition: the host must be Woven — a Torn seam refuses every send with " +
                    "IllegalStateException, which would satisfy nothing this obligation asks",
            )
            assertIs<SeamState.Woven>(
                joiner.state.first { it is SeamState.Woven },
                "precondition: the joiner must be Woven, for the same reason as the host",
            )
            assertAll(
                {
                    assertTrue(
                        host.selfId in host.peers.value,
                        "precondition: selfId must be IN peers (Seam.peers' initial-value invariant) — " +
                            "that is what makes this refusal distinct from PeerNotConnected; got " +
                            "${host.peers.value.map { it.value }}",
                    )
                },
                {
                    assertTrue(
                        joiner.selfId in joiner.peers.value,
                        "precondition: the joiner's selfId must be IN peers too; got " +
                            "${joiner.peers.value.map { it.value }}",
                    )
                },
            )

            // Captured rather than wrapped in `assertFailsWith`: [assertAll] takes plain (non-inline,
            // non-suspend) lambdas, so the suspending send has to happen out here. That is the better
            // shape anyway — a seam that *completes* the self-send yields `null`, which reads as
            // "completed successfully" instead of as an opaque wrong-type mismatch.
            val hostFailure = failureOf { host.sendTo(host.selfId, byteArrayOf(1)) }
            val joinerFailure = failureOf { joiner.sendTo(joiner.selfId, byteArrayOf(2)) }

            assertAll(
                {
                    assertIs<IllegalArgumentException>(
                        hostFailure,
                        "sendTo(selfId) must be REFUSED with IllegalArgumentException on the host — " +
                            "not delivered, not dropped, and not reported as PeerNotConnected " +
                            "(selfId IS in peers, so that would state something false). Use broadcast " +
                            "to loop back. Got: ${hostFailure ?: "no exception — the send completed"}",
                    )
                },
                {
                    assertIs<IllegalArgumentException>(
                        joinerFailure,
                        "sendTo(selfId) must be REFUSED with IllegalArgumentException on the joiner " +
                            "too — a role-split fabric ships a different Seam on each end, so the " +
                            "host's guard proves nothing about this one. Got: " +
                            "${joinerFailure ?: "no exception — the send completed"}",
                    )
                },
            )
        }

    /**
     * Run [block] and hand back whatever it threw, or `null` if it completed.
     *
     * `ensureActive()` is the discriminator the repo's exception discipline asks for: it rethrows
     * only when *this* coroutine really is cancelled, and falls through on a `CancellationException`
     * the seam minted itself — which `Seam.sendTo` forbids, and which must therefore be *reported*
     * as the wrong exception type rather than silently cancelling the suite.
     */
    private suspend fun failureOf(block: suspend () -> Unit): Throwable? =
        try {
            block()
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            failure
        }

    @Test
    public fun sendToSelfIsRefused(): TestResult =
        runTest { runSendToSelfIsRefused(this) }

    // ── (10b) close must not report a failure as a cancellation ──────────────
    //
    // Contract from `Seam.close`'s KDoc (#1826), the same obligation `sendTo`/`broadcast`/`Loom.weave`
    // carry: an implementation must not let a `CancellationException` out of `close` unless it is
    // signalling the CALLER's own cancellation. A caller cannot tell the two apart by type, so a
    // callee-minted one *cancels* the caller rather than failing it — no handler, no stack trace — and
    // every best-effort teardown loop in the tree stops at the first such peer, leaking the rest.
    //
    // UNGATED CORE: there is no fabric for which minting a cancellation is a legitimate limitation. The
    // trap is a *choice* (`withTimeout` instead of `withTimeoutOrNull` plus an explicit throw), not a
    // property of a transport, so no capability flag may excuse it.
    //
    // **Honest limit:** this proves the obligation on the paths a 2-peer harness can reach — a live
    // close, the idempotent second close, and a close whose remote has already gone (the one most
    // likely to be bounded by a timeout). It cannot reach a close racing a genuinely wedged transport.

    internal suspend fun runCloseDoesNotReportFailureAsCancellation(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            assertNoMintedCancellation("close() on a live seam") { host.close() }
            assertNoMintedCancellation("a second, idempotent close()") { host.close() }
            // The joiner's remote is already gone: bounding teardown on a peer that will never answer
            // is exactly where an implementation reaches for `withTimeout`.
            assertNoMintedCancellation("close() after the remote end has gone") { joiner.close() }
        }

    @Test
    public fun closeDoesNotReportFailureAsCancellation(): TestResult =
        runTest { runCloseDoesNotReportFailureAsCancellation(this) }

    /**
     * Run [op] and fail — rather than be cancelled — if it reports its failure as a cancellation.
     *
     * The discrimination is the whole point, and it is done by *state*, not by type: a
     * `CancellationException` caught here is this coroutine's own only if this coroutine is in fact
     * cancelled, which [kotlinx.coroutines.ensureActive] is the exact test for. If it is ours it
     * propagates (never swallow a structured-concurrency cancel); if it is not, [op] minted it, and
     * rethrowing would inflict on this test precisely the damage the obligation forbids — a silent
     * cancel with no assertion failure and no stack trace. So it is converted to a failure instead.
     */
    private suspend inline fun assertNoMintedCancellation(what: String, op: () -> Unit) {
        try {
            op()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            fail(
                "$what must not report failure as a cancellation (Seam.close, #1826): a caller cannot " +
                    "distinguish it from its own cancellation, so it CANCELS the caller instead of " +
                    "failing it — every best-effort teardown loop stops there. Convert it before it " +
                    "escapes (withTimeoutOrNull plus an explicit throw). Got: $e",
            )
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Flag-SELECTED obligation — reads a capability flag, but NEVER skips.
    //
    //  A third kind, distinct from both neighbours. Unlike a core obligation it
    //  *does* consult `capabilities()`, so it cannot live in the ungated block
    //  above (whose invariant — pinned by the hostile harness in
    //  [SeamConformanceUngatedCoreTest] — is that those bodies never read the
    //  flags at all). Unlike a capability-gated obligation it never early-returns:
    //  the flag chooses WHICH assertion applies, so no capability value can make
    //  it vacuous, and it is correspondingly absent from that test's `runAllCore`.
    // ─────────────────────────────────────────────────────────────────────────

    // ── (6b) live capability is honest about whether it is observed ─────────
    //
    // **Both ends are checked (#2601).** `Seam.capability`'s default is a roleless `Unknown` floor
    // that an implementation overrides only when it has a real OS path observer — so "does this
    // seam have an observer?" is a per-implementation fact, and a role-split fabric answers it
    // twice. A joiner fabricating a confident `Available` it cannot have is a lie told to the
    // device that has to decide whether to keep retrying; the host's honesty says nothing about it.
    //
    // **Where the joiner arm can fail.** Nothing in a fixture supplies `capability` — it is the
    // seam's own property, defaulted by the interface. This is among the least fixture-dependent
    // rows in the suite. The `reportsLiveCapability = true` branch is the weaker of the two here,
    // for the reason its own comment gives: the await IS the assertion, so a joiner whose observer
    // never fires hangs rather than reds, and only `NwLoopbackConformanceTest` reaches that branch
    // against a real observer at all.

    internal suspend fun runWovenSeamCapabilityIsHonest(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            if (capabilities().reportsLiveCapability) {
                // A fabric claiming a live observer must REACH a real verdict, so AWAIT one rather than
                // sample: a real OS path monitor (`NWPathMonitor`) reports asynchronously from a cold
                // "nothing observed yet", so the value at this instant may legitimately still be the
                // Unknown floor. What must not happen is that it stays there forever.
                //
                // **The await IS the assertion, and the timeout is how it fails.** There is deliberately no
                // trailing assert: `first { }` already guarantees its predicate, so any assert after it
                // would be unreachable. A fabric whose observer never fires hangs here until `runTest`'s
                // own 60 s wall-clock timeout fails the test.
                //
                // That bound is implicit ON PURPOSE — an explicit `withTimeout` here would be WRONG. The
                // suite body runs on `runTest`'s virtual clock, so a virtual-time timeout fast-forwards and
                // fires without any real time passing, spuriously failing exactly the fabric this branch
                // exists for (a real monitor delivering on an OS queue). Waiting unbounded is what lets real
                // time elapse; `stateIsWovenAfterConnect` awaits the same way for the same reason. Only
                // `NwLoopbackConformanceTest` reaches this against a real observer, so a stalled macOS
                // runner is the worst case: one test, 60 s, then a hard failure — not a silent pass.
                // Sequentially, not batched: `assertAll` takes plain non-suspend lambdas, and these are
                // suspending awaits. A fabric whose HOST observer never fires hangs before the joiner's
                // is reached — which costs nothing a batch would have bought, since the failure mode of
                // this branch is a hang rather than an assertion either way.
                host.capability.first { it.availability !is FabricAvailability.Unknown }
                joiner.capability.first { it.availability !is FabricAvailability.Unknown }
            } else {
                // No observer ⇒ the floor is the answer NOW; there is nothing to wait for, and a sample
                // is what catches a fabric fabricating a verdict it cannot have.
                val hostAvailability = host.capability.value.availability
                val joinerAvailability = joiner.capability.value.availability
                assertAll(
                    {
                        assertTrue(
                            hostAvailability is FabricAvailability.Unknown,
                            "the HOST of a fabric with no live path observer must report Unknown, not a " +
                                "fabricated verdict, got $hostAvailability",
                        )
                    },
                    {
                        assertTrue(
                            joinerAvailability is FabricAvailability.Unknown,
                            "the JOINER of a fabric with no live path observer must report Unknown either " +
                                "(#2601) — a role-split fabric ships a different Seam on each end, and a " +
                                "fabricated Available is a lie told to the device deciding whether to keep " +
                                "retrying. Got $joinerAvailability",
                        )
                    },
                )
            }
        }

    @Test
    public fun wovenSeamCapabilityIsHonest(): TestResult =
        runTest { runWovenSeamCapabilityIsHonest(this) }

    // ─────────────────────────────────────────────────────────────────────────
    //  Capability-gated obligations — each gates in-body on its OWN flag only.
    //
    //  A `false` flag makes the obligation early-return (a silent PASS — common
    //  kotlin-test has no skip API). The gap is NOT loud here; it is made loud by
    //  [everyFalseCapabilityDeclaresAGap] requiring a URL for every false flag,
    //  plus the rendered matrix. This replaces the old per-fabric `@Ignore`/empty
    //  override mechanism — the gating now lives in the suite body.
    // ─────────────────────────────────────────────────────────────────────────

    // ── (9b) state STAYS Torn after close, even under post-close churn ────────
    //
    // `closeDrivesStateTornNormal` proves the state is Torn the instant close() returns — a single
    // observation. It does NOT prove the terminal state *stays* Torn: a seam whose internal pump
    // writes the state flow (a composite's rollup, a tiered union's combine) can overwrite the
    // terminal Torn with a stale non-terminal value, wedging every `state.first { it is Torn }`
    // waiter forever (the lost-terminal-transition class this suite exists to keep dead). This test
    // closes the host, then drives whatever churn the fabric supports AFTER close — joiner still
    // active, frames in flight toward the torn host, then the joiner closing — and re-asserts the
    // state is unchanged.
    //
    // **Honest limit:** under this suite's single-threaded virtual-time harness this is a
    // deterministic ordering check, necessary but not sufficient — it cannot reproduce the genuine
    // multi-threaded race. The stress-grade coverage lives in the `-Pconcurrency.stress.tests`
    // real-threaded probes (`:kuilt-core`'s `*ConcurrencyTest`). This obligation's value is the
    // *contract*: it converts "the next seam ships the bug silently" into a red test. That matters
    // even now `SeamStateGate` is `public` (#1803) and an out-of-tree fabric *can* reach for it —
    // reachability is not adoption, and this obligation is what catches a fabric that did not.
    //
    // **Both ends are checked (#2601), and this row was held back on #2372 until now — see
    // `closeDrivesStateTornNormal`'s comment for the shared argument.** The joiner arm here needs the
    // joiner to reach `Torn` at all before "does it STAY Torn" means anything; `MuxBase.ChannelView`
    // never did, and since #2372 it does.
    //
    // **The joiner half is a second phase appended AFTER the host half, not woven into it.** The host
    // sequence — close, sample, churn, re-read — is left byte-identical, so a red on it stays
    // attributable to what it always meant rather than to this edit; #2601's own delivery slice
    // records a false red born of exactly that kind of in-place strengthening. The joiner phase then
    // pins its own terminal value as a **precondition** (a joiner that never latched `Torn` has
    // nothing to keep, and asserting "it stayed Torn" against a `Woven` seam would report the wrong
    // defect), drives the churn a torn joiner can be subjected to, and re-reads.
    //
    // **What the joiner's churn can and cannot be.** The host is already torn by this point, so its
    // `broadcast` is refused rather than delivered — `tolerateTornChurn` absorbs that, and the frames
    // are a *stimulus on the host's send path*, not a delivery the joiner observes. What actually
    // carries the weight is the **redundant close on each end**: a second `close()` is where an
    // idempotent-close path most easily re-runs its state write with a stale value, which is this
    // obligation's subject. Stated rather than left for a reader to discover, because a comment
    // promising "frames driven at the torn joiner" would overstate what a two-torn-seams pair can do.
    //
    // **Where the joiner arm can fail.** Nothing in a fixture holds a terminal value steady; a
    // clobber comes from the seam's own second writer (a view's rollup, a delegating decorator's
    // combine). The arm is strongest exactly where `closeDrivesStateTornNormal`'s is — a view whose
    // `state` is computed from something else — and weakest on a seam whose `SeamStateGate` makes the
    // terminal write structurally final, where it can only pass.

    internal suspend fun runStateStaysTornAfterClose(scope: TestScope) {
        if (!capabilities().staysTornAfterClose) return
        scope.connectedPair { host, joiner ->
            host.close()
            val torn = host.state.value
            assertIs<SeamState.Torn>(torn, "state must be Torn immediately after close()")

            // Post-close churn: the conditions under which a multi-writer seam could clobber Torn.
            repeat(5) { i -> tolerateTornChurn { joiner.broadcast(byteArrayOf(i.toByte())) } }
            tolerateTornChurn { joiner.close() }

            val after = host.state.value
            assertIs<SeamState.Torn>(after, "state must STAY Torn after post-close churn")
            assertEquals(torn.reason, after.reason, "the terminal Torn reason must not change under churn")

            // ── the joiner half (#2601) ──
            val joinerTorn = joiner.state.value
            assertIs<SeamState.Torn>(
                joinerTorn,
                "precondition: the JOINER's close() must latch Torn before 'does it STAY Torn' means " +
                    "anything — that is `closeDrivesStateTornNormal`'s obligation, and a joiner still " +
                    "reporting $joinerTorn here fails this row for its reason rather than for this one",
            )

            repeat(5) { i -> tolerateTornChurn { host.broadcast(byteArrayOf(i.toByte())) } }
            tolerateTornChurn { host.close() }
            tolerateTornChurn { joiner.close() }

            // Sequential, mirroring the host half above rather than batching: a joiner that is no
            // longer Torn has no reason to compare, so the second assertion would only report the
            // first one's defect a second time in a less legible form.
            val joinerAfter = joiner.state.value
            assertIs<SeamState.Torn>(
                joinerAfter,
                "the JOINER's state must STAY Torn after post-close churn too (#2601) — a role-split " +
                    "fabric ships a different Seam on each end, and a joiner that overwrites its own " +
                    "terminal Torn wedges every waiter on the joining device. Got $joinerAfter",
            )
            assertEquals(
                joinerTorn.reason,
                joinerAfter.reason,
                "the JOINER's terminal Torn reason must not change under churn either (#2601)",
            )
        }
    }

    @Test
    public fun stateStaysTornAfterClose(): TestResult =
        runTest { runStateStaysTornAfterClose(this) }

    /**
     * Run best-effort post-close [op], swallowing the closed-seam / dropped-peer signals a torn
     * fabric legitimately raises (a role-split fabric may already have torn the joiner when the host
     * closed). Cancellation is always rethrown — never swallow a structured-concurrency cancel.
     */
    private suspend inline fun tolerateTornChurn(op: () -> Unit) {
        try {
            op()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // closed seam / absent peer / torn transport — expected under post-close churn.
        }
    }

    // ── (11) directed send DELIVERS to the named peer ────────────────────────
    //
    // The positive counterpart to `sendToAbsentPeerThrowsPeerNotConnected`: a `sendTo` addressed to
    // a peer that IS in the session delivers exactly that payload to that peer, attributed to the
    // sender. Gated on `supportsSendTo` because a fabric without directed addressing cannot honour it.
    //
    // The gate lives **inside** the body helper, never in the `@Test` wrapper — [SeamConformanceUngatedCoreTest]
    // drives the `run*` helpers rather than the wrappers, so a gate in a wrapper would be invisible to
    // it, and a rig driving the body would silently run an obligation the harness had opted out of.
    //
    // **Both directions are checked (#2601).** Directed addressing is where the two ends of a
    // role-split fabric differ most: a hub resolves a `PeerId` to one of many links, a leaf has
    // exactly one place to put a frame and can "resolve" any address to it. A joiner that quietly
    // treats every `sendTo` as a broadcast, or drops it, is conformant to a host-only assertion.
    //
    // **Where the joiner arm can fail.** The frame has to traverse the joiner's own outbound path;
    // no fixture supplies a delivery. The arm is weak on a shared in-process harness for the reason
    // (2) gives, and weakest of all on a 2-peer link, where "addressed to the host" and "sent to my
    // only counterparty" are the same instruction — which is exactly the fabric shape the row cannot
    // distinguish and should not pretend to.
    //
    // **The reverse arm's precondition is asserted EAGERLY, and that ordering is the point.** A
    // conforming fabric refuses a send addressed to a peer its roster does not name
    // ([PeerNotConnected], the obligation `sendToAbsentPeerThrowsPeerNotConnected` owns), so a joiner
    // that never learned the host's id would fail this row with a *roster* defect wearing a delivery
    // defect's clothes. Checking it before the send keeps the two diagnoses apart, at the price of
    // aborting before the batch below — deliberate: there is nothing to batch a throw with.
    //
    // The **host** arms deliberately gain no matching precondition. Leaving them byte-identical to
    // the host-only form is what makes a red here attributable to the new direction; #2601's
    // lifecycle slice found a false red born of exactly that kind of edit to an existing arm.
    //
    // **Same honest limit as (2):** the awaits are unbounded, so a joiner whose directed send never
    // arrives wedges rather than reds.

    internal suspend fun runSendToDeliversToNamedPeer(scope: TestScope) {
        if (!capabilities().supportsSendTo) return
        scope.connectedPair { host, joiner ->
            val receivedByJoiner = async { joiner.incoming.take(1).toList() }

            val toJoiner = byteArrayOf(5, 6, 7)
            host.sendTo(joiner.selfId, toJoiner)
            val joinerFrames = receivedByJoiner.await()

            assertTrue(
                host.selfId in joiner.peers.value,
                "precondition: the JOINER must NAME the host in its own roster before a directed send " +
                    "to it can mean anything — an unnamed addressee is refused with PeerNotConnected, " +
                    "which would red this row for a roster reason rather than a delivery one (#2601). " +
                    "Got ${joiner.peers.value.map { it.value }}, host selfId ${host.selfId.value}",
            )

            val receivedByHost = async { host.incoming.drop(joinHandshakeFramesAtHost()).take(1).toList() }

            val toHost = byteArrayOf(8, 9, 10)
            joiner.sendTo(host.selfId, toHost)
            val hostFrames = receivedByHost.await()

            assertAll(
                { assertEquals(1, joinerFrames.size, "directed send must deliver exactly one frame") },
                {
                    assertTrue(
                        joinerFrames.firstOrNull()?.toByteArray()?.contentEquals(toJoiner) == true,
                        "directed payload must match",
                    )
                },
                {
                    assertEquals(
                        host.selfId,
                        joinerFrames.firstOrNull()?.sender,
                        "sender must be the directed-send originator",
                    )
                },
                {
                    assertEquals(
                        1,
                        hostFrames.size,
                        "the JOINER's directed send must deliver exactly one frame to the host; got " +
                            "${hostFrames.size}",
                    )
                },
                {
                    assertTrue(
                        hostFrames.firstOrNull()?.toByteArray()?.contentEquals(toHost) == true,
                        "the JOINER's directed payload must match — a role-split fabric ships a " +
                            "different Seam on each end, so the host's addressing proves nothing about " +
                            "this one (#2601). Got ${hostFrames.firstOrNull()?.toByteArray()?.toList()}",
                    )
                },
                {
                    assertEquals(
                        joiner.selfId,
                        hostFrames.firstOrNull()?.sender,
                        "the host must attribute the JOINER's directed send to the joiner",
                    )
                },
            )
        }
    }

    @Test
    public fun sendToDeliversToNamedPeer(): TestResult =
        runTest { runSendToDeliversToNamedPeer(this) }

    // ── (12) incoming completes when the seam reaches Torn ───────────────────
    //
    // Contract from Seam.incoming KDoc: the flow terminates once the seam is Torn,
    // whether via local close() or remote disconnect. Consumers (e.g. Quilter)
    // rely on this to self-close via onCompletion without requiring an explicit caller.
    //
    // Gated on `terminatesIncomingOnClose` for a future fabric that can't honour it; WebRTC was
    // the historical non-conformer (#335), since fixed — every fabric in-tree passes this today.
    //
    // **Both ends are checked (#2601).** `incoming`'s termination contract is stated on the
    // *interface*, not on a role, and the consumer that leaks when it is broken is the one holding
    // the joining end: a `Quilter` self-closes via `onCompletion`, so a joiner whose flow never
    // terminates leaks its replication scope on the joining device while the host tears down
    // cleanly. That is the third of the three shipped `:kuilt-nearby` symptoms in #2591, and it is
    // structurally invisible from the host.
    //
    // **Where the joiner arm can fail.** No harness supplies flow termination; each seam's own
    // close path completes (or fails to complete) its own spool. The arm is weakest on a fabric
    // whose ends share one spool object — but no in-tree harness does, because `incoming` is
    // single-collection per seam by contract (ADR-034).
    //
    // **Unbounded, and `runTest`'s wall-clock ceiling is the backstop (#3519).** Each end's wait used
    // to sit inside `withTimeoutOrNull(5.seconds)` so a breach could name the end that hung (#2601).
    // That bound was VIRTUAL: once the collector parks and nothing else is queued, the scheduler jumps
    // the clock to it. A fabric whose reader completes `incoming` on its own thread after `close()`
    // returns therefore read `null` in a few ms of real time while it was working fine — the shape
    // #3483 fixed in `incomingCompletesOnInjectedMidSessionDeath`, and the reason the other waits in
    // this suite that a real-IO harness answers on the wall clock are unbounded too (see that
    // obligation, `flushDeclarationIsHonest` and `wovenSeamCapabilityIsHonest`).
    // `IncomingCompletesWallClockRigTest` forces the losing side on each end, and reds if a bound
    // returns first.
    //
    // **What that costs.** A flow that never terminates now reds through the 30 s backstop as a bare
    // `UncompletedCoroutinesError`, and that red NAMES NO END: `runTest` dumps the parked coroutines
    // only when debug probes are installed, which this module does for its stress probes alone. And
    // a fabric that completes `incoming` only when a virtual timer more than 5 s out fires — a slow
    // close-handshake timeout, say — used to red here, because the window expired first; now the
    // scheduler advances to that timer, the flow completes, and the obligation passes. Both are
    // given up, as #3516 gave them up for the mid-session-death obligation. There is no wall-clock
    // bound to keep the name on: this body runs inside `runTest`, and a real-time wait here would
    // mean a production dispatcher in a conformance body, which every in-memory harness would pay
    // for without becoming any stricter.

    internal suspend fun runIncomingCompletesWhenSeamCloses(scope: TestScope) {
        if (!capabilities().terminatesIncomingOnClose) return
        scope.connectedPair { host, joiner ->
            // **Each collector is PARKED on `incoming` before its end's `close()`.** That is the
            // consumer's shape — a `Quilter` is already collecting when the seam closes — and it
            // needs `UNDISPATCHED`: a plain `async` under `runTest` is only queued, and a `close()`
            // that never suspends (the in-memory reference's) would tear the seam before the
            // collector ran, leaving the obligation to test a late collector on a drained spool.
            //
            // **The two ends run SEQUENTIALLY (#2601)**, host first, which leaves the host arm's
            // preconditions byte-identical to the host-only form. If the host's close already
            // completed the joiner's flow remotely — conforming, and what a role-split fabric does —
            // the joiner's collector meets an already-closed spool and returns at once, a pass.
            //
            // The awaits ARE the completion assertions: each returns only once its end's `incoming`
            // has completed.
            val hostCollecting = async(start = CoroutineStart.UNDISPATCHED) { host.incoming.toList() }
            host.close()
            hostCollecting.await()

            val joinerCollecting = async(start = CoroutineStart.UNDISPATCHED) { joiner.incoming.toList() }
            joiner.close()
            joinerCollecting.await()

            // There is deliberately NO `assertIs<Torn>(joiner.state.value)` arm here: it would
            // duplicate the claim `closeDrivesStateTornNormal` owns, and reporting one defect as reds
            // on two rows is exactly the diagnosability #2601 asks a per-row split to preserve.
            assertIs<SeamState.Torn>(host.state.value, "host state must be Torn after close()")
        }
    }

    @Test
    public fun incomingCompletesWhenSeamCloses(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runIncomingCompletesWhenSeamCloses(this) }

    // ── (13) send on a Torn seam throws IllegalStateException ────────────────
    //
    // Contract from Seam KDoc: once the seam is Torn, `broadcast`/`sendTo` reject the frame with
    // an `IllegalStateException` rather than silently dropping it — a torn transport cannot deliver,
    // and swallowing the send hides the failure from the caller. Every core fabric enforces this
    // with `check(state !is Torn)` (LinkSeam, MeshSeam, CompositeSeam, TieredSeam, InMemoryLoom,
    // RoomHubSeam). This assertion exists so no fabric can silently regress to a warn-drop.
    //
    // Gated on `throwsOnSendToTorn` for a future fabric that can't honour it; the Multipeer JVM
    // bridge and the Gossip overlay's `broadcast` were the historical non-conformers (#1390),
    // since fixed — every fabric in-tree passes this today.
    //
    // That last clause used to be worth exactly as much as the harness coverage behind it, and it
    // was wrong for months (#2444): #1390 fixed the Multipeer *JVM* bridge, and `MultipeerConformanceTest`
    // is a `jvmTest`, so the Apple `MCSessionLink` that actually ships to iPhones was never reached
    // by any harness and never got the guard. It read "every fabric passes" while meaning "every
    // fabric a harness can see passes". Binding the Apple link (#2441) is what made the claim
    // testable, and #2444 is what made it true again — the #1871 shape.
    //
    // The addressed half also asserts the throwable's IDENTITY, not just its supertype (#2448).
    // `PeerNotConnected` IS an `IllegalStateException`, so until this the property passed on a seam
    // that blamed the *addressee* for its own death — a statement about the peer, which a caller may
    // reasonably answer by re-resolving the roster and retrying, sending it chasing a peer that was
    // never the problem while the dead seam goes unreplaced. That is not cosmetic: the misleading
    // line is the most legible thing in the log at exactly the moment someone is reading an outage.
    //
    // Blast radius, measured before landing (the #1859 order) across all 19 in-tree harnesses on
    // jvm / macosArm64 / iosSimulatorArm64 / wasmJs-browser: ZERO reds. So the strengthening costs
    // nothing and needs no new capability flag — a flag would want a fabric able to honestly declare
    // `false`, and none can; an unreachable `false` arm is the deleted-`ordersDelivery` shape (#2304).
    //
    // WHERE THE NEW CLAUSE ACTUALLY BITES, measured by deleting each impl's `sendTo` Torn check and
    // reading which assertion reds. It is NOT everywhere, and the earlier claim that it was — "every
    // fabric places its Torn check ahead of the roster lookup" — was false at six harnesses:
    //
    //  - Reds on THIS clause (the guard is what separates tear from blame): `LinkSeam` (Handshaking,
    //    Identified, Tcp, WebSocket, MDNS), `MeshSeam`, `RoomHubSeam`, `CompositeSeam`, `TieredSeam`,
    //    `NwSeam` (all three harnesses), `MCSessionLink`. Thirteen.
    //  - Reds on the PRE-EXISTING `IllegalStateException` arm instead (spelled `assertFailsWith` when
    //    this was measured), because deleting the guard lets the send
    //    COMPLETE: `InMemoryLoom`, `ControllableSeam`, `GossipSeam` (pure delegation to an InMemoryLoom
    //    base — it has no Torn check of its own), `NearbySeam`, `BridgePeerLink`, `WebRTCPeerLink`. Six.
    //
    // The discriminator is whether the roster `sendTo` consults COLLAPSES on a local tear. Where it
    // does not — `InMemoryLoom`/`ControllableSeam` read a SHARED registry that `close()` removes only
    // *self* from; `WebRTCPeerLink` recomputes from a completed deferred and never reads the `_peers`
    // that `tear()` collapses — the addressee is still named, so nothing refuses. Those six are held
    // by the older obligation, not this one, and #2456 tracks making them read their own `peers`.
    //
    // Note what the reference implementation is doing in that second list: `InMemoryLoom` structurally
    // CANNOT reach the failure this clause names, so a property written only against it would look
    // discriminating and test nothing. That is the #2240/#2247 shape — a TCK stops testing any failure
    // its reference cannot reach — arriving once more, and it is why the split above is measured per
    // implementation rather than argued from one exception message. (Message is exactly what misled the
    // first pass: `LinkSeam`, `InMemoryLoom` and `ControllableSeam` all render "Seam for … is closed",
    // so three unrelated impls folded into one row and four of them were miscounted as proven.)
    //
    // The rig also covers the REAL transport and not just the fakes: `NwLoopbackConformanceTest`
    // (`RealNwApi`, real Network.framework + TLS-PSK) and `NwBridgeLoopbackConformanceTest` (via
    // `libkuilt.dylib`) both red on this clause, so those greens are satisfied rather than merely
    // unfalsifiable — on a Torn seam the state check and the registry lookup both precede `api.send`,
    // which is never reached.
    //
    // This used to add "which matters here specifically because `RealNwApi.send` is documented
    // fire-and-forget and CANNOT throw". #2455 made that false the day after it was written — an unknown
    // or closed `connectionId` now throws `NwSendFailedException` — so it is corrected here rather than
    // left as a claim a reader would trust. It was never load-bearing: what makes the red meaningful is
    // that `api.send` is unreachable on a Torn seam, and both guards ahead of it are unchanged. Whether
    // the transport underneath could have thrown does not enter the argument.
    //
    // What it still does NOT cover: a fabric that RE-FORMS rather than tears. `NwSeam` answers a
    // peer eviction with `Woven → Weaving` (#1513, deliberate), so a locally-dead link reports
    // `PeerNotConnected` from a non-`Torn` seam and never reaches this property at all — #2454, and
    // out of reach of any assertion keyed on `Torn`.

    // **Both ends are checked (#2601).** The clause the previous paragraphs are all about — report the
    // TEAR, not the addressee — is a statement about the ORDER of two guards inside one `sendTo`, and
    // a role-split fabric writes that method twice. The measured split above is itself the argument:
    // thirteen implementations red on the identity clause and six on the older one, and `LinkSeam` (the
    // JOINER on websocket, mdns, tcp and handshaking) is in a different list from `MeshSeam` (their
    // HOST). Asserting on the host alone picked one of those two lists per harness, arbitrarily.
    //
    // **The joiner half is a second phase appended AFTER the host half, whose sequence is left
    // byte-identical** — the shape `stateStaysTornAfterClose` adopted, for the reason #2601's delivery
    // slice recorded: in-place strengthening of an existing arm is what produced a false red there.
    // The host's two sends still happen, in the same order, before anything new runs.
    //
    // **Its precondition is asserted, not assumed.** By the time the joiner closes, a role-split
    // fabric has usually already torn it from the host's close — which is fine, the obligation is
    // "a Torn seam refuses", not "a locally-closed seam refuses" — but a joiner that reached this
    // point still live would satisfy nothing, so `Torn` is pinned first and reds as its own arm.
    //
    // **Where the joiner arm can fail.** Nothing in a fixture supplies a refusal; it is the joiner's
    // own `check(state !is Torn)`, and the identity clause additionally requires that check to sit
    // *ahead of* its roster lookup. The joiner's roster has by then collapsed to `{ selfId }` on
    // every fabric honouring `peersCollapseToSelfIdWhenTorn`, so a joiner that consults the roster
    // first has a live counterexample to hand: it blames the host for its own death. That is the same
    // stimulus the host arm applies, applied to the other implementation.

    internal suspend fun runSendOnTornSeamThrows(scope: TestScope) {
        if (!capabilities().throwsOnSendToTorn) return
        scope.connectedPair { host, joiner ->
            host.close()
            assertIs<SeamState.Torn>(host.state.value, "host must be Torn after close()")

            // Captured rather than wrapped in `assertFailsWith`, for the reason
            // `runSendToSelfIsRefused` gives: [assertAll] takes plain (non-suspend) lambdas, so the
            // sends happen out here — and a seam that *completes* the send then reads as `null`
            // ("completed successfully") rather than as an opaque wrong-type mismatch. Sequential
            // asserts also cost a reader two thirds of the diagnosis: a fabric failing the broadcast
            // obligation never reached the addressed ones.
            val loopback = failureOf { host.broadcast(byteArrayOf(1)) }
            val addressed = failureOf { host.sendTo(joiner.selfId, byteArrayOf(2)) }

            // ── the joiner half (#2601) ──
            joiner.close()
            val joinerState = joiner.state.value
            val joinerLoopback = failureOf { joiner.broadcast(byteArrayOf(3)) }
            val joinerAddressed = failureOf { joiner.sendTo(host.selfId, byteArrayOf(4)) }

            assertAll(
                {
                    assertIs<IllegalStateException>(
                        loopback,
                        "broadcast on a Torn seam must throw — a torn transport cannot deliver, and " +
                            "swallowing the send hides the failure. Got: " +
                            "${loopback ?: "no exception — the send completed"}",
                    )
                },
                {
                    assertIs<IllegalStateException>(
                        addressed,
                        "sendTo on a Torn seam must throw. Got: " +
                            "${addressed ?: "no exception — the send completed"}",
                    )
                },
                {
                    assertFalse(
                        addressed is PeerNotConnected,
                        "sendTo on a Torn seam must report the TEAR, not blame the addressee — " +
                            "PeerNotConnected is a claim about the PEER, and a caller that believes " +
                            "it re-resolves the roster and retries against a corpse. Move the Torn " +
                            "check ahead of the roster lookup",
                    )
                },
                {
                    assertIs<SeamState.Torn>(
                        joinerState,
                        "precondition: the JOINER's close() must latch Torn before 'a Torn seam " +
                            "refuses' means anything here — that is `closeDrivesStateTornNormal`'s " +
                            "obligation, and a joiner still reporting $joinerState fails this row " +
                            "for its reason rather than for this one",
                    )
                },
                {
                    assertIs<IllegalStateException>(
                        joinerLoopback,
                        "broadcast on a Torn JOINER must throw too (#2601) — a role-split fabric " +
                            "ships a different Seam on each end, and a joiner that warn-drops leaves " +
                            "the joining device believing every send after the tear was delivered. " +
                            "Got: ${joinerLoopback ?: "no exception — the send completed"}",
                    )
                },
                {
                    assertIs<IllegalStateException>(
                        joinerAddressed,
                        "sendTo on a Torn JOINER must throw too (#2601). Got: " +
                            "${joinerAddressed ?: "no exception — the send completed"}",
                    )
                },
                {
                    assertFalse(
                        joinerAddressed is PeerNotConnected,
                        "the JOINER's sendTo on a Torn seam must report the TEAR, not blame the host " +
                            "(#2601) — the joiner's roster has collapsed to { selfId } by now, so a " +
                            "joiner that consults it before its own Torn check answers a dead seam " +
                            "with a claim about a healthy peer. Move the Torn check ahead of the " +
                            "roster lookup on THIS end too",
                    )
                },
            )
        }
    }

    @Test
    public fun sendOnTornSeamThrows(): TestResult =
        runTest {
            runSendOnTornSeamThrows(this)
        }

    // ── (13d-flush) a barrier over what was already accepted (#2830) ─────────
    //
    // Every wait below is `Duration.INFINITE` unless the property is about the timeout. A bounded wait
    // on `runTest`'s clock would fast-forward the moment the test parks, so a real-socket harness would
    // read TimedOut in no real time. A wedge trips the wall-clock backstop instead, and that still reds.

    /**
     * Each [FlushFixture] arm agrees with what the seam answers, on both ends of the pair.
     *
     * The guard against the failure this contract exists to prevent: a seam claiming `Drained` for a
     * queue it never looked at, which then reds here unless its harness takes an arm that tests it.
     */
    @Test
    public fun flushDeclarationIsHonest(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runFlushDeclarationIsHonest(this) }

    internal suspend fun runFlushDeclarationIsHonest(scope: TestScope) {
        scope.connectedPair { host, joiner ->
            val outcomes = listOf(host.flush(Duration.INFINITE), joiner.flush(Duration.INFINITE))
            when (val fixture = flushFixture()) {
                is FlushFixture.Unsupported -> {
                    assertTrue(fixture.trackingUrl.isNotBlank(), "a tracked gap names where it is tracked")
                    assertEquals(
                        listOf<FlushOutcome>(FlushOutcome.Unsupported, FlushOutcome.Unsupported),
                        outcomes,
                        "this harness declares FlushFixture.Unsupported, so the seam must answer that. " +
                            "A seam that now confirms a drain needs a harness arm that tests it",
                    )
                }
                is FlushFixture.HostUnsupported -> {
                    assertTrue(fixture.trackingUrl.isNotBlank(), "a tracked gap names where it is tracked")
                    assertEquals(
                        listOf<FlushOutcome>(FlushOutcome.Unsupported, FlushOutcome.Drained),
                        outcomes,
                        "this harness declares FlushFixture.HostUnsupported: the host cannot tell, and its " +
                            "joiner, a different seam, confirms a drain",
                    )
                }
                is FlushFixture.JoinerUnsupported -> {
                    assertTrue(fixture.reason.isNotBlank(), "JoinerUnsupported says why, for the next reader")
                    assertEquals(
                        listOf<FlushOutcome>(FlushOutcome.Drained, FlushOutcome.Unsupported),
                        outcomes,
                        "this harness declares FlushFixture.JoinerUnsupported: the host confirms a drain, and " +
                            "its joiner, a different seam, cannot tell",
                    )
                }
                is FlushFixture.CannotHold -> {
                    assertTrue(fixture.reason.isNotBlank(), "CannotHold says why, for the next reader")
                    assertEquals(
                        listOf<FlushOutcome>(FlushOutcome.Drained, FlushOutcome.Drained),
                        outcomes,
                        "this harness declares that the fabric confirms a drain, so the seam must answer that",
                    )
                }
                is FlushFixture.Holdable ->
                    assertEquals(
                        listOf<FlushOutcome>(FlushOutcome.Drained, FlushOutcome.Drained),
                        outcomes,
                        "this harness declares that the fabric confirms a drain, so the seam must answer that",
                    )
            }
        }
    }

    /**
     * Send, flush, close, and the peer has every frame, in order. The whole point of `flush`, and the
     * one property a real socket can run.
     *
     * The burst outruns the outbox a `LinkSeam` keeps, so a tail is still queued when the last send
     * returns. That tail is what a close without a wait loses.
     *
     * **This is the favourable case: a peer that keeps reading and sends nothing back.** It says the
     * close cost the sender nothing. [hostBurstToASlowConsumerStillSendingIsAnInOrderPrefix] is the case
     * this cannot promise.
     */
    @Test
    public fun hostBurstSurvivesFlushThenClose(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            connectedPair { host, joiner ->
                if (flushFixture().hostConfirmsADrain) assertBurstSurvivesFlushThenClose(host, joiner)
            }
        }

    /** [hostBurstSurvivesFlushThenClose] from the other end, which is different code on a role-split fabric. */
    @Test
    public fun joinerBurstSurvivesFlushThenClose(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            connectedPair { host, joiner ->
                if (flushFixture().joinerConfirmsADrain) assertBurstSurvivesFlushThenClose(joiner, host)
            }
        }

    /**
     * The limit of what `Drained` promises: a slow consumer that is still sending can lose the tail of
     * a burst its peer flushed before closing.
     *
     * Its send fails on the link the close ended, that tears its seam, and a torn seam stops reading what
     * it had not got to yet. So this does **not** assert that every frame arrives. It asserts what
     * survives: what does arrive is the start of what was sent, in order, and the flush still said
     * `Drained`, because the flush was right about this end.
     *
     * **What this arm cannot show is the loss itself.** Everything here runs on `runTest`'s clock, so the
     * consumer's pace is real only on a virtual-time harness, and on a real socket it is not slow at all.
     * Over real sockets `WebSocketFlushPeerTrafficLimitTest` and `TcpFlushPeerTrafficLimitTest` report it
     * without requiring it. `LinkSeamFlushTest.aSendThatFailsThrowsAwayWhatTheSeamHadNotDelivered` pins it
     * on one clock, and reds when #3111 fixes the receiver, so that the promise gets widened.
     */
    @Test
    public fun hostBurstToASlowConsumerStillSendingIsAnInOrderPrefix(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            connectedPair { host, joiner ->
                if (flushFixture().hostConfirmsADrain) assertBurstUnderPeerTrafficIsAnInOrderPrefix(host, joiner)
            }
        }

    /** [hostBurstToASlowConsumerStillSendingIsAnInOrderPrefix] from the other end. */
    @Test
    public fun joinerBurstToASlowConsumerStillSendingIsAnInOrderPrefix(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            connectedPair { host, joiner ->
                if (flushFixture().joinerConfirmsADrain) assertBurstUnderPeerTrafficIsAnInOrderPrefix(joiner, host)
            }
        }

    private suspend fun CoroutineScope.assertBurstUnderPeerTrafficIsAnInOrderPrefix(sender: Seam, receiver: Seam) {
        var peerFramesSent = 0
        // The sender reads what the peer sends, so a bounded link cannot wedge this into a false red.
        val senderReads = launch { sender.incoming.collect {} }
        val received = async {
            val frames = mutableListOf<String>()
            receiver.incoming.take(FLUSH_BURST).collect { frame ->
                frames += frame.decodeToString()
                if (frames.size % FLUSH_PEER_TRAFFIC_EVERY == 0) {
                    try {
                        receiver.broadcast(FLUSH_PEER_TRAFFIC)
                        peerFramesSent++
                    } catch (_: IllegalStateException) {
                        // A cancellation is an IllegalStateException too, and only this job's own may pass.
                        currentCoroutineContext().ensureActive()
                        // Otherwise this seam tore, which is the case under test: read what is left.
                    }
                    delay(FLUSH_SETTLE)
                }
            }
            frames.toList()
        }
        sender.peers.first { receiver.selfId in it }
        val sent = List(FLUSH_BURST) { "frame-$it" }
        sent.forEach { sender.sendTo(receiver.selfId, it.encodeToByteArray()) }
        assertEquals(FlushOutcome.Drained, sender.flush(Duration.INFINITE), "a healthy link drains")
        sender.close()
        val arrived = received.await()
        senderReads.cancelAndJoin()
        assertAll(
            { assertTrue(peerFramesSent > 0, "rig: the peer never sent, so this was the favourable case") },
            { assertEquals(sent.take(arrived.size), arrived, "what arrives is the start of what was sent, in order") },
        )
    }

    private suspend fun CoroutineScope.assertBurstSurvivesFlushThenClose(sender: Seam, receiver: Seam) {
        // `take` ends early if the link ends early, so a lost tail is a short list, not a wedge.
        val received = async { receiver.incoming.take(FLUSH_BURST).toList().map { it.decodeToString() } }
        sender.peers.first { receiver.selfId in it }
        val sent = List(FLUSH_BURST) { "frame-$it" }
        sent.forEach { sender.sendTo(receiver.selfId, it.encodeToByteArray()) }
        assertEquals(FlushOutcome.Drained, sender.flush(Duration.INFINITE), "a healthy link drains")
        sender.close()
        assertEquals(
            sent,
            received.await(),
            "with a peer keeping up and sending nothing back, the close after a flush costs no frame",
        )
    }

    /** A torn seam cannot confirm anything, and does not pretend to. */
    @Test
    public fun flushOnATornSeamReportsFailed(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            connectedPair { host, _ ->
                if (!flushFixture().hostConfirmsADrain) return@connectedPair
                host.close()
                assertIs<FlushOutcome.Failed>(host.flush(Duration.INFINITE), "a torn seam reports Failed")
            }
        }

    /** The property the in-memory reference cannot fail: a flush does not return past a held send. */
    @Test
    public fun flushWaitsForAHeldSend(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runFlushWaitsForAHeldSend(this) }

    internal suspend fun runFlushWaitsForAHeldSend(scope: TestScope) {
        scope.forEachHeldEnd { sender, receiver, hold ->
            val received = async { receiver.incoming.first().decodeToString() }
            hold.hold()
            sender.sendTo(receiver.selfId, "held".encodeToByteArray())
            val flush = async { sender.flush(Duration.INFINITE) }
            delay(FLUSH_SETTLE)
            assertAll(
                { assertEquals(1, hold.parkedSends, FLUSH_RIG_DID_NOT_FIRE) },
                { assertFalse(flush.isCompleted, "flush returned while the frame was still held") },
            )
            hold.releaseAll()
            assertEquals(FlushOutcome.Drained, flush.await())
            assertEquals("held", received.await())
        }
    }

    /** The timeout path cannot report `Drained`, and costs the frame nothing. */
    @Test
    public fun aHeldSendTimesOutAndIsNotDropped(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            forEachHeldEnd { sender, receiver, hold ->
                val received = async { receiver.incoming.first().decodeToString() }
                hold.hold()
                sender.sendTo(receiver.selfId, "held".encodeToByteArray())
                assertEquals(FlushOutcome.TimedOut, sender.flush(FLUSH_SETTLE))
                assertAll(
                    { assertEquals(1, hold.parkedSends, FLUSH_RIG_DID_NOT_FIRE) },
                    { assertIsNot<SeamState.Torn>(sender.state.value, "a timed-out flush leaves the seam up") },
                )
                hold.releaseAll()
                assertEquals("held", received.await(), "a timed-out flush drops nothing")
                assertEquals(FlushOutcome.Drained, sender.flush(Duration.INFINITE), "the next flush starts afresh")
            }
        }

    /**
     * A barrier, not a wait for quiet. A flush returns once the sends before it have gone, with a later
     * send still stuck, so a busy sender cannot starve it. A flush waiting for an empty queue reds here.
     */
    @Test
    public fun flushCoversEarlierSendsAndNotLaterOnes(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            forEachHeldEnd { sender, receiver, hold ->
                val received = async { receiver.incoming.take(2).toList().map { it.decodeToString() } }
                hold.hold()
                sender.sendTo(receiver.selfId, "before".encodeToByteArray())
                val flush = async { sender.flush(FLUSH_SETTLE * 10) }
                delay(FLUSH_SETTLE)
                sender.sendTo(receiver.selfId, "after".encodeToByteArray())
                delay(FLUSH_SETTLE)
                assertAll(
                    { assertEquals(1, hold.parkedSends, FLUSH_RIG_DID_NOT_FIRE) },
                    { assertFalse(flush.isCompleted, "the earlier send is still held") },
                )
                hold.releaseOne()
                assertEquals(FlushOutcome.Drained, flush.await(), "only the send before the flush had to go")
                assertEquals(1, hold.parkedSends, "the later send is still held, so this proves the barrier")
                hold.releaseAll()
                assertEquals(listOf("before", "after"), received.await(), "the barrier drops and reorders nothing")
            }
        }

    /** Flush, then close: the close follows the send's completion, so the frame survives it. */
    @Test
    public fun aCloseAfterAFlushFollowsCompletion(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            forEachHeldEnd { sender, receiver, hold ->
                val received = async { receiver.incoming.take(1).toList().map { it.decodeToString() } }
                hold.hold()
                sender.sendTo(receiver.selfId, "last".encodeToByteArray())
                val closer = launch {
                    assertEquals(FlushOutcome.Drained, sender.flush(Duration.INFINITE))
                    sender.close()
                }
                delay(FLUSH_SETTLE)
                assertAll(
                    { assertEquals(1, hold.parkedSends, FLUSH_RIG_DID_NOT_FIRE) },
                    { assertIsNot<SeamState.Torn>(sender.state.value, "the close ran before the send finished") },
                )
                hold.releaseAll()
                closer.join()
                assertEquals(listOf("last"), received.await())
            }
        }

    /**
     * A close from elsewhere ends a pending flush, even an unbounded one, and that flush cannot claim
     * success: the frame it was waiting for is gone.
     */
    @Test
    public fun aCloseEndsAPendingFlushWithFailed(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            forEachHeldEnd { sender, receiver, hold ->
                hold.hold()
                sender.sendTo(receiver.selfId, "lost".encodeToByteArray())
                val flush = async { sender.flush(Duration.INFINITE) }
                delay(FLUSH_SETTLE)
                assertEquals(1, hold.parkedSends, FLUSH_RIG_DID_NOT_FIRE)
                sender.close()
                assertIs<FlushOutcome.Failed>(flush.await(), "the frame was lost, so the flush cannot say Drained")
            }
        }

    /**
     * A close gets no wait of its own: it returns with the frame still held, and that is how a caller
     * gets out from under a stalled writer. Reds if a drain is ever added to `close`.
     */
    @Test
    public fun aCloseDoesNotWaitForAHeldSend(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            forEachHeldEnd { sender, receiver, hold ->
                hold.hold()
                sender.sendTo(receiver.selfId, "lost".encodeToByteArray())
                delay(FLUSH_SETTLE)
                assertEquals(1, hold.parkedSends, FLUSH_RIG_DID_NOT_FIRE)
                // Nothing releases the hold, so a close that drained would wedge to the backstop here.
                sender.close()
                assertIs<SeamState.Torn>(sender.state.value)
            }
        }

    /** The caller's own cancellation is a cancellation, and takes nothing with it. */
    @Test
    public fun cancellingAFlushLeavesTheSeamAndItsFramesAlone(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) {
            forEachHeldEnd { sender, receiver, hold ->
                val received = async { receiver.incoming.first().decodeToString() }
                hold.hold()
                sender.sendTo(receiver.selfId, "held".encodeToByteArray())
                val flush = launch { sender.flush(Duration.INFINITE) }
                delay(FLUSH_SETTLE)
                assertEquals(1, hold.parkedSends, FLUSH_RIG_DID_NOT_FIRE)
                flush.cancelAndJoin()
                assertAll(
                    { assertTrue(flush.isCancelled, "a cancelled flush is cancelled, not returned from") },
                    { assertIsNot<SeamState.Torn>(sender.state.value, "cancelling a flush leaves the seam up") },
                )
                hold.releaseAll()
                assertEquals("held", received.await())
            }
        }

    /** Whether this arm says the host confirms a drain, so a delivery property can run from it. */
    private val FlushFixture.hostConfirmsADrain: Boolean
        get() = this is FlushFixture.CannotHold || this is FlushFixture.Holdable || this is FlushFixture.JoinerUnsupported

    /** Whether this arm says the joiner confirms a drain, and a delivery property can run from it. */
    private val FlushFixture.joinerConfirmsADrain: Boolean
        get() = this is FlushFixture.CannotHold || this is FlushFixture.Holdable

    /** Run [block] sending from each end in turn, over a fresh pair each time. No-op unless holdable. */
    private suspend fun TestScope.forEachHeldEnd(
        block: suspend CoroutineScope.(sender: Seam, receiver: Seam, hold: SendHold) -> Unit,
    ) {
        connectedPair { host, joiner ->
            (flushFixture() as? FlushFixture.Holdable)?.let { block(host, joiner, it.host) }
        }
        connectedPair { host, joiner ->
            (flushFixture() as? FlushFixture.Holdable)?.let { block(joiner, host, it.joiner) }
        }
    }

    // ── (13e) a Torn seam's peers collapses to { selfId } ────────────────────
    //
    // Contract from `Seam.peers`' KDoc (#1816): a torn fabric can reach nobody, so a `Torn` seam's
    // `peers` must be exactly `{ selfId }`. Until this was stated, what closed the gap was a
    // *convention* — `LinkSeam` and `MeshSeam` happen to collapse before latching, so `CompositeSeam`'s
    // reachability fold (whose only liveness test is "is this ply still attached") never saw a torn
    // member contributing peers. A fabric that tears without collapsing leaves the composite
    // advertising a peer only `sendTo` can disprove, by throwing `PeerNotConnected` for a peer `peers`
    // calls reachable.
    //
    // **Only the terminal value is asserted, deliberately.** The contract asks for the collapse to be
    // published before (or atomically with) the `Torn` latch, so a consumer woken by the terminal state
    // already sees it — but `peers` is a StateFlow, which conflates against each collector's
    // last-observed value, so no collector can reliably witness which write landed first. An ordering
    // assertion here would be unreliable in both directions; the terminal value is what the fold
    // actually reads, and it is exactly observable.
    //
    // The two ways a fabric deviates are asserted SEPARATELY, because they have different causes and
    // different fixes: still advertising a remote peer (a frozen pre-tear roster) versus having dropped
    // `selfId` (a shared session registry the closing seam removes itself from, or a collapse to
    // `emptySet()`). A single set-equality assertion would report both as one opaque mismatch.
    //
    // Gated on `collapsesPeersOnTear`; every `false` is a tracked bug, not a by-design gap.
    //
    // **Both ends are checked (#2601), and this row is what measured the SECOND half of #2372.**
    // `Seam.peers` is symmetric — that is the whole argument #2591 turned on — and the consumer this
    // protects, `CompositeSeam`'s reachability fold, folds whichever seam it was given: a joiner
    // freezing its pre-tear roster leaves a composite on the joining device advertising a peer only
    // `sendTo` can disprove. The joiner arm belongs here.
    //
    // It was held back because `MuxServerLoomConformanceTest`'s joiner is a `NamedMux` channel view
    // whose `peers` delegated to a still-live base, so a *closed* view advertised `PeerId(server)` —
    // measured, not argued. #2372 raised exactly that as its open second question ("Same question for
    // `peers`: a closed view advertises the base's roster, i.e. peers it will no longer deliver to —
    // the lie `Seam.peers`' KDoc forbids") and had no property that could reach it. This row was that
    // property, it red, and the fix collapses a torn view's roster to `{ selfId }` inside the same
    // critical section as the latch. See `closeDrivesStateTornNormal` for why all three held-back
    // rows were one defect.
    //
    // **Where the joiner PRECONDITION is weak, which is not where the obligation is.**
    // `joiner.peers.size >= 2` before the tear is satisfied by the fixture on any harness declaring
    // [JoinerRosterOrigin.FilledByConstruction], exactly as the joiner arm of
    // [peersReportsSelfIdAndAtLeastTwoAfterJoin] is. What no fixture supplies is the *collapse*: a
    // seeded roster (`LinkSeam`'s `setOf(selfId, remoteId)` constructor literal) is precisely the
    // shape that cannot collapse unless the seam collapses it — so the obligation is strongest
    // exactly where its precondition is weakest.
    //
    // **And on a SHARED-REGISTRY harness the collapse itself is supplied by the fixture — measured,
    // not argued (#2601).** The two ends of `InMemoryLoom` read one registry, and this row closes the
    // **host** first, which removes the host from it: the joiner's roster is already `{ selfId }`
    // before the joiner tears at all. So on those harnesses the joiner arm reads a terminal value the
    // *host's departure* produced, and would stay green on a joiner with no collapse-on-tear
    // whatsoever. That is the [JoinerRosterOrigin.FilledByConstruction] shape one level over, and it
    // is what a rig for this row runs into: a decorator freezing the joiner's roster at its close
    // does not red, because there is nothing left to freeze. Closing the joiner first would only move
    // the launder onto the host arm, symmetrically — a 2-peer suite over one shared registry cannot
    // put both ends on the strong side of this. The role-split fabrics are where the arm bites, and
    // they are the ones that ship two implementations.
    //
    // **BOTH preconditions are sampled before EITHER close, and that ordering is load-bearing.** On a
    // role-split fabric the host's `close()` reaches the joiner remotely, so a `joiner.peers` read
    // taken after it may legitimately have collapsed already — and a precondition that the tear
    // itself can satisfy is no precondition at all. Sampling both up front is what keeps
    // "the joiner had a remote peer to lose" a fact about the *join*, not about the teardown.
    //
    // **The host's roster is likewise read before the joiner closes**, for the reason
    // `closeDrivesStateTornNormal` gives at length: it keeps the host arms' meaning byte-identical to
    // the host-only form, so a red here is attributable to the new direction rather than to a
    // shared-registry fabric reacting to a second departure.
    //
    // The joiner's tear is its own `close()` here. The contract admits either that or the host's
    // reaching it remotely, and on a role-split fabric both have usually happened by this point; what
    // the assertion reads is the terminal roster, which is the same value either way.

    internal suspend fun runPeersCollapseToSelfIdWhenTorn(scope: TestScope) {
        if (!capabilities().collapsesPeersOnTear) return
        scope.connectedPair { host, joiner ->
            assertTrue(host.peers.value.size >= 2, "precondition: the pair must be connected before the tear")
            assertTrue(
                joiner.peers.value.size >= 2,
                "precondition: the JOINER must name a remote peer before the tear too, or it has " +
                    "nothing to collapse and its arms below would be green by absence (#2601); got " +
                    "${joiner.peers.value.map { it.value }}",
            )

            host.close()
            assertIs<SeamState.Torn>(host.state.value, "precondition: close() must latch Torn")
            val peers = host.peers.value

            joiner.close()
            assertIs<SeamState.Torn>(
                joiner.state.value,
                "precondition: the JOINER's close() must latch Torn — that is " +
                    "`closeDrivesStateTornNormal`'s obligation, and a joiner still live here would " +
                    "fail this row for its reason rather than for this one",
            )
            val joinerPeers = joiner.peers.value

            assertAll(
                {
                    assertEquals(
                        emptySet(),
                        peers - host.selfId,
                        "a Torn seam must advertise NO reachable remote peer — a torn fabric can reach " +
                            "nobody, and a decorator folding this seam (CompositeSeam) reads what is left " +
                            "here as still reachable until the member is detached",
                    )
                },
                {
                    assertTrue(
                        host.selfId in peers,
                        "a Torn seam's collapsed roster is { selfId }, not empty: peers always includes " +
                            "this peer's own id, so a seam that drops selfId on tear has collapsed too far " +
                            "(got ${peers.map { it.value }})",
                    )
                },
                {
                    assertEquals(
                        emptySet(),
                        joinerPeers - joiner.selfId,
                        "the JOINER must advertise NO reachable remote peer once Torn either (#2601) — a " +
                            "role-split fabric ships a different Seam on each end, and a joiner freezing " +
                            "its pre-tear roster leaves a CompositeSeam on the JOINING device folding a " +
                            "peer only sendTo can disprove. Got ${joinerPeers.map { it.value }}",
                    )
                },
                {
                    assertTrue(
                        joiner.selfId in joinerPeers,
                        "the JOINER's collapsed roster is { selfId }, not empty, for the same reason the " +
                            "host's is (#2601); got ${joinerPeers.map { it.value }}",
                    )
                },
            )
        }
    }

    @Test
    public fun peersCollapseToSelfIdWhenTorn(): TestResult =
        runTest { runPeersCollapseToSelfIdWhenTorn(this) }

    // ── (13f) a survivor stops advertising a peer that has departed ──────────
    //
    // The obligation `SeamCapabilities.reportsPeerLoss` names ("peer-drop reflected in peers/state"),
    // which until #2303/#2304 no property read — the flag was a free declaration every fabric set
    // `true` while nothing held anyone to it. It is also the one departure event **every** harness can
    // reach with no injection at all: `peersDrainWithoutTearOnInjectedMembershipDrain` needs the
    // `injectMembershipDrain` hook, and that hook's own KDoc names who can honour it — only an N-peer
    // harness whose shared roster survives one peer leaving. A strictly-2-peer role-split fabric
    // structurally cannot, because losing its only link IS a tear, so every such harness skips the
    // only neighbouring obligation. `peersCollapseToSelfIdWhenTorn` does not cover it either: that
    // closes the seam **being inspected**. Nothing closed one end and then looked at the other while
    // it was still live.
    //
    // **That paragraph used to carry a census — "which 3 of 19 subclasses override — all three of
    // them in-process shared-roster harnesses" — and both halves had gone stale before anyone read
    // them again (#2601).** Four overrode on `main`; #2652 took it to six. The count is not what the
    // argument rests on: what does the work is the *discriminator* the hook's KDoc already states,
    // and a reader who wants the current population can grep for the override in a second. A
    // hardcoded number in a comment is a claim nothing re-measures — it reads as a measured fact,
    // ages silently, and the sentence around it goes on being quoted long after it stops being true.
    // So state the discriminator; let the count be whatever it is.
    //
    // Note the sibling case this deliberately does NOT touch: `sendOnTornSeamThrows`' "measured …
    // across all 19 in-tree harnesses" a few hundred lines up. That is a *dated record of a
    // measurement*, and its denominator is part of what was measured — it stays true as written
    // however many harnesses exist today. The rule is not "no numbers in comments"; it is that a
    // count asserting the tree's PRESENT state has no way to stay true.
    //
    // **The assertion is a disjunction, and the naive form is wrong.** Three conforming shapes exist:
    // an N-peer mesh drops the peer and stays Woven; a strictly-2-peer link latches Torn (losing its
    // only link IS a tear); `NwSeam` treats peer loss as *recoverable* and re-forms Woven→Weaving
    // rather than tearing (see `connectedPair`'s teardown comment). "Drops the peer **or** latches
    // Torn" would red-light the third for behaving correctly. What all three share is the negative,
    // and it is what `Seam.peers`' own KDoc already requires — *a peer in `peers` must be addressable
    // by `sendTo`* — so a survivor must not sit at Woven advertising a peer `sendTo` would refuse.
    //
    // **The precondition is what stops the disjunction being satisfied by the state it started in.**
    // A survivor advertising no remote peer at all would satisfy the roster arm from the first instant,
    // and one that was never Woven would satisfy the state arm — in both cases green without the
    // departure having caused anything. Asserting both up front makes the only way to satisfy the
    // disjunction a transition the departure produced.
    //
    // **Which peer must leave is decided from the survivor's own roster, and two naive answers are
    // both wrong.** Keying the arm to `joiner.selfId` red-lights a fabric that labels a peer
    // provisionally and reconciles the real id asynchronously: `WebRTC`'s host advertises a
    // locally-minted `peer-…` until the ID exchange completes, so `joiner.selfId in host.peers` is
    // simply false at the instant the pair connects. Keying it instead to "the survivor advertises no
    // remote at all" red-lights a fabric whose roster is legitimately wider than the joiner:
    // `TieredSeam`'s union spans two disjoint tiers, so its host keeps a sibling server after the
    // joiner departs, and must.
    //
    // So the target is the strongest statement the survivor's own roster supports — `{joiner.selfId}`
    // when the survivor names the joiner by that id, and otherwise the whole set of remotes it was
    // advertising, of which at least one must go. That conditional can only *tighten* the obligation,
    // never loosen it, which is why it is not a knob choosing the vacuous case: the weak arm is taken
    // exactly when the strong arm is unstatable. Every in-tree harness lands on an exact obligation —
    // the multi-remote one (tiered) names the joiner, and the provisionally-labelling one (webrtc) has
    // exactly one remote, so "some remote left" *is* "the joiner left".
    //
    // The residual hole is a fabric that is BOTH provisionally-labelling AND multi-remote: it could
    // satisfy the arm by dropping the wrong peer. None exists in tree, and N-peer peer-leave is
    // `MeshConformanceSuite`'s coverage rather than this suite's, which ADR-001 fixes at two Looms.
    //
    // **Unbounded, and that is the shape of its red.** Like every other delivery obligation here
    // (`payloadOfExactlyTheBudgetIsCarried`, `wovenSeamCapabilityIsHonest`'s live arm), the await IS
    // the assertion and `runTest`'s ceiling is the backstop. An inner `withTimeout` would be measured
    // in VIRTUAL time, which a real-IO fabric does not advance: the clock would jump the whole bound
    // while the socket was still carrying the disconnect, failing a fabric that was working fine.
    //
    // **What it cannot detect,** stated because the arms hide different things:
    //  - it is an *eventual* obligation, so it cannot bound how long a survivor may advertise a
    //    departed peer — only that it must stop;
    //  - the state arm accepts *any* departure from Woven, so a fabric that leaves Woven and keeps the
    //    departed peer in `peers` forever would pass. That is the price of not red-lighting a
    //    recoverable re-form, and it is narrow rather than free: all three conforming shapes reach a
    //    STABLE satisfying value (the two mesh shapes drop the peer, the 2-peer shape latches Torn), so
    //    the `combine` below cannot lose the verdict to StateFlow conflation either.
    //
    // Gated on `reportsPeerLoss`; every `false` is a tracked bug, not a by-design gap — a fabric that
    // keeps a departed peer reachable-looking is lying to every consumer that reads `peers`.
    //
    // ## Mutation receipt (#2304)
    //
    // JVM, `--rerun`/source-changed so every row EXECUTED. "pre-existing" is the same mutation with
    // this property removed from the picture — it measures the HOLE rather than asserting it. **real**
    // = a defect that could ship; **rig** = a mutation of this obligation itself, checking each arm is
    // load-bearing.
    //
    // | # | Mutation | Kind | this property | pre-existing suite |
    // |---|----------|------|---------------|--------------------|
    // | 1 | `InMemoryLoom.remove` stops removing the peer from the shared roster | real (reference) | RED — in-memory, tiered, composite (roster arm) | RED — `peersDrainWithoutTear…` ×2, `MeshConformanceSuite.peerLeaveUpdatesSurvivorRosters` ×2 |
    // | 2 | `BridgePeerLink` keeps the peer on `.notConnected` | real (fabric) | RED — multipeer | RED — 4 × `MultipeerPeerLinkFactoryJvmTerminalDropTest` |
    // | 3 | the multipeer fake's `mc_session_close` back to `= Unit` (its pre-#2304 body) | real (harness) | **RED — multipeer, 1 of 67** | **green — all 66** |
    // | 4 | `MeshSeam.publishRosters` makes `peers` grow-only | real (fabric) | **green** | RED — 12 across `:kuilt-core` + `:kuilt-conformance` |
    // | 5 | the mux-hub harness un-declares its `reportsPeerLoss` gap | rig | RED in 0.004 s — the Torn precondition, naming the cause | green |
    // | 6 | roster arm deleted from the disjunction | rig | RED — in-memory, tiered, composite, gossip | green |
    // | 7 | state arm deleted from the disjunction | rig | **green everywhere** | green |
    //
    // **Row 3 is the argument.** A fake whose session-close told nobody could not represent a peer
    // departure at all, and the entire pre-existing suite was green against it — the hole this
    // obligation closes, measured rather than claimed. Rows 1 and 2 are blast radius, not diagnosis:
    // both defects were already caught elsewhere, and the rows say so.
    //
    // **The green cells are the interesting ones, and rows 4 and 7 are one fact seen twice.** The
    // state arm never carries a verdict in tree (row 7), because every in-tree fabric that tears on
    // peer loss also collapses its roster — so a roster-only defect on a *tearing* fabric is invisible
    // here (row 4). That is correct rather than a shortfall: a survivor that latches Torn while
    // freezing its pre-tear roster is exactly `SeamCapabilities.collapsesPeersOnTear`'s shortfall, and
    // dropping the arm would make this obligation red for a gap another flag already owns and another
    // property (`peersCollapseToSelfIdWhenTorn`) already asserts. N-peer roster shrinkage is
    // `MeshConformanceSuite`'s, which row 4 shows holding.
    //
    // Two more assertions have no red in any row: the two "before" preconditions. That is correct and
    // not a gap — neither describes behaviour under test, and the only thing either can catch is a
    // harness handing back a pair that is not actually connected, which is exactly what they exist
    // for. The third precondition is the one that does describe behaviour, and row 5 is its red.

    @Test
    public fun survivorStopsAdvertisingADepartedPeer(): TestResult =
        runTest {
            if (!capabilities().reportsPeerLoss) return@runTest
            connectedPair { host, joiner ->
                val remotesBefore = host.peers.value - host.selfId
                assertAll(
                    {
                        assertTrue(
                            remotesBefore.isNotEmpty(),
                            "precondition: the survivor must advertise a remote peer BEFORE the departure, " +
                                "or the roster arm below is satisfied from the first instant and asserts " +
                                "nothing (host peers: ${host.peers.value.map { it.value }}, " +
                                "host selfId: ${host.selfId.value})",
                        )
                    },
                    {
                        assertIs<SeamState.Woven>(
                            host.state.value,
                            "precondition: the survivor must be Woven BEFORE the departure, or the state arm " +
                                "below is satisfied from the first instant and asserts nothing",
                        )
                    },
                )

                joiner.close()

                // The THIRD precondition, and the one that turns this obligation's worst red — an
                // unbounded wedge — into a named diagnosis. The two above establish the survivor's
                // starting state; this establishes that the event under test actually happened. A seam
                // whose `close()` is a purely local unsubscribe never reaches the transport, so no peer
                // departs, and the survivor is then *correctly* still advertising it — the await below
                // would hang to `runTest`'s ceiling reporting nothing but a timeout. A mux CHANNEL VIEW
                // is exactly that seam (`MuxBase.ChannelView.close` closes its own spool while `state`
                // and `peers` keep delegating to the live base), which is why the mux-hub harness
                // declares this obligation a gap rather than passing it.
                //
                // It is an assertion rather than an early-return on purpose: "did the joiner tear?" is
                // precisely the condition a fabric could use to opt out of the whole property, and
                // `closeDrivesStateTornNormal` already makes it UNGATED CORE — so a joiner that does not
                // latch Torn here is non-conforming twice over, not exempt.
                assertIs<SeamState.Torn>(
                    joiner.state.value,
                    "precondition: the departing peer must genuinely have left — close() latches Torn " +
                        "(ungated core, closeDrivesStateTornNormal). This joiner did not, so its close() " +
                        "was a local unsubscribe the survivor could never observe and nothing below " +
                        "would be testing the survivor's reaction to a departure",
                )

                // `{joiner.selfId}` when the survivor names the departing peer by that id, otherwise
                // every remote it was advertising — see the block comment: the conditional takes the
                // weaker target only where the stronger one is unstatable, so it can never loosen the
                // obligation for a fabric that could have met the stronger one.
                val mustLeave =
                    if (joiner.selfId in remotesBefore) setOf(joiner.selfId) else remotesBefore

                host.peers.combine(host.state) { peers, state ->
                    mustLeave.any { it !in peers } || state !is SeamState.Woven
                }.first { it }
            }
        }

    // ── (14) send while Weaving is best-effort — never throws ────────────────
    //
    // Contract (issue #1367 sub-decision 1): a send while [SeamState.Weaving] is best-effort — it
    // must NOT throw; delivery is simply not guaranteed until [SeamState.Woven]. Only [SeamState.Torn]
    // sends throw. This pins the reconciled contract so no fabric revives the old "Weaving send is an
    // error" behaviour.
    //
    // [newLoomPair]'s harnesses are all instant-[SeamState.Woven] (see the class KDoc's "Weaving timing
    // invariant"), so a genuinely-Weaving seam is only available from [DelayedWovenLoom] — the reference
    // Weaving harness in this module. The assertion is therefore driven through it rather than the fabric
    // under test, mirroring how [DelayedWovenLoomTest] already owns the Weaving-delivery invariant.

    @Test
    public fun sendWhileWeavingDoesNotThrow(): TestResult =
        runTest {
            val loom = DelayedWovenLoom()
            val host = loom.host(Pattern("host")) as DelayedWovenSeam
            val joiner = loom.join(InMemoryTag("joiner")) as DelayedWovenSeam

            assertIs<SeamState.Weaving>(host.state.value, "host must be Weaving before markWoven()")
            assertIs<SeamState.Weaving>(joiner.state.value, "joiner must be Weaving before markWoven()")

            // Best-effort: neither send may throw while the seam is still Weaving.
            host.broadcast(byteArrayOf(1))
            host.sendTo(joiner.selfId, byteArrayOf(2))
        }

    // ── (13b) incoming completes when a mid-session transport death is injected ──
    //
    // Contract from Seam.incoming KDoc: `incoming` completes once the seam reaches Torn — "whether via
    // local close OR a remote disconnect." The `incomingCompletesWhenSeamCloses` obligation covers the
    // local-close half; this covers the remote-disconnect half — the transport dies under a live
    // session, with no local close() call. A conforming fabric must latch Torn AND complete `incoming`
    // atomically (never state-terminal-but-incoming-open).
    //
    // Gated on a HARNESS hook, not a SeamCapabilities flag: only a harness with a handle on the
    // transport under the seam can inject death. The default `injectMidSessionDeath` returns false, so
    // every fabric whose harness cannot inject death early-returns (a silent skip); only a harness that
    // overrides the hook to actually kill the transport runs the assertion.

    @Test
    public fun incomingCompletesOnInjectedMidSessionDeath(): TestResult =
        runTest(timeout = TEST_WEDGE_BACKSTOP) { runIncomingCompletesOnInjectedMidSessionDeath(this) }

    internal suspend fun runIncomingCompletesOnInjectedMidSessionDeath(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            // Read the declaration BEFORE injecting: a harness whose fabric answers a death
            // differently on purpose (ObligationDeclaration.NotApplicable.ContractDiffers) can
            // inject, but this obligation is not the one that holds for it — the DEVIATION is
            // asserted by midSessionDeathDeclarationIsHonest instead. Injecting first and skipping
            // after would perform a destructive drop for nothing.
            if (midSessionDeathDeclaration() !is ObligationDeclaration.Proven) return@connectedPair
            val injected = injectMidSessionDeath(host, joiner)
            if (!injected) return@connectedPair // meta-test reds on Proven-without-injection.

            // Both symmetric ends must reach Torn on the injected transport death AND both `incoming`
            // flows must complete (a late collector on the drained spool terminates). The suspend
            // collection happens first; the terminal-state checks are batched through assertAll so
            // both failures surface at once.
            //
            // **Unbounded, and `runTest`'s wall-clock ceiling is the backstop (#3483).** Each wait used
            // to sit inside `withTimeout(5.seconds)`, which is VIRTUAL time here: once this coroutine
            // parks and nothing else is queued, the scheduler jumps the clock to the bound. A real-IO
            // harness delivers the death on the wall clock — `WebSocketConformanceTest`'s client seam
            // tears only when its reader thread sees the socket close, a few ms after the rig cuts
            // the accepted connection (#4087) — so the bound fired in ~16 ms of real time on a fabric that was working
            // fine, whenever the client had not torn before the wait began. That race moved with JIT
            // warmth and load, which made it look like test ordering.
            // `MidSessionDeathWallClockRigTest` forces the losing side, and reds if a bound returns on the
            // joiner's `state` wait.
            val hostTorn = host.state.first { it is SeamState.Torn }
            host.incoming.toList()
            val joinerTorn = joiner.state.first { it is SeamState.Torn }
            joiner.incoming.toList()

            assertAll(
                { assertIs<SeamState.Torn>(hostTorn, "host must latch Torn on injected mid-session transport death") },
                { assertIs<SeamState.Torn>(joinerTorn, "joiner must latch Torn on injected mid-session transport death") },
            )
        }

    // ── (13c) a membership drain shrinks peers WITHOUT tearing the survivor ───
    //
    // The distinct event from a transport tear (#1466): a peer leaves `Seam.peers` while the
    // survivor's `state` stays Woven — no `close()`, no Torn latch. `incomingCompletesOnInjectedMid
    // SessionDeath` covers the TEAR (both ends latch Torn, both `incoming` complete); this covers
    // the DRAIN (survivor stays Woven, roster shrinks). #1466 shipped green precisely because the
    // harness could only inject a tear, so a consumer that only woke on a tear suspended forever on
    // a drain — invisible to every suite obligation. This makes the drain a first-class injectable
    // event so a survivor-side obligation can assert on it.
    //
    // Gated on a HARNESS hook, not a SeamCapabilities flag: only an N-peer harness whose shared
    // roster survives one peer leaving (e.g. InMemoryLoom) can inject a drain-without-tear; a
    // strictly-2-peer mesh must tear when its only link drops. The default `injectMembershipDrain`
    // returns false, so such harnesses early-return (a silent skip declared via `membershipDrainDeclaration`).

    @Test
    public fun peersDrainWithoutTearOnInjectedMembershipDrain(): TestResult =
        runTest {
            connectedPair { host, joiner ->
                val drainedPeer = joiner.selfId
                // Declaration first — see incomingCompletesOnInjectedMidSessionDeath for why.
                if (membershipDrainDeclaration() !is ObligationDeclaration.Proven) return@connectedPair
                val injected = injectMembershipDrain(host, joiner)
                if (!injected) return@connectedPair // meta-test reds on Proven-without-injection.

                // Bounded: the survivor observes the drained peer leave its roster (no unbounded advance).
                val peersAfter = withTimeout(5.seconds) { host.peers.first { drainedPeer !in it } }

                // The defining invariant of a DRAIN (vs a tear): the survivor's state stays Woven.
                assertAll(
                    { assertFalse(drainedPeer in peersAfter, "drained peer must leave the survivor's peers") },
                    {
                        assertIs<SeamState.Woven>(
                            host.state.value,
                            "a membership drain must NOT tear the survivor — state stays Woven (distinct from a transport tear)",
                        )
                    },
                )
            }
        }

    // ── (13d) self-dial rejection — observable roster changes and broadcast echoes ──
    //
    // The #1466 class as a first-class obligation: a symmetric advertise+browse fabric dials its own
    // advertisement (real Bonjour/mDNS returns a device its own service), so a live seam sees a
    // connection whose remote resolves to `selfId`. The self-connection guard MUST drop it — registering
    // self is exactly what wedged #1466: `selfId` lands in the registry, and when that self-link later
    // fails the close-loop evicts *self*, collapsing the survivor's roster to {theOtherPeer} while it
    // stays Woven (no Torn) — invisible to every consumer keying on `peers`/`host`/`Torn`.
    //
    // A rejected self-dial is probed two complementary ways, because a broken guard can manifest in
    // either of two shapes depending on the fabric:
    //   (a) **roster self-eviction** — self is registered as a remote, then the self-link fails and its
    //       close evicts *self* from `peers`, collapsing the survivor's roster to {theOtherPeer} while it
    //       stays Woven. This is the literal #1466 signature. Caught by the `peers`-unchanged assertion
    //       below (and independently by [connectedPair]'s continuous monitor).
    //   (b) **live self-loopback** — self is registered AND its link stays live, so the host's own
    //       broadcast is delivered back to it stamped `sender == selfId` (a healthy seam never loops a
    //       peer's own broadcast to itself). Caught by the broadcast-echo assertion below.
    // Both are asserted, but each needs its own observable consequence (see the KDoc below). A
    // *passive* "no self-frame arrives" check (no broadcast) would be near-vacuous — a self-link's only
    // frames are the identity `NwHello`s, consumed as identity and never surfaced to `incoming` — so we
    // broadcast to force a live self-loopback (shape b) to reveal itself. (For the reference `NwSeam`
    // fake a self-dial's two connection ends share one radio link and tear each other, so a broken guard
    // there surfaces as shape (a), the roster eviction; a fabric whose self-link is a durable loopback
    // surfaces as shape (b).) The state assertions backstop both by sampling Woven at the end;
    // they cannot rule out an earlier transition that has already returned to Woven.
    //
    // Gated on a HARNESS hook, not a SeamCapabilities flag: only a harness that can make a live seam see
    // a connection to its own `selfId` (e.g. the `FakeNwRadio` self-endpoint path, #1485) can inject it.
    // The default [injectSelfDial] returns false, so harnesses that cannot self-dial early-return (a
    // silent skip declared via [selfDialDeclaration]). `incoming` is single-collection (ADR-034) and [connectedPair]
    // does NOT collect either end's `incoming`, so the collectors below are their sole readers.
    //
    // **Both ends are checked (#2601), and this row is the one that needed a wider hook.** The other
    // fourteen rows the sweep found could be asserted on the joiner with no signature change; this one
    // could not, because its stimulus is *injected* and [injectSelfDial] took only a host — so a joiner
    // arm written against the old hook would have asserted three properties of a seam nothing had
    // dialled, which is a green that means nothing. The hook now takes both ends and must inject at
    // both. What it still cannot do is verify the harness dialled the end it named: a correctly guarded
    // self-dial is invisible by construction, so there is no observable to check against, the same
    // structural gap [selfDialDeclaration] records for its `NotConstructible` arm.
    //
    // **Where the joiner arms can fail, and where they cannot.** No fixture supplies a self-dial —
    // unlike the roster, which a shared registry can fill ([JoinerRosterOrigin] is the declaration for
    // exactly that) — so the joiner arms rest entirely on the joining seam's own guard. On every
    // in-tree harness that declares Proven, both ends are the same class (`NwSeam`, `BridgePeerLink`,
    // `MCSessionLink`) or the guard is a factory-level `require` (mDNS), so the arms currently pass by
    // sharing an implementation rather than by two independent guards agreeing. That is worth writing
    // down rather than counting as proof: the row's value is that a fabric which later splits its ends
    // — or gains a joiner whose guard lives elsewhere — cannot regress on the joining device while the
    // host keeps looking healthy, within the observation limits below. The literal #1466 direction
    // — evicting *self* — can red [connectedPair]'s continuous monitor before the roster arm is reached.

    /**
     * Probe a connected pair for roster changes, broadcast echoes attributed to self, and a final
     * state other than [SeamState.Woven] after [injectSelfDial].
     *
     * **Roster-union blindness, at either end (#2538).** If a fabric publishes
     * `registry.peers + selfId` (as `MCSessionLink` does), adding or removing a binding for self alone
     * leaves that set unchanged. The roster-equality arm cannot distinguish a rejected self-dial
     * from an incorrectly bound self-peer. [monitorSelfAlwaysInPeers] is blind to that binding too:
     * the union always includes self. The echo probe can detect a live self-link only if it carries
     * the broadcast back to `incoming`; it does not prove that the registry refused the binding.
     *
     * **No pre-Woven observation.** [connectedPair] supplies seams after hosting and joining, so
     * injection into a healthy pair starts with real peers already connected. This cannot test
     * whether self-dial makes a fresh, peerless seam flip from [SeamState.Weaving] to [SeamState.Woven].
     * The state arms only sample after the echo probes; even a later transient re-weave can be missed
     * if it returns to Woven before that sample. A fabric-specific fresh-link test must cover the
     * first-transition case; `MCSessionLinkSelfDialTest.aSelfDialNeverWeavesTheSeam` shows that fixture.
     *
     * When binding a fabric, ask: **on which conforming implementations is this arm unable to fail?**
     * A green result establishes only the observations above, not absence of an internal self-binding.
     */
    @Test
    public fun selfDialIsRejected(): TestResult = runTest { runSelfDialIsRejected(this) }

    internal suspend fun runSelfDialIsRejected(scope: TestScope) {
        scope.connectedPair { host, joiner ->
            val hostPeersBefore = host.peers.value
            val joinerPeersBefore = joiner.peers.value
            // Declaration first — see incomingCompletesOnInjectedMidSessionDeath for why.
            if (selfDialDeclaration() !is ObligationDeclaration.Proven) return@connectedPair
            val injected = injectSelfDial(host, joiner)
            if (!injected) return@connectedPair // meta-test reds on Proven-without-injection.

            // **The two probes run SEQUENTIALLY, and that is load-bearing (#2601)** — the trap
            // `runIncomingCompletesWhenSeamCloses` hit while it still had virtual bounds (until
            // #3519). Each probe spends a 2 s *virtual* window waiting for an echo that must never
            // arrive, so running them concurrently on a real-IO harness lets the first `broadcast`'s
            // suspension on a real socket fast-forward the clock through the second window before
            // its `broadcast` is reached. That failure is a false
            // GREEN, not a flake: an unspent window returns `null`, which is this arm's PASS. Giving
            // each end its own window costs virtual time and nothing else, and leaves the host arms
            // byte-identical to the host-only form.
            val hostEcho = probeForSelfEcho(host)
            val joinerEcho = probeForSelfEcho(joiner)

            assertAll(
                {
                    assertNull(
                        hostEcho,
                        "a rejected self-dial must not register a self-link: the host's own broadcast must " +
                            "never loop back to it attributed to selfId",
                    )
                },
                { assertEquals(hostPeersBefore, host.peers.value, "peers must be unchanged after the self-dial") },
                {
                    assertIs<SeamState.Woven>(
                        host.state.value,
                        "state must be Woven when sampled after the probes (no tear, no stall in Weaving)",
                    )
                },
                {
                    assertNull(
                        joinerEcho,
                        "the JOINER's own broadcast must never loop back to it attributed to selfId either — " +
                            "a role-split fabric ships a different Seam on each end (#2601), so the host's " +
                            "guard proves nothing about the one a joining device runs",
                    )
                },
                {
                    assertEquals(
                        joinerPeersBefore,
                        joiner.peers.value,
                        "a rejected self-dial must not change the JOINER's peers either " +
                            "when sampled after the probes",
                    )
                },
                {
                    assertIs<SeamState.Woven>(
                        joiner.state.value,
                        "the JOINER's state must be Woven when sampled after the probes " +
                            "(no tear, no stall in Weaving)",
                    )
                },
            )
        }
    }

    /**
     * Broadcast one probe from [seam] and return the frame that came back attributed to its own
     * `selfId`, or `null` if none did within the window.
     *
     * Subscribes the sole `incoming` collector first, then lets the injected self-dial fully
     * resolve-or-drop, then broadcasts. A live self-link that carries this broadcast back attributed
     * to `selfId` fails the caller's arm (non-null); a healthy seam never does (window elapses ⇒ null ⇒
     * pass). A self-binding with no observable echo is outside this probe's reach. One collector per
     * seam, so ADR-034's single-collection contract holds at both ends.
     */
    private suspend fun CoroutineScope.probeForSelfEcho(seam: Seam): Swatch? {
        val selfEcho = async {
            withTimeoutOrNull(2.seconds) { seam.incoming.first { it.sender == seam.selfId } }
        }
        delay(100.milliseconds) // let the injected self-dial resolve/drop and the collector subscribe
        seam.broadcast(byteArrayOf(0x5E.toByte(), 0x1F))
        return selfEcho.await()
    }

    // ─────────────────────────────────────────────────────────────────────────
    //  Meta-test — every declared gap is trackable.
    // ─────────────────────────────────────────────────────────────────────────

    /** A refused colliding newcomer cannot evict the incumbent or interrupt its delivery. */
    @Test
    public fun duplicateRemoteIdDoesNotEvictTheIncumbent(): TestResult = runTest {
        runIdentityObligation(this, duplicatePeerIdDeclaration(), ::injectDuplicatePeerId)
    }

    /** A blank announcement cannot change either roster, tear the seam, or interrupt delivery. */
    @Test
    public fun blankRemoteIdIsRejected(): TestResult = runTest {
        runIdentityObligation(this, blankPeerIdDeclaration(), ::injectBlankPeerId)
    }

    internal suspend fun runIdentityObligation(
        scope: TestScope,
        declaration: ObligationDeclaration,
        inject: suspend (Seam, Seam) -> Boolean,
    ) {
        if (declaration !is ObligationDeclaration.Proven) return
        scope.connectedPair { host, joiner ->
            assertTrue(
                identitySurvives(host, joiner, inject),
                "identity refusal must preserve both rosters, Woven states, and incumbent delivery",
            )
        }
    }

    /** Cross-check the duplicate declaration against its injection hook. */
    @Test
    public fun duplicatePeerIdDeclarationIsHonest(): TestResult = runTest {
        runIdentityDeclaration(this, duplicatePeerIdDeclaration(), ::injectDuplicatePeerId)
    }

    /** Cross-check the blank declaration against its injection hook. */
    @Test
    public fun blankPeerIdDeclarationIsHonest(): TestResult = runTest {
        runIdentityDeclaration(this, blankPeerIdDeclaration(), ::injectBlankPeerId)
    }

    internal suspend fun runIdentityDeclaration(
        scope: TestScope,
        declaration: ObligationDeclaration,
        inject: suspend (Seam, Seam) -> Boolean,
    ) {
        scope.connectedPair { host, joiner ->
            when (declaration) {
                ObligationDeclaration.Proven -> assertTrue(
                    inject(host, joiner),
                    "Proven requires an actual identity injection",
                )
                is ObligationDeclaration.Gap -> {
                    val injected = inject(host, joiner)
                    assertAll(
                        { assertTrue(declaration.trackingUrl.isNotBlank(), GAP_NEEDS_A_URL) },
                        { assertFalse(injected, "an injectable identity event cannot remain a Gap") },
                    )
                }
                is ObligationDeclaration.NotApplicable.NotConstructible -> {
                    val injected = inject(host, joiner)
                    assertAll(
                        { assertTrue(declaration.reason.isNotBlank(), NOT_APPLICABLE_NEEDS_A_REASON) },
                        { assertFalse(injected, "an injected identity event is constructible") },
                    )
                }
                is ObligationDeclaration.NotApplicable.ContractDiffers -> {
                    assertTrue(declaration.reason.isNotBlank(), NOT_APPLICABLE_NEEDS_A_REASON)
                    assertFalse(
                        identitySurvives(host, joiner, inject),
                        "ContractDiffers must demonstrate a deviation from the identity obligation",
                    )
                }
            }
        }
    }

    private suspend fun CoroutineScope.identitySurvives(
        host: Seam,
        joiner: Seam,
        inject: suspend (Seam, Seam) -> Boolean,
    ): Boolean {
        val hostPeers = host.peers.value
        val joinerPeers = joiner.peers.value
        assertAll(
            { assertTrue(joiner.selfId in hostPeers, "precondition: host holds the incumbent") },
            { assertTrue(host.selfId in joinerPeers, "precondition: joiner holds the incumbent") },
            { assertIs<SeamState.Woven>(host.state.value) },
            { assertIs<SeamState.Woven>(joiner.state.value) },
        )
        assertTrue(inject(host, joiner), "identity injection must actually fire at both ends")
        // Assert before sending, so a tear reports an assertion rather than a send exception.
        if (
            host.peers.value != hostPeers || joiner.peers.value != joinerPeers ||
            host.state.value !is SeamState.Woven || joiner.state.value !is SeamState.Woven
        ) return false
        // Separate bounded windows: a real-IO suspension in one direction cannot spend the other.
        val forward = identityDelivery(host, joiner)
        val reverse = identityDelivery(joiner, host)
        return forward && reverse && host.peers.value == hostPeers && joiner.peers.value == joinerPeers &&
            host.state.value is SeamState.Woven && joiner.state.value is SeamState.Woven
    }

    private suspend fun CoroutineScope.identityDelivery(from: Seam, to: Seam): Boolean {
        val payload = byteArrayOf(0x25, 0x61)
        val received = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(2.seconds) { to.incoming.firstOrNull() }
        }
        from.broadcast(payload)
        val frame = received.await()
        return frame != null && frame.sender == from.selfId && frame.toByteArray().contentEquals(payload)
    }

    // ── (15) every `false` capability declares a gap URL ─────────────────────
    //
    // Inherited by every fabric. A fully-conforming fabric declares no false flags and passes
    // vacuously; the instant a fabric flips a flag off without recording an issue URL, this fails.
    // This is the loud-gap guarantee: a capability gap can never be silent.

    @Test
    public fun everyFalseCapabilityDeclaresAGap() {
        val gaps = capabilityGaps()
        val undeclared = capabilities().falseFlags().filter { gaps[it].isNullOrBlank() }
        assertTrue(
            undeclared.isEmpty(),
            "every false capability must declare a non-blank gap URL in capabilityGaps(); undeclared: $undeclared",
        )
    }

    // ── (15b) the joiner-roster fixture is declared, and the declaration is not contradicted ──
    //
    // The accountability half of #2591, and the analog of [everyFalseCapabilityDeclaresAGap] for a
    // fixture fact rather than a capability flag. Adding `joiner.peers ≥ 2` to the core obligation
    // closes the hole only where the assertion can fail; on a harness whose two ends share one backend
    // it is satisfied by construction, and a suite that did not say so would have swapped an invisible
    // gap for an invisible green. So each harness names its arm and this test audits the naming.
    //
    // **There is deliberately no machine refutation, and the obvious one is unsound.** Refusing
    // [JoinerRosterOrigin.TheJoinPath] from a harness whose `newLoomPair()` returns one `Loom` twice
    // is wrong in both directions, at the two harnesses that matter most: `NearbyConformanceTest` is
    // `loom to loom` and REAL (since #1878 the roster belongs to the weave, so one loom owns two
    // independent rosters), while `IdentifiedConformanceTest` and `WebRTCConformanceTest` return
    // DISTINCT looms and are maximally vacuous (`setOf(selfId, remoteId)` is a constructor literal, and
    // no identity test sees an id passed as an argument). What decides reachability is who owns the
    // roster, which is not observable from outside a `Seam` — so this charges the same toll
    // [everyFalseCapabilityDeclaresAGap] charges instead: whichever arm a harness picks costs a
    // sentence naming a mechanism a reviewer can go and read. A check that fires on the wrong
    // harnesses would be worse than none, because a reader stops looking.
    //
    // Not a `runTest`, and it does not weave: with no machine refutation left there is nothing a live
    // pair could tell it, and constructing one anyway would cost every real-socket harness a bound
    // port to say nothing. What it asserts is a property of the declaration alone.

    @Test
    public fun joinerRosterOriginIsDeclaredAndHonest() {
        when (val origin = joinerRosterOrigin()) {
            is JoinerRosterOrigin.TheJoinPath ->
                assertTrue(
                    origin.how.isNotBlank(),
                    "JoinerRosterOrigin.TheJoinPath must NAME the mechanism that admits the remote — " +
                        "the seam method, handshake or frame a reviewer can go and read — because " +
                        "nothing here can check the claim for them. \"The two Looms are distinct\" is " +
                        "not a mechanism: LinkSeam is handed its counterparty's id as a constructor " +
                        "argument and is filled by construction on two distinct Looms",
                )

            is JoinerRosterOrigin.FilledByConstruction ->
                assertTrue(
                    origin.why.isNotBlank(),
                    "JoinerRosterOrigin.FilledByConstruction must say WHAT fills the joiner's roster — " +
                        "a shared registry or a seeded constructor argument — and, where the harness " +
                        "folds a role-split fabric into one process, link the issue for splitting it. " +
                        "A bare declaration tells a reader auditing a green joiner assertion nothing " +
                        "about why it could not have failed",
                )
        }
    }

    // ── (16) the mid-session-death declaration is honest ─────────────────────
    //
    // The harness-hook analog of [everyFalseCapabilityDeclaresAGap], widened by #2568 from "an
    // un-proven obligation is tracked" to "whichever of the four arms you declare, the suite checks
    // it". [injectMidSessionDeath]'s own return value is the cross-check the harness cannot fake
    // without actually injecting; [ObligationDeclaration]'s KDoc carries the arm-by-arm contract and
    // states what each arm still cannot detect.

    @Test
    public fun midSessionDeathDeclarationIsHonest(): TestResult =
        runTest { runMidSessionDeathDeclarationIsHonest(this) }

    /**
     * The body of [midSessionDeathDeclarationIsHonest], separated so `ObligationDeclarationRigTest`
     * can drive it against deliberately-lying harnesses inside ONE `runTest` (a nested `runTest`
     * returns an un-awaited Promise on wasmJs/JS). Every check lives here, never in the wrapper.
     */
    internal suspend fun runMidSessionDeathDeclarationIsHonest(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            when (val declared = midSessionDeathDeclaration()) {
                is ObligationDeclaration.Proven ->
                    assertTrue(
                        injectMidSessionDeath(host, joiner),
                        "Proven claims incomingCompletesOnInjectedMidSessionDeath ran — but " +
                            "injectMidSessionDeath returned false, so it early-returned and asserted " +
                            "nothing. Override the hook, or declare Gap/NotApplicable.",
                    )

                is ObligationDeclaration.Gap -> {
                    val injected = injectMidSessionDeath(host, joiner)
                    assertAll(
                        { assertTrue(declared.trackingUrl.isNotBlank(), GAP_NEEDS_A_URL) },
                        {
                            assertFalse(
                                injected,
                                "this harness CAN inject a mid-session death, so it has no gap: declare " +
                                    "Proven, or ContractDiffers if the fabric answers a death differently " +
                                    "on purpose",
                            )
                        },
                    )
                }

                // ── the two anti-vacuity checks ─────────────────────────────
                //
                // An "I cannot reach this state" opt-out the suite BELIEVES would move the vacuity one
                // level up, where it is harder to see: a visible tracked gap becomes an invisible
                // self-certified green. Neither arm is believed.

                is ObligationDeclaration.NotApplicable.ContractDiffers -> {
                    assertTrue(declared.reason.isNotBlank(), NOT_APPLICABLE_NEEDS_A_REASON)
                    assertTrue(
                        injectMidSessionDeath(host, joiner),
                        "ContractDiffers must DEMONSTRATE the deviation, not assert it: injectMidSessionDeath " +
                            "returned false, so nothing was injected and nothing was watched. A harness that " +
                            "cannot inject the event has a Gap (or NotConstructible), not a differing contract.",
                    )
                    // The obligation's OWN postcondition must fail. This is the positive property the arm
                    // buys — and it inverts into a regression guard: the day the fabric starts latching Torn
                    // on peer loss (undoing #1513 for kuilt-nw), this declaration goes red.
                    val hostTorn = withTimeoutOrNull(DEVIATION_WINDOW) { host.state.first { it is SeamState.Torn } }
                    val joinerTorn = withTimeoutOrNull(DEVIATION_WINDOW) { joiner.state.first { it is SeamState.Torn } }
                    assertAll(
                        { assertNull(hostTorn, "the host latched Torn on the injected death — $CONTRACT_DOES_NOT_DIFFER") },
                        { assertNull(joinerTorn, "the joiner latched Torn on the injected death — $CONTRACT_DOES_NOT_DIFFER") },
                    )
                }

                is ObligationDeclaration.NotApplicable.NotConstructible -> {
                    assertTrue(declared.reason.isNotBlank(), NOT_APPLICABLE_NEEDS_A_REASON)
                    assertFalse(
                        injectMidSessionDeath(host, joiner),
                        "this harness just injected a mid-session death, so the event IS constructible here: " +
                            "declare Proven, or ContractDiffers if the fabric answers it differently on purpose",
                    )
                    // Refute the STATED REASON, which is always some form of "a peer going away does not tear
                    // the survivor here, so there is no death to inject". Nothing can prove the negative
                    // existential the arm names — see ObligationDeclaration's KDoc — but this is the one way
                    // the claim is cheaply false, and refuting it turns the arm into a positive property of
                    // the topology: a departure leaves the survivor live. On a real 2-peer link it reds,
                    // which is what keeps this arm out of the hands of a harness that merely lacks a handle
                    // on its transport (that is a Gap).
                    //
                    // ASSERT THE STIMULUS LANDED FIRST. This conclusion is drawn from an ABSENCE, so a
                    // departure that never happened produces the same green as a topology that survives one
                    // — the vacuity this whole file exists to refuse, one level down (#2568 review). The
                    // roster is the observable: the survivor must actually stop naming the counterpart.
                    val departed = departCounterpart(host, joiner)
                    val leftTheRoster = withTimeoutOrNull(DEVIATION_WINDOW) {
                        host.peers.first { joiner.selfId !in it }
                    }
                    val hostTorn = withTimeoutOrNull(DEVIATION_WINDOW) { host.state.first { it is SeamState.Torn } }
                    assertAll(
                        { assertTrue(departed, DEPARTURE_STIMULUS_NEVER_LANDED) },
                        // Ordering is safe: a survivor that TEARS instead collapses `peers` to { selfId }
                        // (peersCollapseToSelfIdWhenTorn), so the counterpart still leaves the roster and this
                        // arm passes — leaving the tear itself for the assertion below to catch.
                        { assertNotNull(leftTheRoster, DEPARTURE_STIMULUS_NEVER_LANDED) },
                        {
                            assertNull(
                                hostTorn,
                                "NotConstructible says a peer going away cannot tear the survivor here — but " +
                                    "the counterpart's departure latched the survivor Torn, so a mid-session " +
                                    "death IS reachable here and this is a Gap (or Proven), not a by-design " +
                                    "inapplicability",
                            )
                        },
                    )
                }
            }
        }

    // ── (17) the membership-drain declaration is honest ──────────────────────
    //
    // The analog of [midSessionDeathDeclarationIsHonest] for the [injectMembershipDrain] hook.

    @Test
    public fun membershipDrainDeclarationIsHonest(): TestResult =
        runTest {
            connectedPair { host, joiner ->
                when (val declared = membershipDrainDeclaration()) {
                    is ObligationDeclaration.Proven ->
                        assertTrue(
                            injectMembershipDrain(host, joiner),
                            "Proven claims peersDrainWithoutTearOnInjectedMembershipDrain ran — but " +
                                "injectMembershipDrain returned false, so it early-returned and asserted " +
                                "nothing. Override the hook, or declare Gap/NotApplicable.",
                        )

                    is ObligationDeclaration.Gap -> {
                        val injected = injectMembershipDrain(host, joiner)
                        assertAll(
                            { assertTrue(declared.trackingUrl.isNotBlank(), GAP_NEEDS_A_URL) },
                            {
                                assertFalse(
                                    injected,
                                    "this harness CAN inject a membership drain, so it has no gap: declare " +
                                        "Proven, or ContractDiffers if the fabric answers a drain differently " +
                                        "on purpose",
                                )
                            },
                        )
                    }

                    // The hook cross-check applies to every obligation; only the *refutation* is
                    // death-specific (a drain has no universal stimulus the suite can reach for). No
                    // in-tree harness declares either arm here today — this is the shape the next one
                    // meets, and it must not be cheaper than the one above it.
                    is ObligationDeclaration.NotApplicable.ContractDiffers -> {
                        val injected = injectMembershipDrain(host, joiner)
                        assertAll(
                            { assertTrue(declared.reason.isNotBlank(), NOT_APPLICABLE_NEEDS_A_REASON) },
                            {
                                assertTrue(
                                    injected,
                                    "ContractDiffers must DEMONSTRATE the deviation, not assert it: " +
                                        "injectMembershipDrain returned false, so nothing was injected and " +
                                        "nothing was watched",
                                )
                            },
                        )
                    }

                    is ObligationDeclaration.NotApplicable.NotConstructible -> {
                        val injected = injectMembershipDrain(host, joiner)
                        assertAll(
                            { assertTrue(declared.reason.isNotBlank(), NOT_APPLICABLE_NEEDS_A_REASON) },
                            {
                                assertFalse(
                                    injected,
                                    "this harness just injected a membership drain, so the event IS " +
                                        "constructible here: declare Proven, or ContractDiffers",
                                )
                            },
                        )
                    }
                }
            }
        }

    // ── (18) the self-dial declaration is honest ─────────────────────────────
    //
    // The analog of [midSessionDeathDeclarationIsHonest] for the [injectSelfDial] hook — and the
    // weakest of the three, because a self-dial has no universal stimulus the suite can reach for, so
    // there is no cheap refutation to pair with a NotConstructible reason. [selfDialDeclaration]'s
    // KDoc says so.

    @Test
    public fun selfDialDeclarationIsHonest(): TestResult = runTest { runSelfDialDeclarationIsHonest(this) }

    internal suspend fun runSelfDialDeclarationIsHonest(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            when (val declared = selfDialDeclaration()) {
                is ObligationDeclaration.Proven ->
                    assertTrue(
                        injectSelfDial(host, joiner),
                        "Proven claims selfDialIsRejected ran — but injectSelfDial returned false, so it " +
                            "early-returned and asserted nothing. Override the hook, or declare " +
                            "Gap/NotApplicable.",
                    )

                is ObligationDeclaration.Gap -> {
                    val injected = injectSelfDial(host, joiner)
                    assertAll(
                        { assertTrue(declared.trackingUrl.isNotBlank(), GAP_NEEDS_A_URL) },
                        {
                            assertFalse(
                                injected,
                                "this harness CAN inject a self-dial, so it has no gap: declare Proven",
                            )
                        },
                    )
                }

                // Hook cross-check, as everywhere. What is genuinely missing here — and stated at
                // [selfDialDeclaration] rather than papered over — is a refutation: a self-dial has
                // no universal stimulus, so NotConstructible buys the consistency check and the
                // prose toll and nothing more.
                is ObligationDeclaration.NotApplicable.ContractDiffers -> {
                    val injected = injectSelfDial(host, joiner)
                    assertAll(
                        { assertTrue(declared.reason.isNotBlank(), NOT_APPLICABLE_NEEDS_A_REASON) },
                        {
                            assertTrue(
                                injected,
                                "ContractDiffers must DEMONSTRATE the deviation, not assert it: " +
                                    "injectSelfDial returned false, so nothing was injected",
                            )
                        },
                    )
                }

                is ObligationDeclaration.NotApplicable.NotConstructible -> {
                    val injected = injectSelfDial(host, joiner)
                    assertAll(
                        { assertTrue(declared.reason.isNotBlank(), NOT_APPLICABLE_NEEDS_A_REASON) },
                        {
                            assertFalse(
                                injected,
                                "this harness just injected a self-dial, so the event IS constructible " +
                                    "here: declare Proven",
                            )
                        },
                    )
                }
            }
        }

    // ── (19) a published payload budget is a promise, and it is kept at BOTH edges ──
    //
    // Value-selected, not capability-gated: the selector is `maxPayloadBytes` itself. A fabric that
    // reports `null` has made no promise, so there is nothing here to assert — its accountability is
    // [payloadBudgetGap], below. A fabric that reports a number is held to it exactly, on both sides
    // of the edge, because each side catches a different lie: too-large-a-number is caught by the
    // at-budget send, and published-but-unenforced by the over-budget one (#2069).

    /**
     * A payload of **exactly** [Seam.maxPayloadBytes] crosses. Sent with `broadcast` so the
     * obligation does not also depend on [SeamCapabilities.supportsSendTo].
     *
     * This is the edge a fabric gets wrong by publishing a number bigger than its wire really takes
     * — the frame is then refused by the fabric's own machinery, at a limit the caller could not see
     * and did not agree to. `null` means unknown, so a fabric that names nothing skips: it promised
     * nothing to break.
     *
     * **Both ends are checked (#2601), and each reads its OWN published number.** `maxPayloadBytes`
     * is declared on `Seam`, so a role-split fabric publishes it twice, from two implementations, and
     * the two need not agree: a `LinkSeam` joiner forwards its connection's `maxFrameBytes` while a
     * `MeshSeam` host folds every ply's. A joiner whose own number overstates its own wire is
     * invisible to any assertion that sends the *host's* budget, which is what this row did.
     *
     * **The joiner phase gates on `joiner.maxPayloadBytes` separately**, for the same reason the row
     * gates on the host's: a fabric whose joiner names nothing has promised nothing on that end.
     * [payloadBudgetObligationIsTrackedWhenUnpublished] reads the *host*, so an end that publishes
     * nothing would be a **silent skip** — this row's own gating shape, one end over, and #2601's
     * named failure mode. It is measured rather than assumed: a probe reversing the gate (red when
     * the joiner *does* publish) named every harness that reaches these arms — `TcpConformanceTest`
     * (16777215 B), `NwConformanceTest` (jvm and macosArm64), `NwBridgeLoopbackConformanceTest` and
     * `NwLoopbackConformanceTest` (16777216 B) — and the complementary probe (red when the host
     * publishes and the joiner does not) reddened **nothing**, so no in-tree fabric is asymmetric and
     * no joiner arm is silently skipped. Widening the accountability hook to both ends is its own
     * change; asserting symmetry here would make this row depend on a contract claim `Seam` does not
     * make, which is the prescription #2601's terminal-state slice refused.
     *
     * **Where the joiner arm can fail.** Nothing in a fixture carries a frame — the at-budget payload
     * has to traverse the joiner's own outbound framing, which is where a fabric truncates, splits, or
     * refuses at a ceiling one byte below the one it published. On a harness whose two ends share one
     * in-process backend both directions run the same code and the arm is weak ([joinerRosterOrigin]
     * records that shape); every harness that actually reaches these arms is real-IO — a TCP socket
     * or Network.framework, role-split or loopback — so the joiner's write path is its own.
     */
    @Test
    public fun payloadOfExactlyTheBudgetIsCarried(): TestResult =
        runTest { runPayloadOfExactlyTheBudgetIsCarried(this) }

    internal suspend fun runPayloadOfExactlyTheBudgetIsCarried(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            val budget = host.maxPayloadBytes ?: return@connectedPair
            val atBudget = ByteArray(budget) { (it % PAYLOAD_FILL_MODULUS).toByte() }
            val received = async { joiner.incoming.first() }

            host.broadcast(atBudget)

            // Unbounded, like every other delivery obligation here: `runTest`'s own ceiling is the
            // backstop. An inner `withTimeout` would be measured in VIRTUAL time, which a real-IO
            // fabric does not advance — the clock jumps the whole bound while the socket is still
            // carrying the frame, and the obligation fails on a fabric that was working fine.
            val swatch = received.await()

            // ── the joiner half (#2601) ──
            //
            // Started only after the forward direction has settled, so each direction gets its own
            // trajectory — the sequencing the three delivery rows adopted. The host's collector drops
            // this harness's declared join-handshake frames first: a hub that admits a connection on
            // its first frame has one sitting at the head of `incoming`, and reading it as the payload
            // is the measurement bug wearing a defect's clothes that #2601's delivery slice hit.
            val joinerBudget = joiner.maxPayloadBytes
            val joinerAtBudget = ByteArray(joinerBudget ?: 0) { (it % PAYLOAD_FILL_MODULUS).toByte() }
            val receivedByHost = if (joinerBudget == null) {
                null
            } else {
                val collector = async { host.incoming.drop(joinHandshakeFramesAtHost()).first() }
                joiner.broadcast(joinerAtBudget)
                collector.await()
            }

            assertAll(
                {
                    assertEquals(
                        budget,
                        swatch.payloadSize,
                        "a payload of exactly maxPayloadBytes ($budget B) must cross whole — the " +
                            "number is a promise, not a hint",
                    )
                },
                {
                    // The fill is non-uniform, so a truncate-and-zero-pad cannot pass the size
                    // check above by accident: the last byte is the one such a fabric loses.
                    assertEquals(
                        atBudget[budget - 1],
                        swatch.byteAt(budget - 1),
                        "the payload's last byte must survive, not be zero-padded back to length",
                    )
                },
                {
                    if (joinerBudget != null) {
                        assertEquals(
                            joinerBudget,
                            receivedByHost?.payloadSize,
                            "a payload of exactly the JOINER's own maxPayloadBytes ($joinerBudget B) " +
                                "must cross whole to the host too (#2601) — a role-split fabric ships " +
                                "a different Seam on each end, each publishing its own number, and the " +
                                "host's promise says nothing about the joiner's",
                        )
                    }
                },
                {
                    if (joinerBudget != null) {
                        // Bounds-guarded rather than indexed blind: a truncating joiner is exactly the
                        // defect this arm names, and an IndexOutOfBounds out of the arm would become
                        // `assertAll`'s *primary* throwable, replacing every named failure with a
                        // stack trace. `null` reads as "the last byte never arrived".
                        assertEquals(
                            joinerAtBudget[joinerBudget - 1],
                            receivedByHost?.takeIf { it.payloadSize >= joinerBudget }?.byteAt(joinerBudget - 1),
                            "the JOINER's at-budget payload must keep its last byte too (#2601), not " +
                                "be truncated and zero-padded back to length",
                        )
                    }
                },
            )
        }

    /**
     * A payload **one byte over** the budget is refused by the seam with
     * [us.tractat.kuilt.core.PayloadTooLarge], not leaked as the fabric's own frame error.
     *
     * The distinction is the whole point of publishing a budget: [PayloadTooLarge] names the number
     * the caller should have respected, whereas a fabric-level error names a limit the caller had no
     * way to read — and, in the two in-tree fabric seams before #2069, arrived only *after* the send
     * had reported success, having torn the seam down or evicted a healthy peer on the way.
     *
     * Gated on [SeamCapabilities.supportsSendTo]: `broadcast` is best-effort and *drops* an
     * over-budget payload by contract, so only the addressed send has a refusal to observe.
     *
     * **Both ends are checked (#2601), each against its OWN published number**, for the reason
     * [payloadOfExactlyTheBudgetIsCarried] gives: `maxPayloadBytes` is a `Seam` member, so a
     * role-split fabric publishes it from two implementations and enforces it in two places.
     *
     * **Where the joiner arm can fail, and why it is the sharper half.** The failure this row exists
     * to forbid is *published but unenforced*: the send returns success and the frame dies later in
     * the write loop, which cannot tell an oversize frame from a dead wire and tears the whole
     * session down — the shape `LinkSeam`'s own comment records. `LinkSeam` is the **joiner** on
     * every role-split harness here, so the guard whose absence is most destructive is the one this
     * row never asserted. Nothing in a fixture supplies a refusal; it is the joiner's own
     * `oversizeOrNull` check, ahead of its enqueue.
     */
    @Test
    public fun overBudgetAddressedSendIsRefusedNotLeaked(): TestResult =
        runTest { runOverBudgetAddressedSendIsRefused(this) }

    internal suspend fun runOverBudgetAddressedSendIsRefused(scope: TestScope): Unit =
        scope.connectedPair { host, joiner ->
            val budget = host.maxPayloadBytes ?: return@connectedPair
            if (!capabilities().supportsSendTo) return@connectedPair
            // A budget at Int.MAX_VALUE has no representable "one byte over" to test.
            if (budget == Int.MAX_VALUE) return@connectedPair

            // Captured rather than wrapped in `assertFailsWith` so the joiner arm can be batched
            // alongside — the reason `runSendToSelfIsRefused` gives. A send that *completes* reads as
            // `null` ("no exception — the send was accepted"), which is precisely the
            // published-but-unenforced failure this row names, rather than as a type mismatch.
            val hostRefusal = failureOf { host.sendTo(joiner.selfId, ByteArray(budget + 1)) }

            // ── the joiner half (#2601) ──
            val joinerBudget = joiner.maxPayloadBytes?.takeIf { it != Int.MAX_VALUE }
            val joinerRefusal = joinerBudget?.let {
                failureOf { joiner.sendTo(host.selfId, ByteArray(it + 1)) }
            }

            assertAll(
                {
                    assertIs<PayloadTooLarge>(
                        hostRefusal,
                        "a seam that publishes maxPayloadBytes ($budget B) must refuse one byte more " +
                            "with PayloadTooLarge, not let its fabric's own frame error out. Got: " +
                            "${hostRefusal ?: "no exception — the send was accepted"}",
                    )
                },
                {
                    assertEquals(
                        budget,
                        (hostRefusal as? PayloadTooLarge)?.budgetBytes,
                        "the refusal must name the same budget the seam publishes",
                    )
                },
                {
                    if (joinerBudget != null) {
                        assertIs<PayloadTooLarge>(
                            joinerRefusal,
                            "the JOINER must refuse one byte over its OWN maxPayloadBytes " +
                                "($joinerBudget B) with PayloadTooLarge too (#2601) — a joiner that " +
                                "accepts the send loses the frame later in its write loop, which " +
                                "cannot tell an oversize frame from a dead wire and tears the whole " +
                                "session down. Got: " +
                                "${joinerRefusal ?: "no exception — the send was accepted"}",
                        )
                    }
                },
                {
                    if (joinerBudget != null) {
                        assertEquals(
                            joinerBudget,
                            (joinerRefusal as? PayloadTooLarge)?.budgetBytes,
                            "the JOINER's refusal must name the budget the JOINER publishes (#2601), " +
                                "not the host's — a caller on the joining device can only read its " +
                                "own seam's number",
                        )
                    }
                },
            )
        }

    // ── (21) a peer id chosen through the rendezvous is the one the far side sees ──
    //
    // `Rendezvous.selfId` lets one loom weave each session as its own identity (#3954): a device
    // joining one room as two personas must not show the same peer id in both. The near end's
    // `selfId` alone proves little, since a loom can echo the value it was handed and put its own on
    // the wire. So the far end is the witness: each side must list the other's CHOSEN id in its
    // roster and attribute the other's broadcast to it.
    //
    // Honest limit, as in [broadcastFromHostDeliversToJoinedPeer]: the awaits are unbounded, so a
    // loom that keeps its own id on the wire wedges to `runTest`'s backstop rather than failing a
    // named assertion. The selfId arms are checked first, and fail by name.
    //
    // A declared gap still weaves, and binds the other way, as [payloadBudgetGap] does: a harness
    // whose two ends already present their chosen ids has outgrown its gap and fails until it
    // clears it, so the gap cannot outlive the migration that needs it. That reverse arm reads only
    // the near ends' `selfId`, so clearing the gap is what puts the far-end checks on the fabric.

    internal suspend fun runChosenSelfIdIsHonoured(scope: TestScope) {
        val gap = chosenSelfIdGap()
        scope.wovenPair(
            Rendezvous.New(Pattern("host"), ChosenHostId(CHOSEN_HOST_ID, ChosenHostId.OldClients.TellNothing)),
            Rendezvous.Existing(joinTag(CHOSEN_HOST_ID), selfId = CHOSEN_JOINER_ID),
        ) { host, joiner ->
            if (gap != null) {
                assertAll(
                    { assertFalse(gap.isBlank(), GAP_NEEDS_A_URL) },
                    {
                        assertFalse(
                            host.selfId == CHOSEN_HOST_ID && joiner.selfId == CHOSEN_JOINER_ID,
                            "both ends present the ids their rendezvous chose, so this harness has outgrown " +
                                "its gap: delete its chosenSelfIdGap() override and let the far-end checks run",
                        )
                    },
                )
                return@wovenPair
            }
            assertAll(
                { assertEquals(CHOSEN_HOST_ID, host.selfId, "the host must present the id its rendezvous chose") },
                { assertEquals(CHOSEN_JOINER_ID, joiner.selfId, "the joiner must present the id its rendezvous chose") },
            )
            host.peers.first { CHOSEN_JOINER_ID in it }
            joiner.peers.first { CHOSEN_HOST_ID in it }

            val atJoiner = async { joiner.incoming.take(1).toList() }
            host.broadcast(byteArrayOf(1))
            val joinerFrames = atJoiner.await()
            val atHost = async { host.incoming.drop(joinHandshakeFramesAtHost()).take(1).toList() }
            joiner.broadcast(byteArrayOf(2))
            val hostFrames = atHost.await()

            assertAll(
                {
                    assertEquals(
                        CHOSEN_HOST_ID,
                        joinerFrames.firstOrNull()?.sender,
                        "the joiner must see the host's broadcast as sent by the host's chosen id",
                    )
                },
                {
                    assertEquals(
                        CHOSEN_JOINER_ID,
                        hostFrames.firstOrNull()?.sender,
                        "the host must see the joiner's broadcast as sent by the joiner's chosen id",
                    )
                },
            )
        }
    }

    @Test
    public fun chosenSelfIdIsHonouredAtBothEnds(): TestResult =
        runTest { runChosenSelfIdIsHonoured(this) }

    // ── (20) an unpublished payload budget must be declared, not silently absent ──
    //
    // The accountability analog of [midSessionDeathObligationIsTrackedWhenUnproven], and the reason
    // the two obligations above may skip. It binds in BOTH directions, which is what stops the gap
    // from becoming a way to opt out: a fabric that publishes nothing must name a tracking URL, and
    // a fabric that publishes a number must NOT — so a gap left in place while a budget appears
    // fails here rather than quietly excusing a fabric already under obligation.

    @Test
    public fun payloadBudgetObligationIsTrackedWhenUnpublished(): TestResult =
        runTest {
            connectedPair { host, _ ->
                if (host.maxPayloadBytes == null) {
                    assertFalse(
                        payloadBudgetGap().isNullOrBlank(),
                        "a fabric that names no frame ceiling must be declared: override " +
                            "payloadBudgetGap() with a tracking URL, or publish Seam.maxPayloadBytes",
                    )
                } else {
                    assertTrue(
                        payloadBudgetGap().isNullOrBlank(),
                        "this fabric publishes maxPayloadBytes (${host.maxPayloadBytes}), so it is " +
                            "under obligation, not tracked as a gap: override payloadBudgetGap() to null",
                    )
                }
            }
        }

    private companion object {
        /** The ids [runChosenSelfIdIsHonoured] chooses: neither is any loom's own default. */
        val CHOSEN_HOST_ID = PeerId("kp-chosen-host")
        val CHOSEN_JOINER_ID = PeerId("kp-chosen-joiner")

        /** Non-uniform fill for the at-budget payload, so a truncation cannot pass as a zero-fill. */
        const val PAYLOAD_FILL_MODULUS = 251

        /**
         * Offset for the joiner→host frames in `runIncomingPreservesSendOrder`, so the two
         * directions' payloads cannot be confused: a frame that leaked across directions reads as
         * `0` where `100` was expected instead of arriving at the index it was sent for.
         */
        const val REVERSE_ORDER_BASE = 100

        /**
         * How long a by-design declaration's **negative** observation waits before concluding the
         * deviation is real ("no `Torn` arrived").
         *
         * Bounded rather than instantaneous so an in-process fabric's dispatched continuations all get
         * to run first — which is what makes the check strong under `runTest`'s virtual clock, where
         * everything eligible executes before the bound expires. It is correspondingly **weaker on a
         * real-IO harness**, whose seams run on a wall clock the virtual bound races past;
         * [ObligationDeclaration]'s KDoc states that limit, and the two `kuilt-nw` loopback harnesses
         * repeat it at their own declarations. There is no wall-clock alternative here: this runs
         * inside `runTest`, and a real `delay` would only make every in-process harness slower without
         * making any of them stricter.
         */
        val DEVIATION_WINDOW = 2.seconds

        /** Shared tail of both [ObligationDeclaration.NotApplicable.ContractDiffers] deviation failures. */
        const val CONTRACT_DOES_NOT_DIFFER =
            "which is exactly what the obligation requires, so the contract does NOT differ here. " +
                "Either the fabric regressed into satisfying it (for kuilt-nw that means tear-on-peer-loss " +
                "is back and #1513's redial is broken), or this harness should declare Proven"

        /** The toll an [ObligationDeclaration.Gap] pays — same shape [everyFalseCapabilityDeclaresAGap] charges. */
        const val GAP_NEEDS_A_URL =
            "a Gap must carry a non-blank tracking URL — a blank one is a silent skip wearing a declaration"

        /**
         * The prose toll every [ObligationDeclaration.NotApplicable] arm pays, and the only thing
         * standing between a by-design declaration and a silent opt-out on the two obligations that
         * have no refutation to pair with it. Same shape as [JoinerRosterOrigin]'s: a sentence naming
         * a mechanism a reviewer can go and read, not a conclusion asserted.
         */
        /** More frames than `LinkSeam`'s outbox holds, so a tail is still queued when the last send returns. */
        const val FLUSH_BURST = 600

        /** Virtual time for everything runnable to run. Only a virtual-time harness feels it. */
        val FLUSH_SETTLE = 1.seconds

        /** A slow consumer sends one frame of its own for this many it reads. */
        const val FLUSH_PEER_TRAFFIC_EVERY = 8

        val FLUSH_PEER_TRAFFIC = "peer-traffic".encodeToByteArray()

        /** A hold nothing reached proves nothing: "the flush waited" would pass by absence. */
        const val FLUSH_RIG_DID_NOT_FIRE =
            "rig: exactly one send should be stuck at the hold. If not, this harness's SendHold is not on " +
                "the path the seam writes through, or it is not running on virtual time"

        const val NOT_APPLICABLE_NEEDS_A_REASON =
            "a by-design NotApplicable declaration must say WHY in non-blank prose — what the fabric " +
                "does instead, or what makes the event unconstructible here. A bare arm is the silent " +
                "opt-out this vocabulary exists to refuse (#2568)"

        /**
         * Why a [ObligationDeclaration.NotApplicable.NotConstructible] refutation that could not make
         * the counterpart depart must red rather than pass.
         *
         * This is the finding that nearly shipped inside the very PR built to prevent it (#2568
         * review). The refutation concludes from the ABSENCE of a tear — so if the departure stimulus
         * never lands, the survivor stays live because nothing happened, and the arm is green by
         * absence. `MuxServerLoomConformanceTest` is the real instance: the joiner it hands back is a
         * `NamedMux` channel view, and a per-channel close is a local unsubscribe with no wire
         * representation — it ends that view and the base connection carries on, so no peer departs at
         * all (#2665). A rig that cannot be seen to fire is exactly what [dropBothEnds] and
         * `FakeNwRadio.dropAllLinks` assert against one level down; this is the same assertion for
         * this one.
         */
        const val DEPARTURE_STIMULUS_NEVER_LANDED =
            "the refutation's stimulus never landed: departCounterpart did not remove the counterpart " +
                "from the survivor's roster, so the no-tear assertion below would be green by ABSENCE " +
                "rather than by topology. Override departCounterpart with the stimulus this harness's " +
                "own reason names, or declare Gap — a harness whose counterpart cannot be made to " +
                "depart cannot refute NotConstructible (#2568)"
    }
}
