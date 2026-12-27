package us.tractat.kuilt.websocket

import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.util.AttributeKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.identity.DeviceProof
import us.tractat.kuilt.identity.DeviceProofGate
import us.tractat.kuilt.identity.DeviceProofVerdict
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantPresenter
import us.tractat.kuilt.identity.GrantVerdict
import us.tractat.kuilt.identity.PersonaStatement
import us.tractat.kuilt.identity.PersonaVerdict
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PASS_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PROOF_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.WIRE_BASE64
import kotlin.time.Clock
import kotlin.time.Duration

/**
 * The server half of a [DeviceProofDialer]: a device proving its key on a plain HTTP request or a
 * WebSocket upgrade, which carries nothing but its URL.
 *
 * A server mounts the nonce route with [deviceProofNonce], checks a request with
 * [ApplicationCall.deviceProof], and attests a hub link with [principal], all over one
 * [DeviceProofGate]. One gate means the route serves the very nonces the check accepts. A hub that
 * proves personas takes the session-aware [principal], which reads the graph a persona device sends
 * in its first frame; the request-only one leaves such a device's link unattested.
 */
public object KtorDeviceProof {
    /**
     * Where [deviceProofNonce] serves nonces by default, at the root of the origin the device dials.
     * A device fetching a nonce for a dial to `wss://boards.example/board` fetches
     * `https://boards.example/kuilt-nonce`.
     */
    public const val NONCE_PATH: String = "/kuilt-nonce"

    /**
     * A `principalExtractor` for [KtorConnectionSource], [KtorServerLoom] or [KtorRoomHost] that
     * attests a link with the key its upgrade proved, for a device dialling as itself.
     *
     * It answers `Principal(key.value)` for a [DeviceProofVerdict.Proven] key whose pass is
     * [GrantVerdict.Valid], a device this server knows. For any other proven key, one with no pass,
     * or with a revoked, expired or another server's pass, it asks [newcomer], and answers the
     * principal only when [newcomer] admits the key. Every refused proof, and an upgrade carrying no
     * proof at all, gets `null`: no attestation.
     *
     * **A proof that claims a persona gets `null` too.** Proving a persona takes the graph the device
     * sends in its first frame, which this extractor, reading only the request, never sees; attesting
     * the bare key instead would let the link pass as the device the persona's holder chose not to
     * dial as. A hub that proves personas uses the session-aware [principal] instead, with a
     * `graphFrameTimeout`, on [KtorConnectionSource]'s session-aware constructor.
     *
     * [newcomer] answers admit or refuse, and promises no pass: a hub link has no `Welcome` to carry
     * one back, and a browser cannot read an upgrade's response headers. An app that lets in only
     * devices it knows answers `{ false }`.
     *
     * Revocation is read once, at the call's first read of its proof with this [gate] and [clock].
     * That is this extractor's own read, unless the app's gate called [deviceProof] before it. An app
     * whose gate reads the proof and then waits before upgrading does not hear a revocation that
     * lands in the wait. A link that is up when its key is revoked stays up; closing it is the app's
     * call.
     *
     * @param gate the server's gate; pass its `revocations` the same list its rooms use
     *   (`HostAdmission.revocations`).
     * @param newcomer decides a proven key this server does not know. Called only for a
     *   [DeviceProofVerdict.Proven] key whose pass is not [GrantVerdict.Valid].
     * @param clock the wall clock a pass is checked against; [Clock.System] unless a test drives it.
     */
    public fun principal(
        gate: DeviceProofGate,
        newcomer: suspend (DidKey) -> Boolean,
        clock: Clock = Clock.System,
    ): suspend (ApplicationCall) -> Principal? = { call ->
        when (val verdict = call.deviceProof(gate, clock)) {
            is DeviceProofVerdict.Proven ->
                verdict.key
                    .takeIf { verdict.claimed == null }
                    ?.takeIf { verdict.pass == GrantVerdict.Valid || newcomer(it) }
                    ?.let { Principal(it.value) }
            else -> null
        }
    }

