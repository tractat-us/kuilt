@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import us.tractat.kuilt.identity.Graphs.device
import us.tractat.kuilt.identity.Graphs.endorse
import us.tractat.kuilt.identity.Graphs.graphOf
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.revoke
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.test.assertAll
import kotlin.test.assertEquals

/**
 * The junk shape of #4047, for [PersonaProofTest] and the JVM's run of it at 1,000: O endorses A; A
 * endorses junk keys; O revokes A, having seen only O→A, and endorses B from there; A, removed, then
 * revokes every junk key from a context that never saw its own revocation, so each junk revocation
 * stands at the end of a chain as long as the thief likes.
 */
internal object ThiefChains {
    val o: DeviceKey = key(1)
    val a: DeviceKey = key(2)
    val b: DeviceKey = key(3)

    class JunkPersona(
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

    suspend fun junkPersona(count: Int): JunkPersona {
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

    /** [seeds] and everything their contexts name, from [graph]'s statements, in hash order. */
    fun closureOf(graph: PersonaGraph, seeds: List<PersonaStatement>): List<PersonaStatement> {
        val byHash = graph.statements.associateBy { it.hash }
        val seen = HashSet<StatementHash>()
        val stack = ArrayDeque(seeds.map { it.hash })
        while (stack.isNotEmpty()) {
            val hash = stack.removeLast()
            if (!seen.add(hash)) continue
            stack += (byHash.getValue(hash) as PersonaScopedStatement).causal.context.map { it.hash }
        }
        return seen.sorted().map { byHash.getValue(it) }
    }

    /**
     * #4047: at each chain length in [counts], a host that has seen the first, a middle or the last
     * junk key gets a proof for B, and for O, of one size, with no junk revocation in it; and beside
     * the endorsement that made the junk key a key, the host still holds it invalid and the proven
     * key valid. Each junk key is invalid twice over, through O's revocation of A and through A's own
     * revocation of it; only the first is cheap, and it is on B's path already.
     */
    suspend fun assertChainLengthDoesNotGrowAProof(counts: List<Int>) {
        val rows = ArrayList<String>()
        val sizes = LinkedHashMap<String, MutableSet<Int>>()
        var hostWouldAdmit = 0
        var junkCarried = 0
        val failures = ArrayList<String>()
        for (count in counts) {
            val w = junkPersona(count)
            for ((place, index) in listOf("first" to 0, "middle" to count / 2, "last" to count - 1)) {
                val j = w.junk[index]
                // What a host that saw j holds: the endorsement that made it a key, closed.
                val held = closureOf(w.graph, listOf(w.endorsements[index]))
                if (graphOf(w.inception).merge(held, scheme).graph.isValid(j)) hostWouldAdmit++
                for ((name, proven) in listOf("B" to b.id, "O" to o.id)) {
                    val proof = w.graph.proofFor(proven, setOf(o.id, j), budgetBytes = 0)
                    sizes.getOrPut(name) { LinkedHashSet() } += proof.wireSize
                    rows += "$name, $count junk, saw the $place: ${proof.statements.size} statements, ${proof.wireSize} B"
                    if (proof.statements.any { it.hash in w.junkRevocationHashes }) junkCarried++
                    val host = graphOf(w.inception).merge(proof.statements + held, scheme).graph
                    if (host.isValid(j)) failures += "$name, $count junk: the host rebuilds the $place junk key valid"
                    if (!host.isValid(proven)) failures += "$name, $count junk: the host rebuilds $name invalid"
                    if (host.held.isNotEmpty()) failures += "$name, $count junk: the proof is not closed: ${host.held.size} held"
                }
            }
        }
        println(rows.joinToString("\n"))
        assertAll(
            { assertEquals(counts.size * 3, hostWouldAdmit, "the rig: on what it held, each host would have held the junk key valid") },
            { assertEquals(emptyList(), failures) },
            { assertEquals(0, junkCarried, "no proof carries a junk revocation") },
            { assertEquals(1, sizes.getValue("B").size, "B's proof is one size whatever the chain and whichever junk key: $rows") },
            { assertEquals(1, sizes.getValue("O").size, "O's proof is one size whatever the chain and whichever junk key: $rows") },
        )
    }
}
