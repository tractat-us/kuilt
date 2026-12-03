@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.identity.Graphs.device
import us.tractat.kuilt.identity.Graphs.endorse
import us.tractat.kuilt.identity.Graphs.graphOf
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.retire
import us.tractat.kuilt.identity.Graphs.revoke
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.Graphs.with
import us.tractat.kuilt.identity.PersonaWorlds.generate
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [PersonaGraph.proofFor]: the minimal proof keeps the key it proves valid on its own, carries no
 * revocation only because it exists, never cuts a path to fit, and fills what budget is left with
 * news, retirements first.
 */
class PersonaProofTest {
    private val o = key(1)
    private val a = key(2)
    private val b = key(3)
    private val c = key(4)

    @Test
    fun proofForAValidKeyKeepsItValid() = runTest {
        var proved = 0
        var smaller = 0
        var withRevocation = 0
        var forkCarried = 0
        var seenInvalid = 0
        var notOnThisProof = 0
        var invalidBesideHeld = 0
        var heldShowsValid = 0
        for (seed in SEEDS) {
            val world = generate(seed, sequential = seed % 2 == 0)
            val random = Random(seed * 7 + 11)
            // Half the worlds carry a fork: a device statement's twin at the same dot.
            val devices = world.statements.filter { it.causal is CausalFields.Device }.sortedBy { it.hash }
            val twin = if (seed % 3 == 0) {
                val s = devices[random.nextInt(devices.size)]
                Endorsement.signed(world.inception.persona, s.causal, key(80_000 + seed).id, Graphs.sealing(0), DeviceRank.Ordinary, listOf(world.signers.getValue(s.proposer)))
            } else {
                null
            }
            val graph = graphOf(world.inception).merge(world.statements + listOfNotNull(twin), scheme).graph
            val mentioned = graph.statements.flatMap { s ->
                when (s) {
                    is Endorsement -> listOf(s.proposer, s.key)
                    is Revocation -> listOf(s.proposer, s.key) + s.keep
                    else -> listOf(s.proposer)
                }
            }.sortedBy { it.value }.toSet()
            for (k in graph.validKeys.keys.sortedBy { it.value }) {
                for (seen in listOf(emptySet(), graph.validKeys.keys, mentioned)) {
                    val proof = graph.proofFor(k, seen, budgetBytes = 0)
                    val rebuilt = graphOf(world.inception).merge(proof.statements, scheme).graph
                    if (!rebuilt.isValid(k)) fail("seed $seed: ${k.value} is valid in the graph but not in its proof\n  proof: ${proof.statements.map { it.hash }}")
                    for (m in seen) {
                        if (rebuilt.isValid(m) != graph.isValid(m)) {
                            if (!graph.isValid(m)) fail("seed $seed: the host has seen ${m.value}, which the graph does not hold valid, and the proof for ${k.value} rebuilds it valid")
                            notOnThisProof++
                        } else if (!graph.isValid(m)) {
                            seenInvalid++
                        }
                        if (graph.isValid(m)) continue
                        // A host that saw m holds an endorsement that made it a key. Beside any one of
                        // them, the proof still shows m invalid (#4047): it never leans on m having
                        // no endorsement in the proof at all.
                        val endorsementsOfM = graph.statements.filterIsInstance<Endorsement>().filter { it.key == m && it.hash in graph.counted }
                        for (e in endorsementsOfM) {
                            val held = closureOf(graph, listOf(e))
                            if (graphOf(world.inception).merge(held, scheme).graph.isValid(m)) heldShowsValid++
                            val host = graphOf(world.inception).merge(proof.statements + held, scheme).graph
                            if (host.isValid(m)) fail("seed $seed: beside ${e.hash}, the proof for ${k.value} rebuilds the seen ${m.value} valid")
                            if (!host.isValid(k)) fail("seed $seed: beside ${e.hash}, the proof for ${k.value} rebuilds it invalid")
                            invalidBesideHeld++
                        }
                    }
                    if (rebuilt.held.isNotEmpty()) fail("seed $seed: the proof is not closed under contexts: ${rebuilt.held.map { it.hash }} held")
                    val fork = graph.forks.firstOrNull { it.key in seen }
                    if (fork != null) {
                        if (proof.statements.none { it.hash == fork.second.hash }) fail("seed $seed: the fork by ${fork.key.value} is not carried")
                        forkCarried++
                    }
                    if (proof.statements.size < graph.statements.size) smaller++
                    if (proof.statements.any { it is Revocation }) withRevocation++
                    proved++
                }
            }
        }
        assertAll(
            { assertTrue(proved > SEEDS.count(), "the rig: many valid keys proved ($proved)") },
            { assertTrue(smaller > proved / 4, "the rig: the proof is often smaller than the graph, so it is not every statement ($smaller of $proved)") },
            { assertTrue(withRevocation > 0, "the rig: some proofs carry a revocation ($withRevocation)") },
            { assertTrue(forkCarried > 0, "the rig: some proofs carry a fork ($forkCarried)") },
            { assertTrue(seenInvalid > 0, "the rig: hosts had seen keys the graph holds invalid, and each rebuilt invalid ($seenInvalid)") },
            // Not an equality: the proof for k carries k's paths, not every seen key's, so a seen key
            // the graph holds valid can rebuild invalid. A seen key the graph holds invalid never
            // rebuilds valid; that is the direction a host relies on.
            { assertTrue(notOnThisProof > 0, "the rig: the proof does not carry every seen key's path, so it is not every statement ($notOnThisProof)") },
            { assertTrue(invalidBesideHeld > 0, "the rig: seen invalid keys were checked beside what made them keys ($invalidBesideHeld)") },
            { assertTrue(heldShowsValid > 0, "the rig: on what it held alone, a host would have held some of them valid ($heldShowsValid of $invalidBesideHeld)") },
        )
    }

