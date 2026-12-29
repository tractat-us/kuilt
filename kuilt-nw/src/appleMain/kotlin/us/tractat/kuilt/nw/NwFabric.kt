package us.tractat.kuilt.nw

import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.freshPeerId
import kotlin.time.Duration

/**
 * Build an Apple [NwLoom] over Network.framework, deriving the link's TLS pre-shared key from an
 * out-of-band [roomKey] — the public way to construct the peer-to-peer fabric as a reusable [Loom]
 * (rather than a one-shot [Seam] via [nwHost]/[nwJoin]).
 *
 * This replaced the Multipeer peer-link factory, and `:kuilt-multipeer` is gone (#4187): hand the
 * returned loom to [NwRoomHost] to host a session, or to a `join` path to enter one, and read its
 * [NwLoom.visiblePeers] to drive a lobby view. Moving off Multipeer is mechanical —
 * `MultipeerPeerLinkFactory(displayName, serviceType)` becomes `appleNwLoom(serviceType, roomKey)`,
 * and `MultipeerRoomHost` becomes [NwRoomHost] (#1427).
 *
 * The [roomKey] is a **bearer secret, not a label**: it is fed through HKDF-SHA256 to derive the
 * TLS-PSK that secures every link (it never leaves the device in cleartext), so only a peer holding
 * the same `roomKey` under the same [serviceType] can complete the handshake. Two co-located
 * sessions with different `roomKey`s therefore never merge even on the same [serviceType] — the
 * advertised Bonjour name is only a human-readable label; the `roomKey` is what gates who connects.
 * The PSK derivation ([NwPsk]) and the secured `NwApi` (`RealNwApi`) stay `internal`; this factory
 * is the one public seam that turns a `roomKey` string into a wired loom.
 *
 * A room hosted over this loom must carry the same code in [Pattern.roomKey]: a joiner's [NwTag]
 * names it as the room it wants, and a host that declares no room signs no target, so the joiner
 * refuses it (#4086). [NwRoomHost] refuses a [Pattern] without one.
 *
 * @param serviceType the Bonjour service type both advertised and browsed (e.g. `"_kuilt._tcp"`).
 * @param roomKey     the out-of-band shared secret the TLS-PSK is derived from.
 * @param selfId      this peer's stable identity; defaults to a fresh random UUID per loom (#1405).
 * @param policy      inbound delivery policy for each woven [Seam] (default [DeliveryPolicy.Reliable]). With `Overflow.FAIL`, a frame that
 *   finds the buffer full costs its peer the link, and not the session: see [NwLoom].
 * @param weaveTimeout how long [NwLoom.weave] waits for the first peer before failing
 *   (default [NwLoom.DEFAULT_WEAVE_TIMEOUT]), when it waits for one at all: see [weaveReturns].
 * @param wovenPathGrace how long a connection whose network path has vanished (`ready → waiting`) is
 *   given to come back before the woven seam gives up on it — evicting the peer from [Seam.peers] and
 *   tearing the connection as unreachable (#1478). Default [NwLoom.DEFAULT_WOVEN_PATH_GRACE] (10s).
 *
 *   **Shortening this is not free, and it is not a latency knob.** The grace is what lets a device
 *   survive an ordinary radio hiccup — a Wi-Fi roam, a brief AWDL re-association, a phone leaving a
 *   pocket — without the session noticing at all. Lower it and a blip that the fabric would have
 *   healed silently instead evicts the peer, tears the link, and pushes the whole cost of recovery up
 *   into the consumer's reconnect machinery (re-discovery, re-dial, re-handshake, a resume round-trip
 *   — seconds, not milliseconds, and user-visible). It buys *earlier* detection of a genuinely
 *   departed peer, which liveness detection already provides more cheaply. Reach for it when you
 *   deliberately need eviction on a shorter fuse than the shipping default — chiefly a test or
 *   hardware harness aiming at a narrow timing band — not to make an app "feel more responsive".
 * @param weaveReturns when [NwLoom.weave] returns: once it has a peer (default), or at once, alone, with a seam
 *   that goes on advertising until it is closed ([NwWeaveReturn.AtOnce]), for a lobby a device may open first.
 * @param maxQueuedBytes how many bytes may wait to be sent to one peer. A send to a peer with more than that
 *   waiting waits for room (default [NwLoom.DEFAULT_MAX_QUEUED_BYTES], 4 MiB).
 * @param stallBound how long a peer may take none of what it is sent before the seam drops it (default
 *   [NwLoom.DEFAULT_STALL_BOUND], 10s). It may come back at once, and is kept out for a while only if it stops again soon: see *A peer that
 *   stops reading* in [NwLoom].
 * @param replacementBound how long, in all, a duplicate link to a peer may take to finish the message it is on once
 *   another link has replaced it (default [NwLoom.DEFAULT_REPLACEMENT_BOUND], 30s). See [NwLoom].
 */
