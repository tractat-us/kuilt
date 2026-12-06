package us.tractat.kuilt.identity

/**
 * How far a persona trusts one of its device keys.
 *
 * A [Trusted] key may add and remove the persona's other keys. An [Ordinary] key only acts in rooms
 * as the persona: it can be revoked, and it can revoke nothing. A phone a person carries everywhere
 * is a natural trusted key; a shared tablet at a club is an ordinary one. A persona's first key is
 * always trusted.
 *
 * @sample us.tractat.kuilt.identity.samplePersonaGraph
 */
public enum class DeviceRank {
    /** May endorse and revoke the persona's keys. */
    Trusted,

    /** Acts in rooms as the persona, and changes nothing about it. */
    Ordinary,
}