    @Test
    fun revocationsOfAKeyOnThePathAreCarried() = runTest {
        // O endorses A, A endorses B, then A replaces the first key: it revokes O and keeps itself
        // (rule 5). B is valid through A, and O is on B's path, so the host gets O's revocation,
        // which B's own endorsement never saw.
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val ab = endorse(p, a, device(a, null, listOf(oa)), b.id)
        val revokeO = revoke(p, a, device(a, ab, listOf(oa)), o.id, keep = listOf(a.id))
        val graph = graphOf(inception).with(oa, ab, revokeO)
        val proof = graph.proofFor(b.id, emptySet(), budgetBytes = 0)
        val rebuilt = graphOf(inception).merge(proof.statements, scheme).graph
        assertAll(
            { assertTrue(revokeO.hash in graph.counted && !graph.isValid(o.id), "the rig: the first key is replaced") },
            { assertTrue(graph.isValid(b.id), "the rig: B stays valid through the kept key") },
            { assertTrue(revokeO in proof.statements, "the revocation of O, on B's path") },
            { assertTrue(rebuilt.isValid(b.id)) },
            { assertFalse(rebuilt.isValid(o.id), "the host sees the first key replaced, as the graph does") },
        )
    }

    @Test
    fun aKilledEndorsementStaysOutOfTheProof() = runTest {
        // B was endorsed by A and by C, and endorsed K, and then O revoked B having seen only A→B.
        // K is valid through O. Both endorsements of B are killed; C→B is in no context the proof
        // needs, so it stays out.
        val inception = incept(1)
        val p = inception.persona
        val k = key(6)
        val oa = endorse(p, o, device(o, inception), a.id)
        val oc = endorse(p, o, device(o, oa), c.id)
        val ab = endorse(p, a, device(a, null, listOf(oa)), b.id)
        val cb = endorse(p, c, device(c, null, listOf(oc)), b.id)
        val bk = endorse(p, b, device(b, null, listOf(ab)), k.id)
        val revokeB = revoke(p, o, device(o, oc, listOf(ab)), b.id)
        val ok = endorse(p, o, device(o, revokeB), k.id)
        val graph = graphOf(inception).with(oa, oc, ab, cb, bk, revokeB, ok)
        val proof = graph.proofFor(k.id, emptySet(), budgetBytes = 0)
        val rebuilt = graphOf(inception).merge(proof.statements, scheme).graph
        assertAll(
            { assertTrue(ab.hash in graph.killed() && cb.hash in graph.killed(), "the rig: both endorsements of B are killed") },
            { assertTrue(graph.isValid(k.id) && !graph.isValid(b.id), "the rig: K is valid, B is not") },
            { assertFalse(cb in proof.statements, "the killed endorsement nothing needs is not carried") },
            { assertTrue(revokeB in proof.statements, "B is on K's path, so its revocation is") },
            { assertTrue(rebuilt.isValid(k.id)) },
        )
    }