public fun appleNwLoom(
    serviceType: String,
    roomKey: String,
    selfId: PeerId = freshPeerId(),
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    weaveTimeout: Duration = NwLoom.DEFAULT_WEAVE_TIMEOUT,
    wovenPathGrace: Duration = NwLoom.DEFAULT_WOVEN_PATH_GRACE,
    weaveReturns: NwWeaveReturn = NwWeaveReturn.OnFirstPeer,
    maxQueuedBytes: Int = NwLoom.DEFAULT_MAX_QUEUED_BYTES,
    stallBound: Duration = NwLoom.DEFAULT_STALL_BOUND,
    replacementBound: Duration = NwLoom.DEFAULT_REPLACEMENT_BOUND,
): NwLoom = NwLoom(
    // RealNwApi takes the TXT record's id from the name the loom advertises, which is the id the session
    // presents (ADR-005), so the two agree by construction, a chosen id included (Option A #1502, #3954).
    api = RealNwApi(NwPsk.derive(roomKey, serviceType)),
    serviceType = serviceType,
    selfId = selfId,
    policy = policy,
    weaveTimeout = weaveTimeout,
    wovenPathGrace = wovenPathGrace,
    weaveReturns = weaveReturns,
    maxQueuedBytes = maxQueuedBytes,
    stallBound = stallBound,
    replacementBound = replacementBound,
)

/**
 * Build a source that lists the peers advertising [serviceType] nearby, so an app can show who is
 * around before anyone hosts or joins. It takes no room key, because it only browses.
 *
 * Nothing touches the radio until one of its flows is collected. The first collection can raise the
 * iOS Local Network prompt. [NwPeerDiscoverySource] says what the list is good for, and why a device
 * has to filter itself out of it.
 *
 * @param serviceType the Bonjour service type to browse, the same one the peers' looms advertise
 *   (e.g. `"_kuilt._tcp"`). The app must declare it in `NSBonjourServices`.
 */
public fun appleNwDiscoverySource(serviceType: String): NwPeerDiscoverySource =
    NwPeerDiscoverySource(serviceType) { RealNwApi(throwawayPsk(serviceType)) }

/**
 * Key material for a [RealNwApi] that will only browse. A browser opens no connection, so no key is
 * ever used. This one comes from a fresh random id that is then dropped, so if such an api ever did
 * dial or listen, the handshake would fail, never fall back to an open link.
 */
private fun throwawayPsk(serviceType: String): NwPskMaterial =
    NwPsk.derive(roomKey = freshPeerId().value, serviceType = serviceType)

