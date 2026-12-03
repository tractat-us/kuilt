package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.HonestAction.Endorse
import us.tractat.kuilt.identity.HonestAction.Incept
import us.tractat.kuilt.identity.HonestAction.RecoverEndorse
import us.tractat.kuilt.identity.HonestAction.RecoverRevoke
import us.tractat.kuilt.identity.HonestAction.Retire
import us.tractat.kuilt.identity.HonestAction.Revoke
import us.tractat.kuilt.identity.ReferenceRank.ORDINARY
import us.tractat.kuilt.identity.ReferenceRank.TRUSTED
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The reference P11 compares the rule engine against, checked against outcomes worked out by hand
 * from the spec's prose (§ Persona graph, the six rules, and § *How an honest device writes*).
 *
 * Every expected answer here names at least one valid key, so a reference that answers "nobody"
 * fails every arm but the retirement ones, and those assert a non-empty prefix first.
 */
class HonestReferenceTest {
    @Test
    fun firstDeviceAlone() {
        assertEquals(mapOf(O to TRUSTED), HonestReference.valid(HonestRun(Incept(O))))
    }

    @Test
    fun endorseThenRevokeTheEndorser() {
        val before = listOf(Incept(O), Endorse(O, T, trusted = true), Endorse(T, X, trusted = true))
        assertAll(
            // The rig: X is valid through T before T is revoked.
            { assertEquals(mapOf(O to TRUSTED, T to TRUSTED, X to TRUSTED), valid(before)) },
            // Rule 3 kills O→T, so T carries nothing and X falls with it.
            { assertEquals(mapOf(O to TRUSTED), valid(before + Revoke(O, T))) },
            // Reading 2 (#3971 Q5): `keep` on a key that is not the first changes nothing.
            { assertEquals(mapOf(O to TRUSTED), valid(before + Revoke(O, T, keep = setOf(X)))) },
        )
    }

    @Test
    fun revokingAnOrdinaryKeyLeavesTheRest() {
        val run = HonestRun(
            Incept(O),
            Endorse(O, T, trusted = true),
            Endorse(O, P, trusted = false),
            Endorse(T, Q, trusted = false),
            Revoke(T, P),
        )
        assertEquals(mapOf(O to TRUSTED, T to TRUSTED, Q to ORDINARY), HonestReference.valid(run))
    }

    @Test
    fun recoveryRestoresAfterTotalLoss() {
        val lost = listOf(
            Incept(O, recovery = setOf(R)),
            Endorse(O, T, trusted = true),
            Endorse(O, P, trusted = false),
        )
        val wiped = lost + RecoverRevoke(R, O) + RecoverRevoke(R, T) + RecoverRevoke(R, P)
        val restored = wiped + RecoverEndorse(R, N) + Endorse(N, M, trusted = false)
        assertAll(
            // A recovery method is never itself a valid key (rule 4).
            { assertEquals(mapOf(O to TRUSTED, T to TRUSTED, P to ORDINARY), valid(lost)) },
            // Every device is gone.
            { assertEquals(emptyMap(), valid(wiped)) },
            // The restored device is trusted, and can endorse again.
            { assertEquals(mapOf(N to TRUSTED, M to ORDINARY), valid(restored)) },
        )
    }

    @Test
    fun retirementEmptiesEverything() {
        val plain = listOf(Incept(O), Endorse(O, T, trusted = true), Endorse(O, P, trusted = false))
        val guarded = listOf(Incept(O, recovery = setOf(R)), Endorse(O, T, trusted = true), RecoverEndorse(R, N))
        assertAll(
            // The rigs: both personas hold valid keys before they retire.
            { assertEquals(mapOf(O to TRUSTED, T to TRUSTED, P to ORDINARY), valid(plain)) },
            { assertEquals(mapOf(O to TRUSTED, T to TRUSTED, N to TRUSTED), valid(guarded)) },
            // With no recovery method, any valid trusted key retires it.
            { assertEquals(emptyMap(), valid(plain + Retire(T))) },
            // With one, the recovery method retires it, and the recovery method goes too.
            { assertEquals(emptyMap(), valid(guarded + Retire(R))) },
        )
    }

