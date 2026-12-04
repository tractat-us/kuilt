package us.tractat.kuilt.websocket

import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.GrantPresenter
import us.tractat.kuilt.identity.PersonaId

/**
 * The [Principal] a hub puts on a link whose upgrade proved a device key: the key alone, or the key
 * together with the persona it proved it speaks for. One string carries the pair, so a hub's roster
 * and its [LinkAdmission][us.tractat.kuilt.core.fabric.LinkAdmission] read the same thing.
 *
 * The pair is a [GrantPresenter], the shape [us.tractat.kuilt.identity.GrantTrust] already judges a
 * device by: [GrantPresenter.Key] for a device that dialled as itself, and
 * [GrantPresenter.PersonaKey] for one that dialled as a persona's device and was judged valid there.
 *
 * - A device's principal is its `did:key`, `Principal(key.value)`: byte for byte what a hub put on a
 *   device's link before personas.
 * - A persona device's principal is `<persona id>/<did:key>`, the persona first. Neither name
 *   contains a `/`, so the two always split back apart the one way.
 *
 * [parse] reads one back, strictly: a string [of] would not have written is `null`, so an app's own
 * principal on the same hub is never mistaken for a proven key.
 */
public object HubPrincipal {
    /** What separates the persona from the key in a persona device's principal. */
    public const val SEPARATOR: Char = '/'

    /** The principal for [presenter]: its key's `did:key`, or `<persona id>/<did:key>`. */
    public fun of(presenter: GrantPresenter): Principal =
        when (presenter) {
            is GrantPresenter.Key -> Principal(presenter.key.value)
            is GrantPresenter.PersonaKey -> Principal("${presenter.persona.value}$SEPARATOR${presenter.key.value}")
        }

    /**
     * The presenter [principal] names, or `null` when [of] would not have written it: a string that is
     * neither a P-256 `did:key` on the curve nor a persona id, a `/`, and such a key, in that order,
     * with nothing before, between or after them.
     *
     * @throws IllegalStateException when this platform's provider cannot decode a key at all.
     */
    public suspend fun parse(principal: Principal): GrantPresenter? {
        val value = principal.value
        val at = value.indexOf(SEPARATOR)
        if (at < 0) return keyOrNull(value)?.let(GrantPresenter::Key)
        val persona = PersonaId.parse(value.substring(0, at)) ?: return null
        val key = keyOrNull(value.substring(at + 1)) ?: return null
        return GrantPresenter.PersonaKey(key, persona)
    }

    private suspend fun keyOrNull(value: String): DidKey? =
        try {
            DidKey.parse(value)
        } catch (_: IllegalArgumentException) {
            // Not a supertype of CancellationException, so this cannot swallow one.
            null
        }
}
