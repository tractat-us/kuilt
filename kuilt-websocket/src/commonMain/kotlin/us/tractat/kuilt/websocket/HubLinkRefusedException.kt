package us.tractat.kuilt.websocket

/**
 * A hub closed a link before its `MeshHello` with one of its own close codes: it refused the link,
 * and said why. A [KtorHubLinkLoom]'s `weave` throws it in place of the torn handshake that would
 * otherwise say nothing.
 *
 * [code] is the hub's reason. A dial as a persona that the WebSocket's own frame limit refused
 * (close code 1009, before the hub read a byte of it) is [HubCloseCode.GraphTooLarge] too, since only
 * the graph frame comes near that limit.
 *
 * What to do next turns on [code]. [HubCloseCode.Busy] judged nothing of the device: back off, then
 * dial again. [HubCloseCode.GraphTimeout] may pass on a later dial. [HubCloseCode.PersonaUnproven]
 * covers any proof the hub refused, so it is worth one fresh dial: a stale nonce, one from another
 * server, or a clock too far off the hub's all end there, and a fresh dial fetches a fresh nonce. If
 * that one is refused too, the persona's key is not proven to this hub, a revoked device for one.
 * [HubCloseCode.GraphMalformed] and [HubCloseCode.GraphTooLarge] say what this device sent, so the
 * same dial fails the same way: a graph its compaction must shrink.
 *
 * A link the hub closed for any other reason, or with no reason, is not refused here: the loom's
 * failure is the handshake's own.
 */
public class HubLinkRefusedException(
    /** Why the hub refused the link. */
    public val code: HubCloseCode,
) : Exception("the hub refused the link: ${code.code} ${code.reason}")