/**
 * Start hosting a peer-to-peer session over Apple's local radios, encrypted with a code you
 * share out of band.
 *
 * Call this on the device that opens the session. It advertises over Bonjour and connects to
 * nearby peers over Apple's peer-to-peer link (AWDL), returning a [Seam] that is already
 * connected to the first peer that joins. Everyone who wants in must be given the same
 * `roomKey` (the [Pattern.roomKey]) ahead of time — think of it as the session's password,
 * shared through a channel outside this fabric (a QR code, a spoken word, a chat message).
 *
 * Under the hood the `roomKey` is not sent over the air: it is fed through HKDF to derive the
 * TLS pre-shared key (via HKDF-SHA256) that secures every link. Two consequences follow:
 * - **The `roomKey` is a bearer secret, not a label.** It is therefore **required** on this
 *   fabric (a `null` [Pattern.roomKey] throws immediately, before any network is touched) —
 *   an "open", unencrypted session is not silently allowed.
 * - **Different `roomKey` ⇒ different session.** Because the key scopes the TLS handshake,
 *   two co-located sessions advertising the *same* [serviceType] can never merge — a peer
 *   holding a different `roomKey` derives a different PSK and its handshake simply fails. The
 *   advertised Bonjour [serviceType]/name is only a human-readable label; the `roomKey` is
 *   what actually gates who connects.
 *
 * @param pattern     the session to open; its [Pattern.roomKey] is the required bearer secret.
 * @param serviceType the Bonjour service type to advertise and browse (e.g. `"_kuilt._tcp"`).
 * @throws IllegalArgumentException if [Pattern.roomKey] is `null`.
 */
public suspend fun nwHost(pattern: Pattern, serviceType: String): Seam {
    val secret = requireNotNull(pattern.roomKey) {
        "nwHost requires a non-null Pattern.roomKey: on the Apple Network.framework fabric the " +
            "roomKey is the bearer secret the TLS pre-shared key is derived from — an open, " +
            "unencrypted session is not allowed. Set Pattern.roomKey to the code you share " +
            "out of band with joiners."
    }
    return appleNwLoom(serviceType, secret).host(pattern)
}

/**
 * Join a peer-to-peer session over Apple's local radios, encrypted with a code you were given
 * out of band.
 *
 * Call this on a device that wants to enter a session someone else is hosting. It browses over
 * Bonjour and connects to the host over Apple's peer-to-peer link (AWDL), returning a [Seam]
 * that is already connected. You must supply the same `roomKey` (the [Tag.roomKey]) the host
 * used — the session's shared password, delivered through a channel outside this fabric.
 *
 * Under the hood the `roomKey` is not sent over the air: it is fed through HKDF to derive the
 * TLS pre-shared key (via HKDF-SHA256) that secures the link. Two consequences follow:
 * - **The `roomKey` is a bearer secret, not a label.** It is therefore **required** on this
 *   fabric (a `null` [Tag.roomKey] throws immediately, before any network is touched) — you
 *   cannot join an "open", unencrypted session because there is no such thing here.
 * - **Different `roomKey` ⇒ different session.** Because the key scopes the TLS handshake, a
 *   tag whose `roomKey` differs from the host's cannot merge into the host's session even when
 *   both use the same [serviceType]: the derived PSK differs and the handshake fails. The
 *   advertised Bonjour [serviceType]/name is only a human-readable label; the `roomKey` is
 *   what actually gates who connects.
 *
 * @param tag         the session to join; its [Tag.roomKey] is the required bearer secret.
 * @param serviceType the Bonjour service type to browse (e.g. `"_kuilt._tcp"`).
 * @throws IllegalArgumentException if [Tag.roomKey] is `null`.
 */
public suspend fun nwJoin(tag: Tag, serviceType: String): Seam {
    val secret = requireNotNull(tag.roomKey) {
        "nwJoin requires a non-null Tag.roomKey: on the Apple Network.framework fabric the " +
            "roomKey is the bearer secret the TLS pre-shared key is derived from — you cannot " +
            "join an open, unencrypted session. Set Tag.roomKey to the code the host shared " +
            "with you out of band."
    }
    return appleNwLoom(serviceType, secret).join(tag)
}