    @Test
    fun aRevokedDevicesProofNeverShowsItValid() = runTest {
        // A device the owner revoked still has authority in its own context: that is how it would
        // revoke back. So "has authority and not retired" admits it; only isValid refuses it.
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val revokeA = revoke(p, o, device(o, oa), a.id)
        val ob = endorse(p, o, device(o, revokeA), b.id)
        val graph = graphOf(inception).with(oa, revokeA, ob)
        val proof = graph.proofFor(a.id, emptySet(), budgetBytes = 0)
        val rebuilt = graphOf(inception).merge(proof.statements, scheme).graph
        assertAll(
            { assertTrue(graph.hasAuthority(a.id) && !graph.isRetired, "the rig: the authority check admits the revoked device") },
            { assertFalse(graph.isValid(a.id)) },
            { assertTrue(revokeA in proof.statements, "the revocation of the key it proves is in the minimal proof") },
            { assertTrue(rebuilt.hasAuthority(a.id) && !rebuilt.isRetired, "on the proof alone the authority check still admits it") },
            { assertFalse(rebuilt.isValid(a.id), "but a host reading isValid does not") },
        )
    }

    @Test
    fun junkRevocationsDoNotEnterAMinimalProof() = runTest {
        val w = junkPersona(JUNK)
        val graph = w.graph
        val minimal = graph.proofFor(b.id, setOf(o.id), budgetBytes = 0)
        val atMinimal = graph.proofFor(b.id, setOf(o.id), budgetBytes = minimal.wireSize)
        val budget = minimal.wireSize + 2_000
        val withNews = graph.proofFor(b.id, setOf(o.id), budgetBytes = budget)
        val junkHashes = w.junkRevocations.map { it.hash }.toSet()
        assertAll(
            { assertEquals(junkHashes, junkHashes.filterTo(HashSet()) { it in graph.counted }, "the rig: every junk revocation counts") },
            { assertFalse(graph.isValid(a.id)) },
            { assertTrue(graph.isValid(b.id)) },
            { assertEquals(setOf(w.inception.hash, w.oa.hash, w.revokeA.hash, w.ob.hash), minimal.statements.map { it.hash }.toSet()) },
            { assertEquals(minimal.statements, atMinimal.statements, "a budget of the minimal proof's size adds nothing") },
            { assertTrue(withNews.wireSize <= budget, "news stays within the budget: ${withNews.wireSize} > $budget") },
            { assertTrue(withNews.statements.size > minimal.statements.size, "the rig: some news fitted") },
            { assertTrue(withNews.statements.containsAll(minimal.statements)) },
        )
    }

