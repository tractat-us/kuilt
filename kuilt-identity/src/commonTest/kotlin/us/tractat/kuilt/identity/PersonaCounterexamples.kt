package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.Committed.Role
import us.tractat.kuilt.identity.Rank.Ordinary

private typealias CxSt = RuleStatement<Int, Int>

// Keys, in the reviews' notation.
private const val O = 1
private const val T = 2
private const val A = 3
private const val B = 4
private const val X = 5
private const val N = 6
private const val RM = 7
private const val RMX = 8
private const val W = 9
private const val WX = 10
private const val P0 = 11
private const val L = 12
private const val L2 = 13
private const val P = 14
private const val Q = 15
private const val C = 16
private const val D = 17
private const val TAB = 18
private const val RM2 = 19
private const val GRACE = 100L

/**
 * One review counterexample as a graph: [statements] in the order they were built (every prefix
 * is closed under contexts, so P4 and P8 are checked prefix to prefix), with the [cast] the
 * properties read, and for the liveness pair the honest [run] P11 compares against.
 */
internal class Counterexample(
    val label: String,
    val statements: List<CxSt>,
    val cast: Map<Int, KeyRole>,
    val run: HonestRun? = null,
) {
    override fun toString(): String = "$label\n" + statements.joinToString("\n") { "    " + describe(it) }
}

private fun recovery(key: Int) = Committed(key, Role.Recovery)
private fun witness(key: Int) = Committed(key, Role.Witness)

/** A statement the [RuleGraph] builder has no call for, at a fixed hash above the builder's. */
private fun RuleGraph.recoveryRetire(rm: Int, hash: Int, ctx: List<CxSt>): CxSt =
    add(RuleStatement.Retire(hash, RuleCausal.Recovery(ctx.map(RuleGraph::entryOf), reveals = null), rm, emptySet()))

/**
 * The reviews' counterexamples (the plan's *The counterexamples the checker must reproduce*, and
 * the engine review's F2–F4 on #3971), each turned into a graph by giving every statement its
 * signer's dot, its signer's `prev`, and a context naming what that signer had seen.
 */
internal object PersonaCounterexamples {
    private val thief = mapOf(O to KeyRole.Owner, T to KeyRole.Stolen)

