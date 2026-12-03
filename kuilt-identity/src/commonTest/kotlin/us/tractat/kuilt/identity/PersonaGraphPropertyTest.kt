@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.identity.Graphs.entryOf
import us.tractat.kuilt.identity.Graphs.graphOf
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.relisted
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.Graphs.storedWires
import us.tractat.kuilt.identity.PersonaWorlds.generate
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The checker's properties through the shipped [PersonaGraph], on seeded random graphs longer than
 * the checker's bound ([PersonaWorlds]): honest devices and a recovery method writing from their
 * authority contexts, sequentially (for P11) or each from an older view of the graph (for P1, P4
 * and P9).
 */
class PersonaGraphPropertyTest {
    @Test
    fun validDependsOnlyOnTheSetThroughMerge() = runTest {
        var checked = 0
        var withNoise = 0
        for (seed in SEEDS) {
            val world = generate(seed, sequential = seed % 2 == 0)
            val random = Random(seed * 31 + 1)
            val noise = world.statements.sortedBy { it.hash }.filter { random.nextInt(3) == 0 }.map { s ->
                val good = s.signatures.single()
                val stranger = key(50_000 + random.nextInt(1_000)).asStatementSigner().sign(s.layout)
                val garbage = StatementSignature(s.proposer, good.kind, if (good.kind == SignatureKind.P256) PLACEHOLDER_SIGNATURE else good.value)
                relisted(s, listOf(garbage, stranger, good))
            }
            if (noise.isNotEmpty()) withNoise++
            val reference = graphOf(world.inception).merge(world.statements, scheme).graph
            repeat(3) {
                val shuffled = (world.statements + noise).shuffled(random)
                val batches = shuffled.chunked(1 + random.nextInt(shuffled.size.coerceAtLeast(1)))
                val merged = batches.fold(graphOf(world.inception)) { g, batch -> g.merge(batch, scheme).graph }
                if (merged.storedWires() != reference.storedWires() || merged.validKeys != reference.validKeys || merged.forks.toSet() != reference.forks.toSet()) {
                    fail("seed $seed: arrival order changed the graph\n  one shot: ${reference.validKeys}\n  batches:  ${merged.validKeys}")
                }
                checked++
            }
        }
        assertEquals(SEEDS.count() * 3, checked)
        assertTrue(withNoise > SEEDS.count() / 2, "the rig: most worlds merged stranger and garbage copies ($withNoise)")
    }

    @Test
    fun removalSticksUnderMerge() = runTest {
        var killsSeen = 0
        var pairs = 0
        for (seed in SEEDS) {
            val world = generate(seed, sequential = false)
            val random = Random(seed * 17 + 3)
            val sorted = world.statements.sortedBy { it.hash }
            repeat(4) {
                val x = sorted.filter { random.nextBoolean() }
                val y = x + sorted.filter { it !in x && random.nextBoolean() }
                val gx = graphOf(world.inception).merge(x, scheme).graph
                val gy = graphOf(world.inception).merge(y, scheme).graph
                val killedX = gx.killed()
                killsSeen += killedX.size
                pairs++
                if (!gy.counted.containsAll(gx.counted)) fail("seed $seed: a statement that stood in X does not in a superset: ${gx.counted - gy.counted}")
                if (!gy.killed().containsAll(killedX)) fail("seed $seed: an endorsement killed in X lives in a superset: ${killedX - gy.killed()}")
            }
        }
        assertEquals(SEEDS.count() * 4, pairs)
        assertTrue(killsSeen > 0, "the rig: some subset held a killed endorsement")
    }

    @Test
    fun forksChangeNoOtherKeysVerdict() = runTest {
        var forked = 0
        for (seed in SEEDS) {
            val world = generate(seed, sequential = false)
            val random = Random(seed * 13 + 5)
            val device = world.statements.filter { it.causal is CausalFields.Device }.sortedBy { it.hash }
            val s = device[random.nextInt(device.size)]
            val signer = world.signers.getValue(s.proposer)
            val fresh = key(90_000 + seed)
            val twin = Endorsement.signed(world.inception.persona, s.causal, fresh.id, Graphs.sealing(0), DeviceRank.Ordinary, listOf(signer))
            val before = graphOf(world.inception).merge(world.statements, scheme).graph
            val merge = before.merge(listOf(twin), scheme)
            val after = merge.graph
            val fork = merge.newForks.singleOrNull { it.key == s.proposer && setOf(it.first.hash, it.second.hash) == setOf(s.hash, twin.hash) }
            if (fork == null) fail("seed $seed: the fork at ${(s.causal as CausalFields.Device).dot} is not reported: ${merge.newForks}")
            if (after.validKeys - fresh.id != before.validKeys) fail("seed $seed: a fork changed another key's verdict: ${before.validKeys} → ${after.validKeys}")
            if (!after.forks.containsAll(before.forks)) fail("seed $seed: a fork stopped being reported")
            forked++
        }
        assertEquals(SEEDS.count(), forked)
    }