    @Test
    fun aThiefsChainLengthDoesNotGrowAnHonestProof() = runTest {
        // #4047. Each junk key is invalid twice over: A, which endorsed it, is revoked by O, and A
        // revoked it too, from the end of a chain as long as the thief likes. A host that has seen a
        // junk key needs only the first reason, and that is on B's path already.
        val rows = ArrayList<String>()
        val sizes = LinkedHashMap<String, MutableSet<Int>>()
        var hostWouldAdmit = 0
        var junkCarried = 0
        val failures = ArrayList<String>()
        for (count in JUNK_COUNTS) {
            val w = junkPersona(count)
            for ((place, index) in listOf("first" to 0, "middle" to count / 2, "last" to count - 1)) {
                val j = w.junk[index]
                for ((name, proven) in listOf("B" to b.id, "O" to o.id)) {
                    val proof = w.graph.proofFor(proven, setOf(o.id, j), budgetBytes = 0)
                    sizes.getOrPut(name) { LinkedHashSet() } += proof.wireSize
                    rows += "$name, $count junk, saw the $place: ${proof.statements.size} statements, ${proof.wireSize} B"
                    if (proof.statements.any { it.hash in w.junkRevocationHashes }) junkCarried++
                    // What a host that saw j holds: the endorsement that made it a key, closed.
                    val held = closureOf(w.graph, listOf(w.endorsements[index]))
                    if (graphOf(w.inception).merge(held, scheme).graph.isValid(j)) hostWouldAdmit++
                    val host = graphOf(w.inception).merge(proof.statements + held, scheme).graph
                    if (host.isValid(j)) failures += "$name, $count junk: the host rebuilds the $place junk key valid"
                    if (!host.isValid(proven)) failures += "$name, $count junk: the host rebuilds $name invalid"
                    if (host.held.isNotEmpty()) failures += "$name, $count junk: the proof is not closed: ${host.held.size} held"
                }
            }
        }
        println(rows.joinToString("\n"))
        assertAll(
            { assertEquals(JUNK_COUNTS.count() * 3 * 2, hostWouldAdmit, "the rig: on what it held, each host would have held the junk key valid") },
            { assertEquals(emptyList(), failures) },
            { assertEquals(0, junkCarried, "no proof carries a junk revocation") },
            { assertEquals(1, sizes.getValue("B").size, "B's proof is one size whatever the chain and whichever junk key: $rows") },
            { assertEquals(1, sizes.getValue("O").size, "O's proof is one size whatever the chain and whichever junk key: $rows") },
        )
    }

    @Test
    fun retirementIsAlwaysFirstNews() = runTest {
        // A retirement that counts touches every key, so it rides at a budget of nothing.
        val plain = incept(1)
        val oa = endorse(plain.persona, o, device(o, plain), a.id)
        val retirement = retire(plain.persona, a, device(a, null, listOf(oa)))
        val retired = graphOf(plain).with(oa, retirement)
        val tombstone = retired.proofFor(a.id, emptySet(), budgetBytes = 0)
        val host = graphOf(plain).merge(tombstone.statements, scheme).graph

        // With a recovery method committed, a device's retirement does not count (P8): it changes
        // no verdict, so it is the last news, after a revocation of a trusted key and the rest.
        val withRecovery = incept(1, listOf(CommittedKey(c.id, SignatureKind.P256, "")))
        val p = withRecovery.persona
        val ra = endorse(p, o, device(o, withRecovery), a.id)
        val rb = endorse(p, o, device(o, ra), b.id)
        val revokeB = revoke(p, o, device(o, rb), b.id)
        val ordinary = endorse(p, o, device(o, revokeB), key(5).id, DeviceRank.Ordinary)
        val deviceRetirement = retire(p, a, device(a, null, listOf(ra)))
        val graph = graphOf(withRecovery).with(ra, rb, revokeB, ordinary, deviceRetirement)
        val minimal = graph.proofFor(a.id, emptySet(), budgetBytes = 0)
        val tight = graph.proofFor(a.id, emptySet(), budgetBytes = minimal.wireSize + rb.wire.size + revokeB.wire.size)
        val ample = graph.proofFor(a.id, emptySet(), budgetBytes = Int.MAX_VALUE)
        val order = ample.statements.map { it.hash }
        assertAll(
            { assertTrue(retired.isRetired, "the rig: the plain persona is retired") },
            { assertEquals(listOf(plain.hash, oa.hash, retirement.hash).toSet(), tombstone.statements.map { it.hash }.toSet()) },
            { assertTrue(host.isRetired, "the host rebuilds the persona retired") },
            { assertFalse(host.isValid(a.id)) },
            { assertFalse(graph.isRetired, "the rig: a device cannot retire a persona that commits a recovery method") },
            { assertFalse(deviceRetirement.hash in graph.counted) },
            { assertTrue(revokeB.hash in graph.counted, "the rig: the revocation of a trusted key counts") },
            { assertEquals(setOf(withRecovery.hash, ra.hash), minimal.statements.map { it.hash }.toSet()) },
            { assertEquals(minimal.statements + listOf(rb, revokeB), tight.statements, "the news that fits is the revocation, with what it names") },
            { assertTrue(order.indexOf(revokeB.hash) < order.indexOf(ordinary.hash), "a revocation of a trusted key before the rest: $order") },
            { assertEquals(deviceRetirement.hash, order.last(), "a retirement that does not count goes last: $order") },
            { assertEquals(graph.statements.size, ample.statements.size, "an ample budget carries every statement") },
        )
    }

