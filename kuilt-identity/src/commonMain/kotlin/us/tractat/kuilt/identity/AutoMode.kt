package us.tractat.kuilt.identity

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.cancellation.CancellationException

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.AutoMode")

/**
 * Judges whether a request came from an agent started on this machine, for [AutoMode].
 *
 * kuilt ships this interface and no implementation. The app writes one for the channel it reads
 * requests from: a Unix socket whose peer credentials name this user's own process, say. Judge what the
 * channel saw for itself, never what the request says of itself, and answer `false` for any
 * [RequestOrigin] it does not know. Whatever this calls local is approved with nobody asked.
 *
 * @sample us.tractat.kuilt.identity.sampleAutoMode
 */
public fun interface LocalAttestation {
    /**
     * Whether [origin] is an agent started on this machine. Throwing counts as `false`: [AutoMode] then
     * asks its fallback.
     */
    public suspend fun isLocal(origin: RequestOrigin): Boolean
}

/**
 * Where a request for an agent some server holds came from: the server has the agent's key, and runs the
 * code around it, so the agent is on no machine of the person's.
 *
 * The person's page gives this origin to every request for a held agent. [AutoMode] never approves one,
 * and does not ask its [LocalAttestation], which could be wrong.
 */
public interface HostHeldOrigin : RequestOrigin

/**
 * Auto mode: a [DelegationApprover] that says yes by itself to an agent started on this machine, up to
 * [ceiling]. Every other request goes to [otherwise], which asks the person.
 *
 * It answers only when the request asks for no scope outside [ceiling] and for no later an expiry, its
 * origin is no [HostHeldOrigin], and [attestation] calls that origin local. It grants what was asked,
 * whole. A request past the ceiling is not trimmed to fit: [otherwise] sees it as it was made. So does
 * one whose attestation throws.
 *
 * **What it risks.** With auto mode on, any program [attestation] calls local can act for the person, up
 * to the ceiling, and the person is never shown that it happened. That includes a program they did not
 * mean to run, and one that a malicious page or package started. So:
 *
 * - It is off unless the app builds one. Build it only while a setting the person turned on, on this
 *   device, is on. kuilt keeps no such setting.
 * - Keep [ceiling] small. Its expiry is a moment, not a length of time, so auto mode stops by itself
 *   then. A [Grant.NO_EXPIRY] ceiling takes that away, and lets [PersonaStore.delegateUntilRevoked]
 *   sign for good with nobody asked.
 * - Turning it off takes nothing back. What it approved is renewed silently like any other yes
 *   ([PersonaStore.delegate]), from anywhere, until [PersonaStore.revokeAgent]. Revoke those agents too.
 *
 * @sample us.tractat.kuilt.identity.sampleAutoMode
 */
public class AutoMode(
    private val attestation: LocalAttestation,
    private val ceiling: DelegationAnswer,
    private val otherwise: DelegationApprover,
) : DelegationApprover {
    override suspend fun answer(request: DelegationRequest): DelegationAnswer? =
        if (isWithinCeiling(request) && isLocal(request.origin)) DelegationAnswer(request.scopes, request.notAfter) else otherwise.answer(request)

    private fun isWithinCeiling(request: DelegationRequest): Boolean =
        ceiling.scopes.containsAll(request.scopes) && request.notAfter <= ceiling.notAfter

    private suspend fun isLocal(origin: RequestOrigin): Boolean {
        if (origin is HostHeldOrigin) return false
        return try {
            attestation.isLocal(origin)
        } catch (cancelled: CancellationException) {
            // This call's own cancellation goes on; one the attestation met inside, a timeout say, is a failure of its own.
            currentCoroutineContext().ensureActive()
            notAttested(cancelled)
        } catch (failure: Exception) {
            notAttested(failure)
        }
    }

    private fun notAttested(cause: Exception): Boolean {
        logger.warn(cause) { "the local attestation failed, so the request counts as not local" }
        return false
    }
}