    /**
     * The first draft's over-removal (FD): A endorses B and C; B revokes C keeping {A, B}, while A
     * endorses D unaware of it. D is unrelated to C and must stay valid, in either order.
     */
    @Test
    fun firstDraftCounterexampleKeepsTheUnrelatedKey() {
        val start = listOf(Incept(A), Endorse(A, B, trusted = true), Endorse(A, C, trusted = true))
        val revoke = Revoke(B, C, keep = setOf(A, B))
        val endorse = Endorse(A, D, trusted = false)
        val expected = mapOf(A to TRUSTED, B to TRUSTED, D to ORDINARY)
        assertAll(
            { assertEquals(expected, valid(start + revoke + endorse)) },
            { assertEquals(expected, valid(start + endorse + revoke)) },
        )
    }

    /**
     * H2: O endorses L (and L2); L endorses P while L2 revokes O keeping {L, L2}. P was never O's to
     * keep or cut, so it stays valid, in either order (rule 4: replacing the first device keeps the
     * others' edges).
     */
    @Test
    fun h2CounterexampleKeepsTheGrandchild() {
        val start = listOf(Incept(O), Endorse(O, L, trusted = true), Endorse(O, L2, trusted = true))
        val endorse = Endorse(L, P, trusted = false)
        val revoke = Revoke(L2, O, keep = setOf(L, L2))
        val expected = mapOf(L to TRUSTED, L2 to TRUSTED, P to ORDINARY)
        assertAll(
            { assertEquals(expected, valid(start + endorse + revoke)) },
            { assertEquals(expected, valid(start + revoke + endorse)) },
        )
    }

    @Test
    fun rankIsTheHighestOnAnyPath() {
        val run = listOf(
            Incept(O),
            Endorse(O, X, trusted = false),
            Endorse(O, T, trusted = true),
            Endorse(T, X, trusted = true),
        )
        assertAll(
            { assertEquals(mapOf(O to TRUSTED, T to TRUSTED, X to TRUSTED), valid(run)) },
            // Cutting the trusted path leaves X only its ordinary one.
            { assertEquals(mapOf(O to TRUSTED, X to ORDINARY), valid(run + Revoke(O, T))) },
        )
    }

    /** Rule 5: every endorser on a path is trusted, so a key that drops to ordinary carries nobody. */
    @Test
    fun anEndorserThatLosesTrustLosesItsEndorsees() {
        val run = listOf(
            Incept(O),
            Endorse(O, A, trusted = true),
            Endorse(A, T, trusted = true),
            Endorse(O, T, trusted = false),
            Endorse(T, X, trusted = false),
        )
        assertAll(
            { assertEquals(mapOf(O to TRUSTED, A to TRUSTED, T to TRUSTED, X to ORDINARY), valid(run)) },
            { assertEquals(mapOf(O to TRUSTED, T to ORDINARY), valid(run + Revoke(O, A))) },
        )
    }

    /** A key recovery restored revokes the devices it replaced, the first key included (rule 5). */
    @Test
    fun aRecoveredKeyRevokesTheOldDevices() {
        val run = HonestRun(
            Incept(O, recovery = setOf(R)),
            Endorse(O, T, trusted = true),
            RecoverEndorse(R, N),
            Revoke(N, T),
            Revoke(N, O),
        )
        assertEquals(mapOf(N to TRUSTED), HonestReference.valid(run))
    }

    /**
     * Rule 3 on a re-endorsement: it stands, and counts only when the revocation before it was a
     * device's that is no longer trusted. A recovery method's revocation kills it whatever happens.
     */
    @Test
    fun aReEndorsementCountsOnlyOnceItsRevokerIsGone() {
        val base = listOf(Incept(O, recovery = setOf(R)), Endorse(O, A, trusted = true), Endorse(O, T, trusted = true))
        assertAll(
            // The rig: T is valid before anyone revokes it.
            { assertEquals(mapOf(O to TRUSTED, A to TRUSTED, T to TRUSTED), valid(base)) },
            // A revokes T and is still trusted when O endorses T again: the endorsement is killed.
            { assertEquals(mapOf(O to TRUSTED, A to TRUSTED), valid(base + Revoke(A, T) + Endorse(O, T, trusted = true))) },
            // O revokes A first, so A is not trusted where the new endorsement joins: T counts again.
            {
                assertEquals(
                    mapOf(O to TRUSTED, T to TRUSTED),
                    valid(base + Revoke(A, T) + Revoke(O, A) + Endorse(O, T, trusted = true)),
                )
            },
            // A recovery method's revocation kills every endorsement of T, later ones included.
            { assertEquals(mapOf(O to TRUSTED, A to TRUSTED), valid(base + RecoverRevoke(R, T) + Endorse(O, T, trusted = true))) },
        )
    }

