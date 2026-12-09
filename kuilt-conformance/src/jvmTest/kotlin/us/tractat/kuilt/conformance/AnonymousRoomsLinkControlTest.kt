package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertFailsWith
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
 * link id and not something of the hub's own.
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

    private fun suiteOver(link: AnonymousLink, fabric: AnonymousFabric, built: (ReferenceAnonymousRoomsRig) -> Unit): RoomConformanceSuite =
        object : RoomConformanceSuite() {
            override fun newReturnHarness(scope: TestScope): ReturnFixture =
                ReturnFixture.Unsupported("https://github.com/tractat-us/kuilt/issues/3955")

            override suspend fun newPersonaHarness(scope: TestScope): PersonaFixture {
                val rig = ReferenceAnonymousRoomsRig(scope, link, fabric).also(built)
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