    /**
     * The session-aware accept for [KtorConnectionSource] that attests a link with the key its
     * upgrade proved and, for a device dialling as a persona, the persona it proved it speaks for:
     * the principal [HubPrincipal.of] writes for a [GrantPresenter].
     *
     * A device that dialled as itself is decided as the request-only [principal] decides it, and
     * nothing is read from its link. A device whose proof claims a persona sends the persona's
     * statements in its first frame after the upgrade, always, an empty list when it knows the server
     * holds the persona already. This accept reads that one frame, waiting at most
     * [graphFrameTimeout], and has the gate judge the claim on it ([DeviceProofGate.judgePersona]),
     * re-reading [clock] once the frame is in hand, so a pass that ran out during the wait is judged
     * run out. It answers:
     *
     * - [HubLinkAcceptance.Unattested] for an upgrade with no proof, a refused proof that claims no
     *   persona, or a proven device [newcomer] refuses, as the request-only [principal] answers `null`.
     * - [HubLinkAcceptance.Close] with [HubCloseCode.PersonaUnproven] for a refused proof that
     *   decodes and claims a persona (a spent or expired nonce, a clock out of step), with nothing
     *   read from the link, so the dialer hears its persona was not proven instead of the mesh
     *   dropping its graph frame; with [HubCloseCode.Busy] for such a proof refused
     *   [DeviceProofVerdict.Overloaded], or a link whose frame came but was not taken up for
     *   judgement in time, since neither judged anything of the device; with
     *   [HubCloseCode.GraphTimeout] when no frame came in time; [HubCloseCode.GraphMalformed] when the link closed first or
     *   its frame is not a canonical graph frame; [HubCloseCode.GraphTooLarge] when the statements in
     *   the frame come to more than [DeviceProofGate.MAX_PRESENTED_BYTES], read before any statement
     *   is; and [HubCloseCode.PersonaUnproven] when the graph does not hold the key valid for the
     *   persona.
     * - [HubLinkAcceptance.Attest] with `HubPrincipal.of(GrantPresenter.PersonaKey(key, persona))`
     *   for a proven persona whose pass is [GrantVerdict.Valid] judged as the persona's device, or
     *   that [newcomer] admits; with `HubPrincipal.of(GrantPresenter.Key(key))`, the same
     *   `Principal(key.value)` the request-only form answers, for a device dialling as itself.
     *
     * **A frame past [PersonaGraphFrame.MAX_FRAME_BYTES] never reaches this accept.** On
     * [KtorConnectionSource] the session's own frame limit is that bound while the link is decided,
     * so Ktor refuses a longer frame from its header, closing the link with 1009 before buffering
     * any of it, and the host's limit is back before the mesh reads the link. That bounds what one
     * link makes the hub hold. It does not bound a frame whose header Ktor read before the session's
     * handler began; only the host's own WebSockets `maxFrameSize` covers that, and every frame the
     * mesh reads after.
     *
     * **[judgements] bounds the CPU a stranger can spend.** Judging a persona the gate holds no
     * graph of checks the presented inception's signature against every proposer it could name,
     * about a thousand signature checks in a graph at [DeviceProofGate.MAX_PRESENTED_BYTES], and a
     * self-minted key can present such a graph on every link. A link takes one permit to be judged
     * and gives it back before [newcomer] is asked. Its wait for the permit counts against
     * [graphFrameTimeout]: one deadline from the upgrade covers the frame and the permit, and a link
     * still waiting for a permit when it passes is closed [HubCloseCode.Busy].
     *
     * A statement in the frame this build cannot decode is left out of the judgement, not refused:
     * it may be news the gate need not read.
     *
     * The persona is proved for this link when its frame is judged; a revocation heard later leaves
     * the link up. `ProtocolVersion` gates nothing here: a hub link speaks no room admission
     * protocol, and the only version on it is the mesh wire's own.
     *
     * @param gate the server's gate; its `personas` are the graphs a persona is judged against.
     * @param newcomer decides a proven device this server does not know: a [GrantPresenter.Key] for a
     *   device dialling as itself, a [GrantPresenter.PersonaKey] for one proven a persona's device.
     * @param graphFrameTimeout how long a persona device's link may take to send its graph frame and
     *   have it taken up for judgement. Required, and positive and finite: a link that sends nothing
     *   would otherwise hold its upgrade for as long as it stays up.
     * @param judgements the permits for judging a persona, one per link being judged at once. Share
     *   one across every source of this hub; its permit count is how many judgements run at once.
     * @param clock the wall clock a pass is checked against; [Clock.System] unless a test drives it.
     * @throws IllegalArgumentException when [graphFrameTimeout] is not positive and finite.
     */
    public fun principal(
        gate: DeviceProofGate,
        newcomer: suspend (GrantPresenter) -> Boolean,
        graphFrameTimeout: Duration,
        judgements: Semaphore,
        clock: Clock = Clock.System,
    ): suspend (ApplicationCall, HubFirstFrame) -> HubLinkAcceptance {
        require(graphFrameTimeout.isPositive() && graphFrameTimeout.isFinite()) {
            "graphFrameTimeout must be positive and finite, was $graphFrameTimeout"
        }
        val persona = PersonaAccept(gate, newcomer, graphFrameTimeout, judgements, clock)
        return { call, firstFrame ->
            when (val verdict = call.deviceProof(gate, clock)) {
                is DeviceProofVerdict.Proven -> when (verdict.claimed) {
                    null -> admitted(GrantPresenter.Key(verdict.key), verdict.pass, newcomer)
                    else -> persona.accept(verdict, firstFrame)
                }
                null -> HubLinkAcceptance.Unattested
                else -> when {
                    !call.proofClaimsAPersona() -> HubLinkAcceptance.Unattested
                    verdict == DeviceProofVerdict.Overloaded -> close(HubCloseCode.Busy)
                    else -> close(HubCloseCode.PersonaUnproven)
                }
            }
        }
    }