    /** Rule 5: a revoked first key carries only what every revocation of it keeps. */
    @Test
    fun aRevokedFirstKeyCarriesWhatItsRevocationsKeep() {
        val base = listOf(Incept(O), Endorse(O, A, trusted = true), Endorse(O, B, trusted = true))
        assertAll(
            { assertEquals(mapOf(A to TRUSTED, B to TRUSTED), valid(base + Revoke(A, O, keep = setOf(A, B)))) },
            { assertEquals(mapOf(A to TRUSTED), valid(base + Revoke(A, O, keep = setOf(A)))) },
            // A second revocation that keeps less cuts what the first kept.
            { assertEquals(mapOf(A to TRUSTED), valid(base + Revoke(A, O, keep = setOf(A, B)) + Revoke(A, O, keep = setOf(A)))) },
        )
    }

    /**
     * The reference is defined on honest runs only, and refuses anything an honest owner, knowing
     * everything before it, would not sign. A refusal is a thrown [IllegalArgumentException], never a
     * silent skip, so a generator that drifts from honesty is told so rather than compared quietly.
     */
    @Test
    fun aDishonestRunIsRefused() {
        val base = listOf(Incept(O, recovery = setOf(R)), Endorse(O, T, trusted = true), Endorse(O, P, trusted = false))
        fun refused(vararg more: HonestAction) {
            assertFailsWith<IllegalArgumentException> { valid(base + more) }
        }
        assertAll(
            // The control: the base itself is honest.
            { assertEquals(mapOf(O to TRUSTED, T to TRUSTED, P to ORDINARY), valid(base)) },
            { assertFailsWith<IllegalArgumentException> { valid(listOf(Endorse(O, T, trusted = true))) } },
            { refused(Incept(X)) },
            // Decided 19: an ordinary key neither endorses nor revokes.
            { refused(Endorse(P, X, trusted = false)) },
            { refused(Revoke(P, T)) },
            // A revoked key has no authority left to sign with (rule 2).
            { refused(Revoke(O, T), Endorse(T, X, trusted = false)) },
            // Rule 2: a revocation keeps only keys its context mentions.
            { refused(Revoke(O, T, keep = setOf(X))) },
            // Rule 2: nothing endorses or revokes a recovery method. Assert the refusal names it,
            // so deleting that guard reds this arm rather than another guard catching it.
            {
                val refusal = assertFailsWith<IllegalArgumentException> {
                    valid(base + RecoverEndorse(R, N) + Revoke(N, R))
                }
                assertContains(refusal.message.orEmpty(), "nothing endorses or revokes a recovery method")
            },
            // Rule 2: a persona with a recovery method is retired only by one.
            { refused(Retire(T)) },
            // A recovery method the inception does not commit is no recovery method.
            { refused(RecoverEndorse(X, N)) },
            // Rule 6: nothing stands on top of a retirement.
            { refused(Retire(R), Endorse(O, X, trusted = false)) },
            // No rule 7 any more: the inception device revokes a key recovery restored.
            { assertEquals(mapOf(O to TRUSTED, T to TRUSTED, P to ORDINARY), valid(base + RecoverEndorse(R, N) + Revoke(O, N))) },
            // Re-endorsing a revoked key is honest; rule 3 kills it, since O is still trusted.
            { assertEquals(mapOf(O to TRUSTED, T to TRUSTED), valid(base + Revoke(O, P) + Endorse(O, P, trusted = false))) },
        )
    }

    private fun valid(actions: List<HonestAction>): Map<Int, ReferenceRank> = HonestReference.valid(HonestRun(actions))

    private companion object {
        const val O = 1
        const val T = 2
        const val P = 3
        const val Q = 4
        const val X = 5
        const val R = 6
        const val N = 7
        const val M = 8
        const val A = 9
        const val B = 10
        const val C = 11
        const val D = 12
        const val L = 13
        const val L2 = 14
    }
}
