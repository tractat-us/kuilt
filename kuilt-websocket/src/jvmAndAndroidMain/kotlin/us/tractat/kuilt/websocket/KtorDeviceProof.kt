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
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.identity.DeviceProofGate
import us.tractat.kuilt.identity.DeviceProofVerdict
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.Grant
import us.tractat.kuilt.identity.GrantVerdict
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PASS_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.PROOF_QUERY_PARAM
import us.tractat.kuilt.websocket.DeviceProofDialer.Companion.WIRE_BASE64
import kotlin.time.Clock

/**
 * The server half of a [DeviceProofDialer]: a device proving its key on a plain HTTP request or a
 * WebSocket upgrade, which carries nothing but its URL.
 *
 * A server mounts the nonce route with [deviceProofNonce], checks a request with
 * [ApplicationCall.deviceProof], and attests a hub link with [principal], all over one
 * [DeviceProofGate]. One gate means the route serves the very nonces the check accepts.
 *
 * @sample us.tractat.kuilt.websocket.sampleKtorDeviceProof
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
     * attests a link with the key its upgrade proved.
     *
     * It answers `Principal(key.value)` for a [DeviceProofVerdict.Proven] key whose pass is
     * [GrantVerdict.Valid], a device this server knows. For any other proven key, one with no pass,
     * or with a revoked, expired or another server's pass, it asks [newcomer], and answers the
     * principal only when [newcomer] admits the key. Every refused proof, and an upgrade carrying no
     * proof at all, gets `null`: no attestation.
     *
     * [newcomer] answers admit or refuse, and promises no pass: a hub link has no `Welcome` to carry
     * one back, and a browser cannot read an upgrade's response headers. An app that lets in only
     * devices it knows answers `{ false }`.
     *
     * Revocation is read at the upgrade. A link that is up when its key is revoked stays up; closing
     * it is the app's call.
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
                verdict.key.takeIf { verdict.pass == GrantVerdict.Valid || newcomer(it) }?.let { Principal(it.value) }
            else -> null
        }
    }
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
 * plain request answers with then. A [DeviceProofVerdict.Proven] key spends its nonce, so a second
 * call with the same query is [DeviceProofVerdict.Replayed].
 *
 * **A pass that does not decode is [DeviceProofVerdict.Malformed]**, not a missing one. Reading it
 * as absent would let the request through as a newcomer with a credential it presented that nobody
 * checked. So is a proof or pass that is not base64url without padding, and a parameter given
 * twice. None of these spends the nonce.
 *
 * @param clock the wall clock a pass is checked against; [Clock.System] unless a test drives it.
 */
public suspend fun ApplicationCall.deviceProof(gate: DeviceProofGate, clock: Clock = Clock.System): DeviceProofVerdict? {
    val query = request.queryParameters
    val proofs = query.getAll(PROOF_QUERY_PARAM) ?: return null
    val passes = query.getAll(PASS_QUERY_PARAM).orEmpty()
    if (proofs.size != 1 || passes.size > 1) return DeviceProofVerdict.Malformed
    val proof = decodeWire(proofs.single()) ?: return DeviceProofVerdict.Malformed
    val pass = when (val written = passes.singleOrNull()) {
        null -> null
        else -> decodeWire(written)?.let(Grant::decode) ?: return DeviceProofVerdict.Malformed
    }
    return gate.verify(proof, pass, request.path(), clock.now().toEpochMilliseconds())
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