    /** Reads, bounds and judges a proven persona claim, for the session-aware [principal]. */
    private class PersonaAccept(
        private val gate: DeviceProofGate,
        private val newcomer: suspend (GrantPresenter) -> Boolean,
        private val graphFrameTimeout: Duration,
        private val judgements: Semaphore,
        private val clock: Clock,
    ) {
        suspend fun accept(proven: DeviceProofVerdict.Proven, firstFrame: HubFirstFrame): HubLinkAcceptance {
            // Set inside the timed block, read after it: a timeout that lands after `acquire` returned
            // still finds the permit here, so it is given back rather than leaked.
            var permitted = false
            // Set once the frame is read and the link is waiting on a permit, so a timeout there is the
            // hub's busyness, not the link's silence.
            var waitingForAPermit = false
            val judged = try {
                val step = withTimeoutOrNull(graphFrameTimeout) {
                    readThenTakeAPermit(firstFrame, onFrame = { waitingForAPermit = true }, onPermit = { permitted = true })
                }
                when (step) {
                    null -> return close(if (waitingForAPermit) HubCloseCode.Busy else HubCloseCode.GraphTimeout)
                    is Step.Refuse -> return close(step.code)
                    is Step.Judge -> gate.judgePersona(proven, step.presented, clock.now().toEpochMilliseconds())
                }
            } finally {
                if (permitted) judgements.release()
            }
            return when (judged) {
                is PersonaVerdict.Proven -> admitted(GrantPresenter.PersonaKey(judged.key, judged.persona), judged.pass, newcomer)
                is PersonaVerdict.Unproven -> close(HubCloseCode.PersonaUnproven)
                PersonaVerdict.TooLarge -> close(HubCloseCode.GraphTooLarge)
            }
        }

        /** The frame read, bounded and decoded, then a permit to judge it, or the refusal it earned first. */
        private suspend fun readThenTakeAPermit(firstFrame: HubFirstFrame, onFrame: () -> Unit, onPermit: () -> Unit): Step {
            val frame = firstFrame.read() ?: return Step.Refuse(HubCloseCode.GraphMalformed)
            if (frame.size > PersonaGraphFrame.MAX_FRAME_BYTES) return Step.Refuse(HubCloseCode.GraphTooLarge)
            val wires = PersonaGraphFrame.decode(frame) ?: return Step.Refuse(HubCloseCode.GraphMalformed)
            if (wires.sumOf { it.size.toLong() } > DeviceProofGate.MAX_PRESENTED_BYTES) return Step.Refuse(HubCloseCode.GraphTooLarge)
            val presented = wires.mapNotNull(PersonaStatement::decode)
            onFrame()
            judgements.acquire()
            onPermit()
            return Step.Judge(presented)
        }

        private sealed interface Step {
            class Refuse(val code: HubCloseCode) : Step

            class Judge(val presented: List<PersonaStatement>) : Step
        }
    }

