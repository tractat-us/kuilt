@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.identity.Graphs.entryOf
import us.tractat.kuilt.identity.Graphs.graphOf
import us.tractat.kuilt.identity.Graphs.incept
import us.tractat.kuilt.identity.Graphs.key
import us.tractat.kuilt.identity.Graphs.scheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import kotlin.random.Random

/**
 * Seeded persona worlds for the graph's property tests and the proof's: honest devices and a
 * recovery method writing from their authority contexts. Every set a generator draws from is
 * sorted first, so a seed walks the same graph on every target.
 */
internal object PersonaWorlds {
    /** One generated persona: its statements in the order written, and for a sequential one its honest run. */
    class World(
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
    suspend fun generate(seed: Int, sequential: Boolean): World {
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
            val context =
                if (writer == RM) view.authorityContextAsRecovery(RecordedRecovery.P256(writerKey)) else view.authorityContextAsDevice(writerKey)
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
    fun covers(view: PersonaGraph, causal: CausalFields): Boolean {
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


    /** The recovery method's index; devices are 0 until it. */
    const val RM = 8
    private const val STEPS_MIN = 3
    private const val STEPS_SPREAD = 7
}
