package us.tractat.kuilt.session

import kotlinx.coroutines.CoroutineScope
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.StoredPersona
import kotlin.time.Instant

/**
 * Join a room as one of this device's personas, or as the device itself when the person has chosen
 * none. [playingAs] is the app's own setting, read once at each join, so changing it changes the next
 * room and never one already running. [personas] is the store the persona came from: the room reads
 * the persona's statements there each time it shows a host it is that persona.
 */
public suspend fun sampleActAs(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    deviceId: () -> String,
    personas: PersonaStore,
    playingAs: () -> StoredPersona?,
    tag: Tag,
): Room {
    val factory = SeamRoomFactory(
        loom = loom,
        scope = scope,
        clock = clock,
        deviceKeyStore = keyStore,
        // Required: a room never picks for the app. A device with no personas passes { ActAs.Device }.
        actAs = { playingAs()?.let { ActAs.Persona(it, personas) } ?: ActAs.Device },
        deviceId = deviceId,
    )
    return factory.join(tag, memberName = "Ada")
}

/**
 * The people in [room], one list of members each: the members admitted as one persona are one person
 * however many of their devices are in the room, and a member admitted as its device is a person of
 * its own. A key a persona replaces stays the same person, which grouping by key would split.
 */
public fun samplePeopleInRoom(room: Room): Collection<List<Member>> =
    room.roster.value.groupBy { member -> member.persona ?: member.key }.values