    /** Whether this call's one proof decodes and names a persona, whatever the gate made of it. */
    private fun ApplicationCall.proofClaimsAPersona(): Boolean =
        request.queryParameters.getAll(PROOF_QUERY_PARAM)
            ?.singleOrNull()
            ?.let(::decodeWire)
            ?.let(DeviceProof::decode)
            ?.persona != null

    private suspend fun admitted(presenter: GrantPresenter, pass: GrantVerdict?, newcomer: suspend (GrantPresenter) -> Boolean): HubLinkAcceptance =
        if (pass == GrantVerdict.Valid || newcomer(presenter)) HubLinkAcceptance.Attest(HubPrincipal.of(presenter)) else HubLinkAcceptance.Unattested

    private fun close(code: HubCloseCode): HubLinkAcceptance = HubLinkAcceptance.Close(code)
}

/**
 * Mounts the nonce route a [DeviceProofDialer] fetches from: a `GET` at [path] answering a fresh
 * nonce from [gate], as `text/plain` base64url without padding, with `Cache-Control: no-store`.
 *
 * It needs no credential and answers nothing else: no host key, no audience. Issuing keeps no
 * state, so a flood of fetches costs the server bandwidth and nothing more.
 *
 * Mount it on every origin the gate answers on, and give it the same [gate] that checks the
 * proofs: a nonce from any other gate is [DeviceProofVerdict.UnknownNonce] there.
 */
public fun Route.deviceProofNonce(gate: DeviceProofGate, path: String = KtorDeviceProof.NONCE_PATH) {
    get(path) {
        call.response.header(HttpHeaders.CacheControl, CacheControl.NoStore(null).toString())
        call.respondText(WIRE_BASE64.encode(gate.issueNonce()), ContentType.Text.Plain)
    }
}

/**
 * The [gate]'s verdict on the device proof this call carries in its `kuilt-proof` query parameter,
 * with the pass in `kuilt-pass`, if any; or `null` when the call carries no proof, so the app can
 * look for another credential.
 *
 * The proof is checked for the path this call was made on, with no query. A verdict other than
 * [DeviceProofVerdict.Proven] means the call carries no proven key; [refusalStatus] is the status a
 * plain request answers with then.
 *
 * **Every read of one call gives the first verdict** (#4223). So an app's own gate may read the proof
 * before the upgrade, and [KtorDeviceProof.principal] read it again to attest the link. Reads that
 * overlap agree too: the later one waits for the first. The verdict is the first read's in full, its
 * pass included, so a pass that is revoked or runs out while the call lasts does not change it.
 *
 * **It is one call's verdict, for one question.** A [DeviceProofVerdict.Proven] key spends its nonce,
 * so the same query on another call is [DeviceProofVerdict.Replayed]. A read of this call with another
 * [gate] or [clock], or after the call's path is rewritten, asks something the first verdict does not
 * say, so it is judged afresh. Once the nonce is spent such a read is never
 * [DeviceProofVerdict.Proven]: it is [DeviceProofVerdict.Replayed], or the refusal of an earlier check,
 * such as [DeviceProofVerdict.WrongAudience]. Give every reader of a call the same gate and clock.
 *
 * **A first read that does not finish leaves no verdict.** When it is cancelled, or throws, after it
 * has spent the nonce, later reads of the call are [DeviceProofVerdict.Replayed]. They are refused,
 * never let in, and the device dials again with a fresh proof.
 *
 * **A pass that does not decode is [DeviceProofVerdict.Malformed]**, not a missing one. Reading it
 * as absent would let the request through as a newcomer with a credential it presented that nobody
 * checked. So is a proof or pass that is not base64url without padding, and a parameter given
 * twice. None of these spends the nonce.
 *
 * @param clock the wall clock a pass is checked against; [Clock.System] unless a test drives it.
 */
