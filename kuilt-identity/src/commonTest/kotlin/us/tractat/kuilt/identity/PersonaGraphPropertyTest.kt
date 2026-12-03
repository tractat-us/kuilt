@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.identity.Graphs.entryOf
import us.tractat.kuilt.identity.Graphs.graphOf
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.relisted
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.Graphs.storedWires
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The checker's properties through the shipped [PersonaGraph], on seeded random graphs longer than
 * the checker's bound: honest devices and a recovery method writing from their authority contexts,
 * sequentially (for P11) or each from an older view of the graph (for P1, P4 and P9). Every set a
 * generator draws from is sorted first, so a seed walks the same graph on every target.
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

    /** One generated persona: its statements in the order written, and for a sequential one its honest run. */
    private class World(
        val inception: Inception,
        val statements: List<PersonaScopedStatement>,
        val actions: List<HonestAction>,
        val signers: Map<DidKey, StatementSigner>,
        private val keys: Map<Int, DidKey>,
    ) {
        fun keyOf(index: Int): DidKey = keys.getValue(index)
    }

    /**
     * A persona written by honest keys: device 0 incepts, recovery method [RM] is committed in half
     * the seeds, and each step a key with authority endorses, revokes or (rarely) retires. A
     * [sequential] world writes every step from the newest graph and keeps a step only when its
     * context covers everything before it, so it is an honest run [HonestReference] can replay; any
     * other world writes each step from a view of the graph some steps old.
     */
    private suspend fun generate(seed: Int, sequential: Boolean): World {
        val random = Random(seed)
        val keys = (0..RM).associateWith { key(10 + it).id }
        val devices = (0..RM).associate { key(10 + it).id to key(10 + it).asStatementSigner() }
        val hasRecovery = random.nextBoolean()
        val recovery = if (hasRecovery) listOf(CommittedKey(keys.getValue(RM), SignatureKind.P256, "")) else emptyList()
        val inception = incept(10, recovery, saltSeed = seed)
        val actions = mutableListOf<HonestAction>(HonestAction.Incept(0, if (hasRecovery) setOf(RM) else emptySet()))
        val statements = mutableListOf<PersonaScopedStatement>(inception)
        val views = mutableListOf(graphOf(inception))
        val lastView = mutableMapOf(0 to 0)
        var next = 1
        repeat(STEPS_MIN + random.nextInt(STEPS_SPREAD)) {
            val latest = views.last()
            if (latest.isRetired) return@repeat
            val trusted = latest.validKeys.filter { it.value == DeviceRank.Trusted }.keys
                .map { k -> keys.entries.single { it.value == k }.key }.sorted()
            val writers = trusted + (if (hasRecovery) listOf(RM) else emptyList())
            if (writers.isEmpty()) return@repeat
            val writer = writers[random.nextInt(writers.size)]
            val from = lastView[writer] ?: 0
            val view = if (sequential) latest else views[from + random.nextInt(views.size - from)]
            val known = view.validKeys.keys.map { k -> keys.entries.single { it.value == k }.key }.sorted()
            val roll = random.nextInt(12)
            val action: HonestAction = when {
                roll == 0 && (writer == RM || !hasRecovery) -> HonestAction.Retire(writer)
                roll < 6 || known.size < 2 -> {
                    val target = if (next < RM && random.nextInt(4) != 0) next++ else random.nextInt(minOf(next, RM))
                    if (writer == RM) HonestAction.RecoverEndorse(RM, target) else HonestAction.Endorse(writer, target, random.nextInt(3) != 0)
                }
                else -> {
                    val target = known.filter { it != writer }.let { it[random.nextInt(it.size)] }
                    val keep = if (target == 0 && writer != RM) setOf(writer) else emptySet()
                    if (writer == RM) HonestAction.RecoverRevoke(RM, target, keep) else HonestAction.Revoke(writer, target, keep)
                }
            }
            val writerKey = keys.getValue(writer)
            val context = view.authorityContext(writerKey)
            val causal: CausalFields = if (writer == RM) {
                CausalFields.Recovery(writerKey, context)
            } else {
                val previous = view.lastOf(writerKey)
                val seq = ((previous?.causal as? CausalFields.Device)?.dot?.seq ?: 0L) + 1
                val own = listOfNotNull(previous?.let(::entryOf))
                CausalFields.Device(Dot(writerKey.replica, seq), previous?.hash, (context.filter { it.replica != writerKey.replica } + own).distinct())
            }
            if (sequential && !covers(view, causal)) return@repeat
            if (sequential && runCatchingReference(actions + action) == null) return@repeat
            val p = inception.persona
            val signer = listOf(devices.getValue(keys.getValue(writer)))
            val statement: PersonaScopedStatement = when (action) {
                is HonestAction.Retire -> Retirement.signed(p, causal, signer)
                is HonestAction.Endorse -> {
                    val rank = if (action.trusted) DeviceRank.Trusted else DeviceRank.Ordinary
                    Endorsement.signed(p, causal, keys.getValue(action.key), Graphs.sealing(action.key), rank, signer)
                }
                is HonestAction.RecoverEndorse -> Endorsement.signed(p, causal, keys.getValue(action.key), Graphs.sealing(action.key), DeviceRank.Trusted, signer)
                is HonestAction.Revoke -> Revocation.signed(p, causal, keys.getValue(action.key), action.keep.map(keys::getValue), signer)
                is HonestAction.RecoverRevoke -> Revocation.signed(p, causal, keys.getValue(action.key), action.keep.map(keys::getValue), signer)
                is HonestAction.Incept -> throw IllegalStateException("the generator never incepts twice")
            }
            statements += statement
            actions += action
            views += views.last().merge(listOf(statement), scheme).graph
            lastView[writer] = views.lastIndex
        }
        return World(inception, statements, actions, devices, keys)
    }

    /** Whether [causal]'s context, followed down, names every statement [view] judges. */
    private fun covers(view: PersonaGraph, causal: CausalFields): Boolean {
        val byHash = view.statements.associateBy { it.hash }
        val seen = HashSet<StatementHash>()
        val stack = ArrayDeque(causal.context.map { it.hash } + listOfNotNull((causal as? CausalFields.Device)?.prev))
        while (stack.isNotEmpty()) {
            val hash = stack.removeLast()
            if (!seen.add(hash)) continue
            val s = byHash[hash] as? PersonaScopedStatement ?: continue
            stack += s.causal.context.map { it.hash }
            (s.causal as? CausalFields.Device)?.prev?.let(stack::add)
        }
        return seen.containsAll(byHash.keys)
    }

    /** The reference's verdict on [actions], or null when it refuses them as a run no honest owner writes. */
    private fun runCatchingReference(actions: List<HonestAction>): Map<Int, ReferenceRank>? = try {
        HonestReference.valid(HonestRun(actions))
    } catch (_: IllegalArgumentException) {
        null
    }

    private companion object {
        /** The recovery method's index; devices are 0 until it. */
        const val RM = 8
        const val STEPS_MIN = 3
        const val STEPS_SPREAD = 7
        val SEEDS = 1..120
    }
}
