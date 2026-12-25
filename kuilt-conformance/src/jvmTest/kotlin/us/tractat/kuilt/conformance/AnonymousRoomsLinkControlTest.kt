package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.session.admit.AdmitMessage
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The positive controls for [RoomConformanceSuite.anonymousRoomsAreUnlinkableByCoPlayers] (#4285):
 * the reference rig with the player's two rooms linked by one thing on purpose must fail the row, and
 * fail it naming that thing.
 *
 * Without these the row has no red anywhere in the tree: the reference links nothing, so a comparison
 * that found nothing for any reason would be green there too. Each rig here is the reference with one
 * link planted ([AnonymousLink]): a persona kept across rooms, the device acting as itself, one explicit
 * peer id in both rooms, and a hub that names the player by its link's id. Each red must name a value
 * the rig planted for world A's player, fake device 402: the persona's id, key or device id, the
 * device's key or id, the peer id, the link id. The persona and device controls also show that world
 * B's subtraction leaves a real link visible.
 *
 * [honestHubIsUnlinked] runs the row on the hub with nothing planted, so the hub control's red is the
 * link id and not something of the hub's own. [bothWorldsDrawAlikeOnOneSeed] is
 * why a match that only chance made does not red the row.
 *
 * `jvmTest` for [TwoPersonaLinkControlTest]'s reason: [assertFailsWith] over a `TestResult` that is a
 * `Promise` on wasm would pass on a body that had not run.
 */
class AnonymousRoomsLinkControlTest {

    @Test
    fun personaKeptAcrossRoomsIsCaught() = assertCaught(AnonymousLink.Persona, AnonymousFabric.InMemory)

    @Test
    fun deviceActingAsItselfIsCaught() = assertCaught(AnonymousLink.Device, AnonymousFabric.InMemory)

    @Test
    fun sharedExplicitPeerIdIsCaught() = assertCaught(AnonymousLink.SharedPeerId, AnonymousFabric.InMemory)

    @Test
    fun hubNamingThePlayerByItsLinkIdIsCaught() = assertCaught(AnonymousLink.HubLinkId, AnonymousFabric.Hub)

    @Test
    fun honestHubIsUnlinked() {
        suiteOver(AnonymousLink.None, AnonymousFabric.Hub) {}.anonymousRoomsAreUnlinkableByCoPlayers()
    }

    /**
     * A chance match between two random draws in world A is subtracted because world B draws the same bytes
     * (#4324). Room one holds the same three devices in both worlds, so on one seed its transcripts are the
     * same bytes, frame for frame. In room two only the player differs, so the host's challenge to the
     * observer, which comes first, is the same bytes too: it carries a nonce each of them drew.
     *
     * The control draws world B from another seed, and both differ: the rooms draw from the seed and not
     * from the CSPRNG, which would make the first half fail as well.
     *
     * Until protocol 20 this searched for a seed whose worlds reddened by chance, about 1 in 220: the last
     * byte of a random membership id beside a run of constant bytes. That id is gone, and no layout now puts
     * a run that short between two draws, so there is no such seed to find.
     */
    @Test
    fun bothWorldsDrawAlikeOnOneSeed() {
        val alike = played(worldBSeed = 0)
        val unlike = played(worldBSeed = 1)
        assertAll(
            { assertTrue(alike.first.roomOne.isNotEmpty(), "rig: room one was recorded: ${alike.first}") },
            { assertEquals(alike.first.roomOne.hex(), alike.second.roomOne.hex(), "room one is the same bytes in both worlds") },
            { assertEquals(alike.first.firstChallenge(), alike.second.firstChallenge(), "room two's draws before its player are the same") },
            { assertNotEquals(unlike.first.roomOne.hex(), unlike.second.roomOne.hex(), "control: another seed, other bytes in room one") },
            { assertNotEquals(unlike.first.firstChallenge(), unlike.second.firstChallenge(), "control: and in room two") },
        )
    }

    /** What the co-players of world A and of world B received, with world B drawing from [worldBSeed]. */
    private fun played(worldBSeed: Int): Pair<RoomTranscripts, RoomTranscripts> {
        var built: ReferenceAnonymousRoomsRig? = null
        suiteOver(AnonymousLink.None, AnonymousFabric.InMemory, seed = 0, worldBSeed = worldBSeed) { built = it }.anonymousRoomsAreUnlinkableByCoPlayers()
        val rig = checkNotNull(built) { "rig: the row built no rig" }
        return rig.transcriptsOf(AnonymousWorld.OneDevice) to rig.transcriptsOf(AnonymousWorld.TwoDevices)
    }

    private fun List<ByteArray>.hex(): List<String> = map { it.toHexString() }

    private fun RoomTranscripts.firstChallenge(): String =
        roomTwo.first { AdmitMessage.decode(it) is AdmitMessage.Challenge }.toHexString()

    private fun suiteOver(
        link: AnonymousLink,
        fabric: AnonymousFabric,
        seed: Int = 0,
        worldBSeed: Int = seed,
        built: (ReferenceAnonymousRoomsRig) -> Unit,
    ): RoomConformanceSuite =
        object : RoomConformanceSuite() {
            override fun newReturnHarness(scope: TestScope): ReturnFixture =
                ReturnFixture.Unsupported("https://github.com/tractat-us/kuilt/issues/3955")

            override suspend fun newPersonaHarness(scope: TestScope): PersonaFixture {
                val rig = ReferenceAnonymousRoomsRig(scope, link, fabric, entropySeed = seed, worldBEntropySeed = worldBSeed).also(built)
                return PersonaFixture.Supported(scope.referencePersonaHarness(anonymousRooms = AnonymousRoomsCapture.Supported(rig)))
            }
        }

    private fun assertCaught(link: AnonymousLink, fabric: AnonymousFabric) {
        var built: ReferenceAnonymousRoomsRig? = null
        val suite = suiteOver(link, fabric) { built = it }
        val failure = assertFailsWith<AssertionError> { suite.anonymousRoomsAreUnlinkableByCoPlayers() }
        val planted = checkNotNull(built) { "rig: the row built no rig" }.planted.filterKeys { it.endsWith("device $PLAYER_DEVICE") }
        check(planted.isNotEmpty()) { "rig: $link planted nothing for device $PLAYER_DEVICE" }
        val message = failure.message.orEmpty()
        // The shape of the red, not just its presence: the comparison is what failed, and a linking
        // value it names holds 8 bytes of a value planted for world A's player. A red from the rig
        // instead (an admission, a frame, a short transcript) names neither.
        val named = planted.filterValues { bytes -> bytes.windows().any { it.toHexString() in message } }
        assertTrue(
            message.startsWith("anonymous rooms are linkable by co-players") && named.isNotEmpty(),
            "expected the comparison to fail naming one of ${planted.keys} for $link, got: $message",
        )
    }

    /** Every 8-byte window of these bytes: what [TwoWorldComparison] matches on. */
    private fun ByteArray.windows(): List<ByteArray> = (0..size - WINDOW).map { copyOfRange(it, it + WINDOW) }

    private companion object {
        const val PLAYER_DEVICE = 402
        const val WINDOW = 8
    }
}