    @Test
    fun honestRunsMatchTheReference() = runTest {
        var actions = 0
        var recoveries = 0
        var revocations = 0
        for (seed in SEEDS) {
            val world = generate(seed, sequential = true)
            val run = HonestRun(world.actions)
            val want = HonestReference.valid(run).mapKeys { world.keyOf(it.key) }
                .mapValues { if (it.value == ReferenceRank.TRUSTED) DeviceRank.Trusted else DeviceRank.Ordinary }
            val got = graphOf(world.inception).merge(world.statements, scheme).graph.validKeys
            if (got != want) fail("seed $seed: honest run ${run.actions}\n  graph:     $got\n  reference: $want")
            actions += world.actions.size - 1
            recoveries += world.actions.count { it is HonestAction.RecoverEndorse || it is HonestAction.RecoverRevoke }
            revocations += world.actions.count { it is HonestAction.Revoke || it is HonestAction.RecoverRevoke }
        }
        assertTrue(actions > SEEDS.count() * 2, "the rig: the runs did something ($actions actions)")
        assertTrue(recoveries > 0 && revocations > 0, "the rig: recovery ($recoveries) and revocation ($revocations) both ran")
    }

    @Test
    fun storedSignatureAgreesWithTheCheckersSignerMerge() = runTest {
        // Real P-256: ECDSA signs one layout many ways, so a copy can carry several good proposer signatures.
        val first = DeviceKey.generate()
        val other = DeviceKey.generate()
        val stranger = DeviceKey.generate()
        val salt = countingBytes(0, Inception.SALT_SIZE)
        val inception = Inception.incept(first.asStatementSigner(), PersonaSealingKey(other.id.compressedPoint()), emptyList(), salt)
        val causal = CausalFields.Device(Dot(first.id.replica, 2), inception.hash, listOf(entryOf(inception)))
        val plain = Endorsement.signed(inception.persona, causal, other.id, PersonaSealingKey(other.id.compressedPoint()), DeviceRank.Trusted, listOf(first.asStatementSigner()))
        val good = listOf(plain.signatures.single()) + List(2) { first.asStatementSigner().sign(plain.layout) }
        val garbage = StatementSignature(first.id, SignatureKind.P256, PLACEHOLDER_SIGNATURE)
        val strangers = listOf(stranger.asStatementSigner().sign(plain.layout), StatementSignature(stranger.id, SignatureKind.P256, PLACEHOLDER_SIGNATURE))
        val pool = good + garbage + strangers
        // The model's view of each entry: who signed (1 the proposer, 3 the stranger), its rank by bytes, whether it verifies.
        val byBytes = pool.sortedWith { x, y -> compareUnsigned(x.value, y.value) }
        fun modelled(sig: StatementSignature) = ListedSignature(if (sig.signer == first.id) 1 else 3, byBytes.indexOf(sig).toLong(), verifies = sig in good || sig == strangers[0])
        val layout = RuleStatement.Endorse(1, RuleCausal.Device(2, 0, listOf(Entry(1, 1, 0))), 1, emptySet(), 2, Rank.Trusted)
        val model = SignerMerge()
        var compared = 0
        var differentChoices = 0
        for (seed in 1..40) {
            val random = Random(seed)
            val copies = List(1 + random.nextInt(5)) { pool.shuffled(random).take(1 + random.nextInt(pool.size)) }
            var store: SignerStore = emptyMap()
            var graph = requireNotNull(PersonaGraph.of(inception, KeyScheme.P256))
            for (copy in copies) {
                store = model.receive(store, WireCopy(layout, copy.map(::modelled)))
                // A copy with no proposer entry does not decode; the model keeps nothing from one either.
                val ordered = copy.sortedBy { it.signer != first.id }
                if (ordered.first().signer == first.id) graph = graph.merge(listOf(relisted(plain, ordered)), KeyScheme.P256).graph
            }
            val shipped = graph.statements.singleOrNull { it.hash == plain.hash }?.signatures?.map(::modelled)
            val expected = store[1]?.signatures
            if (shipped != expected) fail("seed $seed: copies ${copies.map { c -> c.map(::modelled) }}\n  model:   $expected\n  shipped: $shipped")
            if (expected != null && expected.single().bytes != byBytes.indexOf(copies.flatten().filter { it in good }.minWith { x, y -> compareUnsigned(x.value, y.value) }).toLong()) differentChoices++
            compared++
        }
        assertEquals(40, compared)
        assertEquals(0, differentChoices, "both keep the smallest good proposer signature any copy carried")
    }

    private companion object {
        val SEEDS = 1..120
    }
}