    @Test
    fun uncountedRetirementsNeverCrowdOutARevocation() = runTest {
        // A thief holding a trusted device signs retirements that cannot stand, since the persona
        // commits a recovery method (P8). The owner revokes it. A proof for the owner's other device,
        // to a host that never saw the thief, has room for one piece of news: the revocation.
        val withRecovery = incept(1, listOf(CommittedKey(c.id, SignatureKind.P256, "")))
        val p = withRecovery.persona
        val ra = endorse(p, o, device(o, withRecovery), a.id)
        val rb = endorse(p, o, device(o, ra), b.id)
        val retirements = ArrayList<PersonaScopedStatement>()
        var lastOfA: PersonaScopedStatement? = null
        repeat(THIEF_RETIREMENTS) {
            val r = retire(p, a, device(a, lastOfA, listOf(ra)))
            retirements += r
            lastOfA = r
        }
        val revokeA = revoke(p, o, device(o, rb), a.id)
        val graph = graphOf(withRecovery).merge(listOf(ra, rb) + retirements + revokeA, scheme).graph
        val minimal = graph.proofFor(b.id, emptySet(), budgetBytes = 0)
        val proof = graph.proofFor(b.id, emptySet(), budgetBytes = minimal.wireSize + revokeA.wire.size)
        val host = graphOf(withRecovery).merge(proof.statements, scheme).graph
        assertAll(
            { assertTrue(retirements.none { it.hash in graph.counted } && !graph.isRetired, "the rig: no retirement of the thief's counts") },
            { assertTrue(revokeA.hash in graph.counted && !graph.isValid(a.id), "the rig: the owner's revocation does") },
            { assertTrue(retirements.first().wire.size < revokeA.wire.size, "the rig: a retirement would fit where the revocation does") },
            { assertEquals(setOf(withRecovery.hash, ra.hash, rb.hash), minimal.statements.map { it.hash }.toSet()) },
            { assertEquals(minimal.statements + revokeA, proof.statements, "the revocation is the news, and no retirement") },
            { assertFalse(host.isValid(a.id), "the host learns the thief is revoked") },
            { assertTrue(host.isValid(b.id)) },
        )
    }

    @Test
    fun proofStaysWithinTheBudgetOrSaysItCannot() = runTest {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val ab = endorse(p, a, device(a, null, listOf(oa)), b.id)
        val bc = endorse(p, b, device(b, null, listOf(ab)), c.id)
        // Side news, chained on O's own count so none of it is a fork O's path would carry.
        val side = ArrayList<PersonaScopedStatement>()
        var lastOfO: PersonaScopedStatement = oa
        for (i in 0 until 6) {
            lastOfO = endorse(p, o, device(o, lastOfO), key(20 + i).id, DeviceRank.Ordinary)
            side += lastOfO
        }
        val graph = graphOf(inception).merge(listOf(oa, ab, bc) + side, scheme).graph
        val minimal = graph.proofFor(c.id, emptySet(), budgetBytes = 0)
        val under = graph.proofFor(c.id, emptySet(), budgetBytes = minimal.wireSize - 1)
        val rebuilt = graphOf(inception).merge(under.statements, scheme).graph
        val everything = graph.statements.sumOf { it.wire.size }
        val overBudget = (minimal.wireSize..everything + 10 step 37).filter { budget ->
            graph.proofFor(c.id, emptySet(), budget).wireSize > budget
        }
        assertAll(
            { assertEquals(listOf(inception, oa, ab, bc).map { it.hash }.toSet(), minimal.statements.map { it.hash }.toSet()) },
            { assertEquals(minimal.statements, under.statements, "the path is returned whole, never cut") },
            { assertTrue(under.wireSize > minimal.wireSize - 1, "and its size reports the overrun") },
            { assertTrue(rebuilt.isValid(c.id)) },
            { assertEquals(emptyList(), overBudget, "a budget the minimal proof fits is never exceeded") },
            { assertEquals(graph.statements.size, graph.proofFor(c.id, emptySet(), everything).statements.size) },
            { assertFailsWith<IllegalArgumentException> { graph.proofFor(c.id, emptySet(), -1) } },
        )
    }