public suspend fun ApplicationCall.deviceProof(gate: DeviceProofGate, clock: Clock = Clock.System): DeviceProofVerdict? {
    // Ktor's call attributes are a plain HashMap, and `request.path()` reads them too, so two reads of
    // one call on two threads take turns here. Nothing inside suspends.
    val (verdicts, question) = synchronized(attributes) {
        val query = request.queryParameters
        val proofs = query.getAll(PROOF_QUERY_PARAM) ?: return null
        val passes = query.getAll(PASS_QUERY_PARAM).orEmpty()
        attributes.computeIfAbsent(PROOF_VERDICTS, ::ProofVerdicts) to ProofQuestion(gate, clock, proofs, passes, request.path())
    }
    return verdicts.on(question)
}

private val PROOF_VERDICTS = AttributeKey<ProofVerdicts>("kuilt-device-proof-verdicts")

/**
 * The first verdict on each question asked of one call's proof, kept in the call's attributes.
 *
 * The lock is held while a question is judged, so a read that overlaps the first waits for its
 * verdict rather than finding the nonce spent. A first read that is cancelled or throws after the
 * spend leaves no verdict, and the next read is [DeviceProofVerdict.Replayed]: refused, never let in.
 */
private class ProofVerdicts {
    private val lock = Mutex()
    private val first = mutableMapOf<ProofQuestion, DeviceProofVerdict>()

    suspend fun on(question: ProofQuestion): DeviceProofVerdict = lock.withLock { first.getOrPut(question) { question.judge() } }
}

/** Everything a verdict depends on, so a kept verdict can answer no other question. */
private data class ProofQuestion(
    val gate: DeviceProofGate,
    val clock: Clock,
    val proofs: List<String>,
    val passes: List<String>,
    val path: String,
) {
    suspend fun judge(): DeviceProofVerdict {
        if (proofs.size != 1 || passes.size > 1) return DeviceProofVerdict.Malformed
        val proof = decodeWire(proofs.single()) ?: return DeviceProofVerdict.Malformed
        val pass = when (val written = passes.singleOrNull()) {
            null -> null
            else -> decodeWire(written)?.let(Grant::decode) ?: return DeviceProofVerdict.Malformed
        }
        return gate.verify(proof, pass, path, clock.now().toEpochMilliseconds())
    }
}

/**
 * The status a plain HTTP request refused with this verdict answers: 400 for
 * [DeviceProofVerdict.Malformed], 503 for [DeviceProofVerdict.Overloaded], 401 for every other
 * refusal. `null` for [DeviceProofVerdict.Proven], whose answer is the app's.
 */
public val DeviceProofVerdict.refusalStatus: HttpStatusCode?
    get() = when (this) {
        is DeviceProofVerdict.Proven -> null
        DeviceProofVerdict.Malformed -> HttpStatusCode.BadRequest
        DeviceProofVerdict.Overloaded -> HttpStatusCode.ServiceUnavailable
        DeviceProofVerdict.WrongAudience,
        DeviceProofVerdict.UnknownNonce,
        DeviceProofVerdict.ExpiredNonce,
        DeviceProofVerdict.BadSignature,
        DeviceProofVerdict.Replayed,
        -> HttpStatusCode.Unauthorized
    }

/** [written] read as base64url without padding, or `null` when it is not. */
private fun decodeWire(written: String): ByteArray? =
    try {
        WIRE_BASE64.decode(written)
    } catch (_: IllegalArgumentException) {
        null
    }
