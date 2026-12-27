@file:OptIn(us.tractat.kuilt.identity.test.TestOnlyKeyScheme::class)

package us.tractat.kuilt.session

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.PersonaStore
import us.tractat.kuilt.identity.test.fakeKeyStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * No `room.*` line names the persona or the key of the player it is about (#4566): a player who sends a log with a
 * problem report hands over everybody in it.
 *
 * Each run here is another test's own scenario, run again with the log captured, because each needs a rig that forces
 * a failure or an interleaving. A run lists the lines it is there for, and one that no longer reaches them reds here.
 * Every `room.*` line of every run is read, not only those listed.
 *
 * The runs use plain peer ids. A room whose peer ids are made from device keys names a key wherever it names a peer.
 */
class RoomLineRedactionTest {
    private class Run(val name: String, val reaches: List<String>, val scenario: () -> Unit)

    private val runs = listOf(
        Run("persona mismatch", listOf("room.seat.persona-mismatch ")) { PersonaAdmissionTest().aPersonaSeatIsNotRestoredToAProofClaimingNoPersona() },
        Run("unsupported algorithm", listOf("room.proof.unsupported-algorithm ")) { PersonaHostTablesTest().statementWithAnUnsupportedAlgorithmIsRejectedWithItsCode() },
        Run("recheck", listOf("room.proof.persona-unproven-on-recheck ")) { PersonaCacheRoomTest().revocationMergedWhileThePolicyDecidesIsRefused() },
        Run("fork", listOf("room.persona.fork ")) { PersonaCacheRoomTest().aForkAmongTheStatementsShownIsKeptAndDoesNotRefuse() },
        Run("bad delegation", listOf("room.delegation.not-good ")) { RoomDelegationTest().aDelegationThatDoesNotHoldLeavesAPlainPersona() },
        Run("list heard", listOf("room.revocations.heard ")) { RoomDelegationTest().aListThePersonShowsRevokesTheAgent() },
        Run("list not merged", listOf("room.revocations.hear-failed ")) { RoomDelegationTest().aListTheHostCannotMergeCostsItsDeviceNothing() },
        Run("early list", listOf("room.revocations.early ", "room.revocations.replayed ")) { RoomDelegationTest().aListHeardWhileThePolicyDecidesCountsThoughItsPersonWasRefused() },
        Run("early list not checked", listOf("room.revocations.early-check-failed ")) { RoomDelegationTest().aListTheHostCannotCheckCostsItsDeviceNothing() },
        Run("early news", listOf("room.persona.early ")) { RoomDelegationTest().aRetirementHeardWhileThePolicyDecidesCounts() },
        Run("early news not checked", listOf("room.persona.early-check-failed ")) { RoomDelegationTest().newsTheHostCannotCheckIsNotKept() },
        Run("failed writes", listOf("room.persona.merge-failed ", "room.delegation.pin-failed ")) { RoomDelegationTest().aPinThatFailsRefusesRetryably() },
        Run("ephemeral guest", listOf("room.grant.not-kept")) { EphemeralRoomTest().anEphemeralGuestComesBackOnTheHostsRecordNotOnAPassItKept() },
        Run("host persona", listOf("room.welcome.refused from=host: its host statements do not hold the challenge key valid")) {
            PersonaHostTest().joinerRefusesAWelcomeWhoseProofDoesNotShowTheChallengeKeyValid()
        },
    )

    @Test
    fun noRoomLineNamesAPersonaOrAKey() {
        assertAll(
            *runs.map { run ->
                {
                    val (_, lines) = capturingKuiltLogs { run.scenario() }
                    val roomLines = lines.filter { it.startsWith("room.") }
                    assertAll(
                        { assertEquals(emptyList(), run.reaches.filter { wanted -> roomLines.none { it.startsWith(wanted) } }, "the rig: ${run.name} logged its lines") },
                        { assertEquals(emptyList(), roomLines.filter(::namesSomeone), "${run.name}: room lines naming a persona or a key") },
                    )
                }
            }.toTypedArray(),
        )
    }

    /** The control for [namesSomeone]: a persona and a key as these rigs mint them are both seen. */
    @Test
    fun aPersonaAndAKeyAreRecognised() = runTest {
        val keys = fakeKeyStore(41)
        val persona = PersonaStore.open(InMemoryDurableStore(), keys, keys.keyScheme).mint(Random(1))
        assertAll(
            { assertTrue(namesSomeone("room.x peer=bob persona=${persona.id.value}")) },
            { assertTrue(namesSomeone("room.x peer=bob keys=${persona.key.id.value}")) },
        )
    }

    private fun namesSomeone(line: String): Boolean = "persona:z" in line || "did:key:" in line
}
