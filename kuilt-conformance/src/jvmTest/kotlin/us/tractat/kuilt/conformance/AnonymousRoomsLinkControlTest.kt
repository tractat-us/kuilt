package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestScope
import kotlin.test.Test
import kotlin.test.assertEquals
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
 * link id and not something of the hub's own. [chanceMatchIsSubtractedWhenWorldBDrawsAlike] is the
 * other direction: a match that only chance made must not red the row.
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
     * A chance match between two random draws in world A, such as the last byte of the observer's two
     * membership ids beside a constant run, is subtracted when world B draws the same bytes (#4324).
     *
     * The first seed under [CHANCE_SEED_LIMIT] whose world B draws from another seed reds the row:
     * that is a seed with a chance match. The same run again must red naming the same values, which
     * only a seeded draw does: a rig whose rooms ignore the seed and draw from the CSPRNG also reds by
     * chance about once in 250 seeds, but never twice alike. On that seed, with both worlds drawing
     * alike, the row must pass. Found rather than fixed, so a change to how many bytes a room draws
     * moves the seed rather than silently leaving this with no match to subtract.
     */
    @Test
    fun chanceMatchIsSubtractedWhenWorldBDrawsAlike() {
        fun linkingValuesWhenUnlike(seed: Int): String? =
            try {
                suiteOver(AnonymousLink.None, AnonymousFabric.InMemory, seed, worldBSeed = seed + UNLIKE_OFFSET) {}
                    .anonymousRoomsAreUnlinkableByCoPlayers()
                null
            } catch (failure: AssertionError) {
                val message = failure.message.orEmpty()
                // The values alone: the counts before them may move with what the rooms drew elsewhere.
                message.substringAfter('\n', "").takeIf { message.startsWith("anonymous rooms are linkable by co-players") }
            }
        val (seed, values) = (0 until CHANCE_SEED_LIMIT).firstNotNullOfOrNull { seed -> linkingValuesWhenUnlike(seed)?.let { seed to it } }
            ?: error("rig: no seed under $CHANCE_SEED_LIMIT gave world A a chance match when world B drew otherwise")
        assertEquals(values, linkingValuesWhenUnlike(seed), "rig: seed $seed's chance match recurs, so the rooms draw from the seed")
        suiteOver(AnonymousLink.None, AnonymousFabric.InMemory, seed, worldBSeed = seed) {}.anonymousRoomsAreUnlinkableByCoPlayers()
    }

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

        /** About 1 seed in 220 gives a chance match (#4324), so the search ends long before this. */
        const val CHANCE_SEED_LIMIT = 2000
        const val UNLIKE_OFFSET = 1_000_000
    }
}
