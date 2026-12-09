package us.tractat.kuilt.core

/**
 * How far one id reaches when a room derives its peer id from a long-lived key: one room, or every
 * room on one hub. A loom declares it in [TransportCapability.derivedIdScope], before any weave.
 *
 * Every loom says [PerRoom], the default, and every peer fabric must: on a LAN, Nearby, WebRTC or a
 * device's own host, the far side is a player, and one id across rooms would tie them together for
 * it. Only a hub link the app declared per hub says [PerHub], and only for the one hub it names.
 *
 * The room still derives the id from its own key, so two keys never share an id, whatever the scope.
 * What the scope changes is the bytes the key is hashed with: a room's name, or the hub's.
 */
public sealed interface DerivedIdScope {
    /** One id per room: the room's own name is in the derivation. Every loom's default. */
    public data object PerRoom : DerivedIdScope

    /**
     * One id for every room on the hub named [hub], so one link carries them all. Declared by the app
     * on a hub link loom, which names its hub in one canonical form and dials no other.
     *
     * A hub already links every room a link carries, so on that hub the shared id tells it nothing
     * new; a co-player in two of those rooms learns the two are one id, as the roster already tells
     * it for a persistent persona.
     *
     * @throws IllegalArgumentException when [hub] is empty.
     */
    public class PerHub(public val hub: String) : DerivedIdScope {
        init {
            require(hub.isNotEmpty()) { "a hub's derived-id scope names its hub; got an empty name" }
        }

        override fun equals(other: Any?): Boolean = other is PerHub && other.hub == hub

        override fun hashCode(): Int = hub.hashCode()

        override fun toString(): String = "PerHub($hub)"
    }
}