    /**
     * O endorses A; A endorses [count] junk keys; O revokes A, having seen only O→A, and endorses B
     * from there; A, removed, then revokes every junk key from a context that never saw its own
     * revocation, so each junk revocation stands at the end of a chain [count] long.
     */
    private suspend fun junkPersona(count: Int): JunkPersona {
        val inception = incept(1)
        val p = inception.persona
        val oa = endorse(p, o, device(o, inception), a.id)
        val junk = (0 until count).map { key(10_000 + it).id }
        val endorsements = ArrayList<PersonaScopedStatement>()
        var lastOfA: PersonaScopedStatement? = null
        for (j in junk) {
            val e = endorse(p, a, device(a, lastOfA, listOf(oa)), j, DeviceRank.Ordinary)
            endorsements += e
            lastOfA = e
        }
        val revokeA = revoke(p, o, device(o, oa), a.id)
        val ob = endorse(p, o, device(o, revokeA), b.id)
        val junkRevocations = ArrayList<PersonaScopedStatement>()
        for (j in junk) {
            val r = revoke(p, a, device(a, lastOfA, listOf(oa)), j)
            junkRevocations += r
            lastOfA = r
        }
        val graph = graphOf(inception).merge(listOf(oa) + endorsements + listOf(revokeA, ob) + junkRevocations, scheme).graph
        return JunkPersona(inception, oa, junk, endorsements, revokeA, ob, junkRevocations, graph)
    }

    private class JunkPersona(
        val inception: Inception,
        val oa: PersonaScopedStatement,
        val junk: List<DidKey>,
        val endorsements: List<PersonaScopedStatement>,
        val revokeA: PersonaScopedStatement,
        val ob: PersonaScopedStatement,
        val junkRevocations: List<PersonaScopedStatement>,
        val graph: PersonaGraph,
    ) {
        val junkRevocationHashes: Set<StatementHash> = junkRevocations.mapTo(HashSet()) { it.hash }
    }

    /** [seeds] and everything their contexts name, from [graph]'s statements, in hash order. */
    private fun closureOf(graph: PersonaGraph, seeds: List<PersonaStatement>): List<PersonaStatement> {
        val byHash = graph.statements.associateBy { it.hash }
        val seen = HashSet<StatementHash>()
        val stack = ArrayDeque(seeds.map { it.hash })
        while (stack.isNotEmpty()) {
            val hash = stack.removeLast()
            if (!seen.add(hash)) continue
            stack += ((byHash.getValue(hash) as PersonaScopedStatement).causal.context.map { it.hash })
        }
        return seen.sorted().map { byHash.getValue(it) }
    }

    private companion object {
        val SEEDS = 1..60

        /** #4047's chain lengths. The 1,000 is the measured shape; a graph that size judges in seconds. */
        val JUNK_COUNTS = listOf(10, 100, 1_000)
        /**
         * The plan names 1,000. Judging the graph once is the cost: at 1,000 (2,000 statements) the
         * merge took 3.7 s on the JVM and 64 s on `macosArm64` (load 22 to 38), past `runTest`'s
         * minute. What this test checks does not depend on the count; Task 5.0 measures the 1,000.
         */
        const val JUNK = 200

        /** How many retirements the thief signs: enough to fill any budget a revocation would. */
        const val THIEF_RETIREMENTS = 20
    }
}