    /** C1: O→T; rev(O by T, keep{T}); amend(+RMx) by T alone; rev(O by RMx); rev(T by O). */
    val c1: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val tRevO = revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        val amend = amend(by = T, added = setOf(recovery(RMX)), ctx = listOf(ot, tRevO))
        revokeAsRecovery(rm = RMX, key = O, ctx = listOf(amend))
        revoke(by = O, key = T, ctx = listOf(ot))
        Counterexample("C1", statements, thief + (RMX to KeyRole.RecoveryX))
    }

    /** C2: inception lists W; O→T; rev(O by T, keep{T}) receipted W#7; rev(T by O) receipted W#9. */
    val c2: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(witness(W)), graceWindowMillis = GRACE)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val tRevO = revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        val oRevT = revoke(by = O, key = T, ctx = listOf(ot))
        receipt(W, tRevO, seq = 7, time = 7)
        receipt(W, oRevT, seq = 9, time = 9)
        Counterexample("C2", statements, thief + (W to KeyRole.Witness))
    }

    /** C3, first half: O→A, O→B (trusted, both stolen); A→X, B→X; rev(A by O), rev(B by O). */
    val c3: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val oa = endorse(by = O, key = A, ctx = listOf(inc))
        val ob = endorse(by = O, key = B, ctx = listOf(oa))
        val ax = endorse(by = A, key = X, ctx = listOf(ob))
        val bx = endorse(by = B, key = X, ctx = listOf(ob))
        revoke(by = O, key = A, ctx = listOf(ax, bx))
        revoke(by = O, key = B, ctx = listOf(ax, bx))
        Counterexample("C3", statements, mapOf(O to KeyRole.Owner, A to KeyRole.Stolen, B to KeyRole.Stolen, X to KeyRole.Minted))
    }

    /** C3, second half: a key that fell (as A's descendant) returns when B's endorsement arrives. */
    val c3Returns: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val oa = endorse(by = O, key = A, ctx = listOf(inc))
        val ax = endorse(by = A, key = X, ctx = listOf(oa))
        val oRevA = revoke(by = O, key = A, ctx = listOf(ax))
        val ob = endorse(by = O, key = B, ctx = listOf(oRevA))
        endorse(by = B, key = X, ctx = listOf(ob))
        Counterexample("C3 (returns)", statements, mapOf(O to KeyRole.Owner, A to KeyRole.Owner, B to KeyRole.Owner, X to KeyRole.Owner))
    }

    /** C4, first graph: RM revokes T and endorses N; N revokes the old tablet, keeping nothing. */
    val c4: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val oTab = endorse(by = O, key = TAB, ctx = listOf(ot))
        val rmRevT = revokeAsRecovery(rm = RM, key = T, ctx = listOf(oTab))
        val rmN = endorseAsRecovery(rm = RM, key = N, ctx = listOf(rmRevT))
        revoke(by = N, key = TAB, ctx = listOf(rmN))
        Counterexample("C4", statements, thief + mapOf(TAB to KeyRole.Owner, RM to KeyRole.Recovery, N to KeyRole.Owner))
    }

    /** C4, second graph: O→T, O→P0 (ordinary); rev(P0 by T); rev(T by RM). */
    val c4Second: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val op0 = endorse(by = O, key = P0, rank = Ordinary, ctx = listOf(ot))
        val tRevP0 = revoke(by = T, key = P0, ctx = listOf(op0))
        revokeAsRecovery(rm = RM, key = T, ctx = listOf(tRevP0))
        Counterexample("C4 (second graph)", statements, thief + mapOf(P0 to KeyRole.Owner, RM to KeyRole.Recovery))
    }

    /** R1: the inception key retires (the liar loop). */
    val r1: Counterexample = RuleGraph().run {
        val inc = incept(O)
        retire(by = O, ctx = listOf(inc))
        Counterexample("R1", statements, mapOf(O to KeyRole.Owner))
    }

    /** R2, reading A: T retires; a concurrent rev(T by O) would uncount it. */
    val r2ReadingA: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        retire(by = T, ctx = listOf(ot))
        revoke(by = O, key = T, ctx = listOf(ot))
        Counterexample("R2 (reading A)", statements, thief)
    }

    /** R2, reading B: an ever-trusted key retires a persona whose inception commits a recovery method. */
    val r2ReadingB: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        retire(by = T, ctx = listOf(ot))
        Counterexample("R2 (reading B)", statements, thief + (RM to KeyRole.Recovery))
    }

    /** H2: O→L, O→L2; L→P concurrent with rev(O by L2, keep{L, L2}). */
    val h2: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ol = endorse(by = O, key = L, ctx = listOf(inc))
        val ol2 = endorse(by = O, key = L2, ctx = listOf(ol))
        endorse(by = L, key = P, ctx = listOf(ol2))
        revoke(by = L2, key = O, keep = setOf(L, L2), ctx = listOf(ol2))
        Counterexample(
            "H2", statements, mapOf(O to KeyRole.Owner, L to KeyRole.Owner, L2 to KeyRole.Owner, P to KeyRole.Owner),
            HonestRun(
                HonestAction.Incept(O), HonestAction.Endorse(O, L, true), HonestAction.Endorse(O, L2, true),
                HonestAction.Endorse(L, P, true), HonestAction.Revoke(L2, O, setOf(L, L2)),
            ),
        )
    }

    /** FD: A endorses B, C; rev(C by B, keep{A, B}) concurrent with A→D. */
    val fd: Counterexample = RuleGraph().run {
        val inc = incept(A)
        val ab = endorse(by = A, key = B, ctx = listOf(inc))
        val ac = endorse(by = A, key = C, ctx = listOf(ab))
        revoke(by = B, key = C, keep = setOf(A, B), ctx = listOf(ac))
        endorse(by = A, key = D, ctx = listOf(ac))
        Counterexample(
            "FD", statements, mapOf(A to KeyRole.Owner, B to KeyRole.Owner, C to KeyRole.Owner, D to KeyRole.Owner),
            HonestRun(
                HonestAction.Incept(A), HonestAction.Endorse(A, B, true), HonestAction.Endorse(A, C, true),
                HonestAction.Revoke(B, C, setOf(A, B)), HonestAction.Endorse(A, D, true),
            ),
        )
    }

    // ---- the third review (B1–B5), against 47112945ce ----

    /** B1, retroactive poisoning: T forks its first dot, and which fork an older context covers is arrival order. */
    val b1Poisoning: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val t1 = endorse(by = T, key = X, ctx = listOf(ot))
        revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot), at = RuleGraph.forkOf(t1))
        Counterexample("B1 (retroactive poisoning)", statements, thief + (X to KeyRole.Minted))
    }

    /** B1, the cycle: a thief with two keys signs T:2 ctx{X:1} and X:1 ctx{T:2}. */
    val b1Cycle: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val tx = endorse(by = T, key = X, ctx = listOf(ot))
        // Each names the other's slot. With hash pins each names a hash that only exists once the
        // other does, so both are held for ever; with slot contexts both are judged.
        add(RuleStatement.Revoke(900, RuleCausal.Device(2, tx.hash, listOf(Entry(O, 2, ot.hash), Entry(X, 1, 901))), T, emptySet(), O, setOf(T, X)))
        add(RuleStatement.Endorse(901, RuleCausal.Device(1, null, listOf(Entry(T, 2, 900))), X, emptySet(), L, Rank.Trusted))
        Counterexample("B1 (cycle)", statements, thief + mapOf(X to KeyRole.Minted, L to KeyRole.Minted))
    }

    /** B1, a forward reference: T claims ctx{L:2} while honest L is at 1; L:2 arrives later. */
    val b1Forward: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ol = endorse(by = O, key = L, ctx = listOf(inc))
        val ot = endorse(by = O, key = T, ctx = listOf(ol))
        val l1 = endorse(by = L, key = Q, ctx = listOf(ot))
        revoke(by = T, key = L, ctx = listOf(ot), entries = listOf(Entry(O, 3, ot.hash), Entry(L, 2, l1.hash)))
        endorse(by = L, key = P, ctx = listOf(l1))
        Counterexample("B1 (forward reference)", statements, thief + mapOf(L to KeyRole.Owner, Q to KeyRole.Owner, P to KeyRole.Owner))
    }

    /** B2 / K2: O→L, O→Q; L:1 rev(Q by L); the thief, holding L, forks L:1. */
    val b2: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ol = endorse(by = O, key = L, ctx = listOf(inc))
        val oq = endorse(by = O, key = Q, ctx = listOf(ol))
        val l1 = revoke(by = L, key = Q, ctx = listOf(oq))
        endorse(by = L, key = X, ctx = listOf(oq), at = RuleGraph.forkOf(l1))
        Counterexample("B2 / K2", statements, mapOf(O to KeyRole.Owner, L to KeyRole.Stolen, Q to KeyRole.Owner, X to KeyRole.Minted))
    }

    /** B2, retirement: O→T; T:1 retire; T:1' forks it. */
    val b2Retirement: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val t1 = retire(by = T, ctx = listOf(ot))
        endorse(by = T, key = X, ctx = listOf(ot), at = RuleGraph.forkOf(t1))
        Counterexample("B2 (retirement)", statements, thief + (X to KeyRole.Minted))
    }

    /** B3 / K1: O→T; T→X; T:2 rev(O by T, keep{X}); O:3 rev(T by O) ctx{O:2}. Candidate: ∅. */
    val b3: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val tx = endorse(by = T, key = X, ctx = listOf(ot))
        revoke(by = T, key = O, keep = setOf(X), ctx = listOf(ot, tx))
        revoke(by = O, key = T, ctx = listOf(ot))
        Counterexample("B3 / K1", statements, thief + (X to KeyRole.Minted))
    }

    /** B4: the owner's device holds rev(O by T, keep{T}). */
    val b4: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        Counterexample("B4", statements, thief)
    }

    /** B5 / K3: endorsees of an RM-revoked key. */
    val k3: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val tx = endorse(by = T, key = X, ctx = listOf(ot))
        val rmRevT = revokeAsRecovery(rm = RM, key = T, ctx = listOf(tx))
        endorseAsRecovery(rm = RM, key = N, ctx = listOf(rmRevT))
        val tn = endorse(by = T, key = N, ctx = listOf(ot, tx))
        revoke(by = X, key = N, ctx = listOf(ot, tn))
        Counterexample("B5 / K3", statements, thief + mapOf(X to KeyRole.Minted, RM to KeyRole.Recovery, N to KeyRole.Owner))
    }

    /** B5 / K6: a device removes the recovery commitment. */
    val k6: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val tRevO = revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        val amend = amend(by = T, removed = setOf(recovery(RM)), ctx = listOf(ot, tRevO))
        val rmRevT = revokeAsRecovery(rm = RM, key = T, ctx = listOf(amend))
        endorseAsRecovery(rm = RM, key = N, ctx = listOf(rmRevT))
        Counterexample("B5 / K6", statements, thief + mapOf(RM to KeyRole.Recovery, N to KeyRole.Owner))
    }

    /**
     * B5 / K5: a recovery method added by O and T, then T (stolen before) retires from a context
     * that predates it; RM's answer, after, counts for nothing.
     */
    val k5: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val amend = amend(by = O, coSigners = setOf(T), added = setOf(recovery(RM)), ctx = listOf(ot))
        val t1 = retire(by = T, ctx = listOf(ot))
        val rmRevT = revokeAsRecovery(rm = RM, key = T, ctx = listOf(amend, t1))
        endorseAsRecovery(rm = RM, key = N, ctx = listOf(rmRevT))
        Counterexample("B5 / K5", statements, thief + mapOf(RM to KeyRole.Recovery, N to KeyRole.Owner))
    }

    // ---- the engine review's holes (#3971), required positive controls against the candidate ----

    /** F2: a commitment added by an amendment rule 6 voids still authorises its recovery method. */
    val f2: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val tRevO = revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        val amend = amend(by = T, added = setOf(recovery(RMX)), ctx = listOf(ot, tRevO))
        recoveryRetire(RMX, 950, listOf(amend))
        val rmRevT = revokeAsRecovery(rm = RM, key = T, ctx = listOf(ot))
        endorseAsRecovery(rm = RM, key = N, ctx = listOf(rmRevT))
        Counterexample("F2", statements, thief + mapOf(RM to KeyRole.Recovery, RMX to KeyRole.RecoveryX, N to KeyRole.Owner))
    }

    /** F3: rule 8 reads a witness from an amendment rule 6 has not judged yet. */
    val f3: Counterexample = RuleGraph().run {
        val inc = incept(O, graceWindowMillis = GRACE)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val tRevO = revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        amend(by = T, added = setOf(witness(WX)), ctx = listOf(ot, tRevO))
        revoke(by = O, key = T, ctx = listOf(ot))
        receipt(WX, tRevO, seq = 1, time = 1)
        Counterexample("F3", statements, thief + (WX to KeyRole.WitnessX))
    }

    /** F4: O→A, O→T; T:1 rev(O by T, keep{T}) cuts O→A, so A's authority context holds it. */
    val f4: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val oa = endorse(by = O, key = A, ctx = listOf(inc))
        val ot = endorse(by = O, key = T, ctx = listOf(oa))
        revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        Counterexample("F4", statements, thief + (A to KeyRole.Owner))
    }

    /**
     * An ordinary key's missing co-signature (Iain, #3971: only trusted keys must co-sign): O and
     * the trusted A amend to add RM without the ordinary P0, and RM then endorses N. Under the
     * candidate the amendment never counts, so N is not valid; with trusted co-signers it is.
     */
    val ordinaryCoSigner: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val oa = endorse(by = O, key = A, ctx = listOf(inc))
        val op0 = endorse(by = O, key = P0, rank = Ordinary, ctx = listOf(oa))
        val amend = amend(by = O, coSigners = setOf(A), added = setOf(recovery(RM)), ctx = listOf(op0))
        endorseAsRecovery(rm = RM, key = N, ctx = listOf(amend))
        Counterexample("ordinary co-signer", statements, mapOf(O to KeyRole.Owner, A to KeyRole.Owner, P0 to KeyRole.Owner, RM to KeyRole.Recovery, N to KeyRole.Owner))
    }

    /**
     * V2's P2 residue: the owner revokes P0 (an ordinary device, stolen), adds RM alone, and RM
     * revokes O. The thief co-signs a copy of RM's revocation. Rule 6 then counts P0 as a revoker
     * of O, P0 appears in the amendment's context and did not sign it, so the amendment falls, RM
     * is no longer committed, and under the F2 cascade RM's revocation stops counting: an ordinary
     * key's co-signature changes `valid` (P2). The candidate hides it behind F2's own hole.
     */
    val coSignedRecoveryRevocation: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val op0 = endorse(by = O, key = P0, rank = Ordinary, ctx = listOf(inc))
        val oRevP0 = revoke(by = O, key = P0, ctx = listOf(op0))
        val amend = amend(by = O, added = setOf(recovery(RM)), ctx = listOf(oRevP0))
        val rmRevO = revokeAsRecovery(rm = RM, key = O, ctx = listOf(amend))
        add(withSigners(rmRevO, RM, setOf(P0)))
        Counterexample("co-signed recovery revocation", statements, mapOf(O to KeyRole.Owner, P0 to KeyRole.Stolen, RM to KeyRole.Recovery))
    }

    // ---- the Alloy cross-check's graphs (#3987), as Kotlin fixed graphs ----

    /** N1 → P3: rule 7 voids the inception device's revocation of a stolen key a recovery method endorsed. */
    val n1: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val rmP = endorseAsRecovery(rm = RM, key = P, ctx = listOf(inc))
        revoke(by = O, key = P, ctx = listOf(rmP))
        Counterexample("N1", statements, mapOf(O to KeyRole.Owner, RM to KeyRole.Recovery, P to KeyRole.Stolen))
    }

    /** N2 → P10: F4 with A's endorsement concurrent with the thief's revocation. */
    val n2: Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        endorse(by = O, key = A, ctx = listOf(ot))
        revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        Counterexample("N2", statements, thief + (A to KeyRole.Owner))
    }

    /** F2's prefix with RM's answer concurrent with T:2, then one more statement by RMx. */
    private fun n4(label: String, addSelf: Boolean): Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val t1 = revoke(by = T, key = O, keep = setOf(O, T), ctx = listOf(ot))
        val t2 = amend(by = T, added = setOf(recovery(RMX)), ctx = listOf(t1))
        val rmRevT = revokeAsRecovery(rm = RM, key = T, ctx = listOf(ot))
        endorseAsRecovery(rm = RM, key = N, ctx = listOf(rmRevT))
        amendAsRecovery(rm = RMX, added = if (addSelf) setOf(recovery(RMX)) else emptySet(), removed = (if (addSelf) setOf(recovery(RM)) else setOf(recovery(RMX), recovery(RM))), ctx = listOf(t2))
        Counterexample(label, statements, thief + mapOf(RM to KeyRole.Recovery, RMX to KeyRole.RecoveryX, N to KeyRole.Owner))
    }

    /** N4a → P5: RMx's amendment adds its own signer, so the cascade keeps it, and RM's statements drop. */
    val n4a: Counterexample = n4("N4a", addSelf = true)

    /** N4b → P5: RMx's amendment removes RM and RMx; one cascade round drops it and RM's statements together. */
    val n4b: Counterexample = n4("N4b", addSelf = false)

    /**
     * N5 → P5: the thief removes RM with RMx's co-signature, and RM answers from [rules]'
     * authority context. Built per rule set, because the honest write is the rule under test: under
     * the candidate RM's context is everything it holds, T:3 included.
     */
    fun n5(rules: RuleSet): Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val t1 = revoke(by = T, key = O, keep = setOf(O, T), ctx = listOf(ot))
        val t2 = amend(by = T, added = setOf(recovery(RMX)), ctx = listOf(t1))
        amend(by = T, coSigners = setOf(RMX), removed = setOf(recovery(RM)), ctx = listOf(t2))
        val entries = rules.authorityContext(statements, RM)
        val rmRevT = add(RuleStatement.Revoke(960, RuleCausal.Recovery(entries, reveals = null), RM, emptySet(), T, emptySet()))
        endorseAsRecovery(rm = RM, key = N, ctx = listOf(rmRevT))
        Counterexample("N5 ($rules)", statements, thief + mapOf(RM to KeyRole.Recovery, RMX to KeyRole.RecoveryX, N to KeyRole.Owner))
    }

    /** P4 through rule 7: O removes X, then RM endorses X with O's revocation in its context. */
    val p4Rule7: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ox = endorse(by = O, key = X, ctx = listOf(inc))
        val oRevX = revoke(by = O, key = X, ctx = listOf(ox))
        endorseAsRecovery(rm = RM, key = X, ctx = listOf(oRevX))
        Counterexample("P4 via rule 7", statements, mapOf(O to KeyRole.Owner, X to KeyRole.Owner, RM to KeyRole.Recovery))
    }

    /** P4 through narrowed rule 7: O removes X, RM revokes O, then RM endorses X; O's revocation of X stops counting. */
    val p4Rule7Narrow: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val ox = endorse(by = O, key = X, ctx = listOf(inc))
        val oRevX = revoke(by = O, key = X, ctx = listOf(ox))
        val rmRevO = revokeAsRecovery(rm = RM, key = O, ctx = listOf(oRevX))
        endorseAsRecovery(rm = RM, key = X, ctx = listOf(rmRevO))
        Counterexample("P4 via narrowed rule 7", statements, mapOf(O to KeyRole.Owner, X to KeyRole.Owner, RM to KeyRole.Recovery))
    }

    /** P8 through the F2 cascade: RM retires, concurrently RM removes itself. Honest keys only. */
    val p8Cascade: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        recoveryRetire(RM, 970, listOf(inc))
        amendAsRecovery(rm = RM, removed = setOf(recovery(RM)), ctx = listOf(inc))
        Counterexample("P8 via the cascade", statements, mapOf(O to KeyRole.Owner, RM to KeyRole.Recovery))
    }

    // ---- the Fable review of the checker (#3977) ----

    /**
     * Review item 4: an ordinary key's co-signature silently strips a recovery method. O adds RM2,
     * co-signed by the ordinary P (stolen); RM then revokes P. Rule 6 voids the amendment because P
     * signed it, so RM2 is no longer committed, while keys and retirement are as they would be
     * without P's signature. Only an observable that includes the commitments sees it (P2), and
     * only where P's signature is not required (trusted co-signers, V2 onwards).
     */
    val requiredSignerStrip: Counterexample = RuleGraph().run {
        val inc = incept(O, committed = setOf(recovery(RM)))
        val op = endorse(by = O, key = P, rank = Ordinary, ctx = listOf(inc))
        val amend = amend(by = O, coSigners = setOf(P), added = setOf(recovery(RM2)), ctx = listOf(op))
        revokeAsRecovery(rm = RM, key = P, ctx = listOf(amend))
        Counterexample("required-signer strip", statements, mapOf(O to KeyRole.Owner, P to KeyRole.Stolen, RM to KeyRole.Recovery, RM2 to KeyRole.Recovery))
    }

    /**
     * Review item 2: rule 6 voids an amendment only when the revoker appears in its context, and A,
     * endorsed concurrently with T's revocation of O, does not. A revokes T; T, from before A,
     * revokes O keeping itself and adds RMx, which endorses [endorsed]: X (a fresh key) or T itself.
     */
    private fun concurrentRevoker(label: String, endorseThief: Boolean): Counterexample = RuleGraph().run {
        val inc = incept(O)
        val ot = endorse(by = O, key = T, ctx = listOf(inc))
        val oa = endorse(by = O, key = A, ctx = listOf(ot))
        revoke(by = A, key = T, ctx = listOf(oa))
        val tRevO = revoke(by = T, key = O, keep = setOf(T), ctx = listOf(ot))
        val amend = amend(by = T, added = setOf(recovery(RMX)), ctx = listOf(tRevO))
        endorseAsRecovery(rm = RMX, key = if (endorseThief) T else X, ctx = listOf(amend))
        val minted = if (endorseThief) emptyMap() else mapOf(X to KeyRole.Minted)
        Counterexample(label, statements, thief + mapOf(A to KeyRole.Owner, RMX to KeyRole.RecoveryX) + minted)
    }

    /** [concurrentRevoker] with RMx endorsing a fresh key X. */
    val concurrentRevokerX: Counterexample = concurrentRevoker("concurrent revoker (RMx→X)", endorseThief = false)

    /** [concurrentRevoker] with RMx re-endorsing T, which A revoked. */
    val concurrentRevokerT: Counterexample = concurrentRevoker("concurrent revoker (RMx→T)", endorseThief = true)

    /** Every graph above, for the bound check. */
    val all: List<Counterexample> = listOf(
        c1, c2, c3, c3Returns, c4, c4Second, r1, r2ReadingA, r2ReadingB, h2, fd,
        b1Poisoning, b1Cycle, b1Forward, b2, b2Retirement, b3, b4, k3, k6, k5, f2, f3, f4, ordinaryCoSigner, coSignedRecoveryRevocation,
        n1, n2, n4a, n4b, p4Rule7, p4Rule7Narrow, p8Cascade, requiredSignerStrip, concurrentRevokerX, concurrentRevokerT,
    )

    /** The keys a graph uses: signers, endorsed keys and committed keys. */
    fun keysOf(c: Counterexample): Set<Int> = c.statements.flatMap { s ->
        when (s) {
            is RuleStatement.Inception -> listOf(s.first) + s.committed.map { it.key }
            is RuleStatement.Endorse -> listOf(s.proposer, s.key)
            is RuleStatement.Receipt -> listOf(s.witness)
            is RuleStatement.Amend -> listOf(s.proposer) + s.coSigners + s.added.map { it.key }
            else -> listOf(s.proposer) + s.coSigners
        }
    }.toSet()
}
