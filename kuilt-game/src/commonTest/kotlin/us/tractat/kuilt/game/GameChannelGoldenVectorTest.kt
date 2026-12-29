package us.tractat.kuilt.game

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The room channel a game rides on, and the number of each channel inside it (#4572). No serializer has them.
 *
 * ## Changing a vector
 *
 * Don't, once a release holds it. Two members that differ here take part in one room and never hear each other.
 */
class GameChannelGoldenVectorTest {

    // wire vectors: the channels of a game
    @Test
    fun theRoomChannel() = assertEquals("kuilt.game", GAME_ROOM_CHANNEL)

    @Test
    fun theChannelsInsideIt() = assertEquals(
        mapOf<String, Byte>(
            "the app, flooded" to 0,
            "raft" to 1,
            "presence" to 2,
            "the app" to 3,
            "heartbeat" to 4,
            "raft between servers" to 5,
            "roster between servers" to 6,
        ),
        mapOf(
            "the app, flooded" to BROADCAST_CHANNEL,
            "raft" to RAFT_CHANNEL,
            "presence" to PRESENCE_CHANNEL,
            "the app" to APP_ENVELOPE_CHANNEL,
            "heartbeat" to HEARTBEAT_CHANNEL,
            "raft between servers" to RAFT_RELAY_CHANNEL,
            "roster between servers" to CORE_ROSTER_CHANNEL,
        ),
    )
    // end of wire vectors
}
