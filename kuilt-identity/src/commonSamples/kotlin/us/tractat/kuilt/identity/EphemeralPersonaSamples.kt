package us.tractat.kuilt.identity

import kotlin.random.Random

/** @suppress — sample only */
internal suspend fun sampleEphemeralPersona(secureRandom: Random): EphemeralPersona {
    // A throwaway identity for one room: a key in memory and nothing saved anywhere.
    val guest = EphemeralPersona.mint(secureRandom)

    // Each mint is a stranger to every other, so mint one per room that should not be linked.
    val nextRoom = EphemeralPersona.mint(secureRandom)
    check(guest.id != nextRoom.id)
    return guest
}
