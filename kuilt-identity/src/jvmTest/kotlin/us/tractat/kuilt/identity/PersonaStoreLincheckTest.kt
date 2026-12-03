@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import org.jetbrains.lincheck.datastructures.verifier.EpsilonVerifier
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.store.InMemoryDurableStore
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Lincheck model-checks [PersonaStore]'s operations against each other on the real code (#4072).
 *
 * Each invocation builds one device: a [PersonaStore] over an [InMemoryDurableStore] and an
 * [InMemoryDeviceKeyStore], holding personas A and B, with a spare key `kA` that both A and B have
 * endorsed, and a pass to A's first key and one to `kA`. The operations below run in Lincheck's
 * generated scenarios, and Lincheck's model checker enumerates their interleavings at every shared
 * read, write, lock and atomic the store and its key store touch.
 *
 * **Why invariants and not linearizability.** The store is not linearizable by design: while a
 * forget's mark stands every other change refuses, and no sequential run ever sees a mark between
 * two operations. So each operation catches the store's documented refusals and records what it did
 * in [History], the verifier accepts every result ([EpsilonVerifier]), and [checkInvariants] checks
 * the four properties #4072 names after each scenario:
 *
 * 1. **An erased key is never bound.** Every persona the store lists, and every record in its
 *    durable bytes that is not being forgotten, names a current key the key store still holds; and
 *    so does a store [opened][PersonaStore.open] afresh over the same two stores.
 * 2. **One persona per successful mint.** Successful mints return distinct personas; each is still
 *    held when no forget overlapped or followed it; and a fresh open finds no more personas beyond
 *    A, B and the successful mints' than there were mints refused (each leaves at most its key).
 * 3. **Nothing names a forgotten persona after its forget returns.** For a forget that returned,
 *    every persona it covered (A for `forget`; every persona whose mint or adopt ended before it
 *    started for `forgetPersonas` and `forgetAll`) is gone from the store, from a fresh open, from
 *    every key's last statement and from every pass, unless an adopt of it ended after the forget
 *    began (an overlapping adopt may legitimately bind it again, as `forgetLeavesAKeyAnAdoptIsWorkingOn`
 *    pins).
 * 4. **Adopt returns the held persona.** An adopt that answers answers its graph's persona with the
 *    key it was given; and no key is bound to two personas.
 *
 * The passkey prompt a mint waits on is [prompt], a [RecoveryKeySource] that touches a shared
 * atomic. Lincheck switches threads at shared-memory events rather than at suspensions, so that
 * touch is the point where it can run a whole forget inside a mint's prompt: the shape of #4069.
 */
class PersonaStoreLincheckTest {
    private val scheme = FakeKeyScheme(Random(4072))
    private val medium = InMemoryDeviceKeyStore.Medium()
    private val keys = InMemoryDeviceKeyStore.over(medium, scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
    private val durable = InMemoryDurableStore()
    private val history = History()
    private val prompts = AtomicInteger()
    private val prompt = RecoveryKeySource { prompts.incrementAndGet(); RECOVERY }

    private val store: PersonaStore
    private val a: StoredPersona
    private val b: StoredPersona
    private val spare: PersonaDeviceKey
    private val graphA: PersonaGraph
    private val graphB: PersonaGraph
    private val keysOfA: Set<DidKey>

    init {
        INVOCATIONS.incrementAndGet()
        store = runNow { PersonaStore.open(durable, keys, scheme) }
        a = runNow { store.mint(Random(1)) }
        b = runNow { store.mint(Random(2)) }
        spare = runNow { keys.newPersonaKey() }
        graphA = runNow { endorsed(a, spare) }
        graphB = runNow { endorsed(b, spare) }
        keysOfA = setOf(a.key.id, spare.id)
        runNow {
            val host = scheme.generate()
            for (subject in keysOfA) {
                keys.keepGrant(Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Key(subject), GrantScope.AnyRoomOfIssuer, 1, Grant.NO_EXPIRY))
            }
        }
    }

    /** [persona]'s graph with [key] endorsed in it, merged into the store as the persona's own writes are. */
    private suspend fun endorsed(persona: StoredPersona, key: PersonaDeviceKey): PersonaGraph {
        val graph = checkNotNull(store.graph(persona.id))
        val write = graph.endorse(persona.key, key.id, key.sealingKey, DeviceRank.Trusted)
        val statement = checkNotNull((write as? PersonaWrite.Written)?.statement) { "endorse refused: $write" }
        return store.merge(persona.id, listOf(statement)).graph
    }

    @Operation
    suspend fun mint() = record(Op.MINT) {
        val minted = store.mint(Random(history.nextSeed()), listOf(prompt))
        Outcome.Persona(minted.id, minted.key.handle)
    }

    @Operation
    suspend fun adoptIntoA() = record(Op.ADOPT_A) { adopted(store.adopt(spare, graphA), graphA) }

    @Operation
    suspend fun adoptIntoB() = record(Op.ADOPT_B) { adopted(store.adopt(spare, graphB), graphB) }

    private fun adopted(result: StoredPersona?, graph: PersonaGraph): Outcome {
        result ?: return Outcome.Done
        // Invariant 4, at the call: the answer is the graph's persona, held under the key given.
        check(result.id == graph.persona && result.key.handle == spare.handle) { "adopt answered $result for ${graph.persona.value}" }
        return Outcome.Persona(result.id, result.key.handle)
    }

    @Operation
    suspend fun mergeIntoA() = record(Op.MERGE_A) {
        store.merge(a.id, graphA.statements)
        Outcome.Done
    }

    @Operation
    suspend fun forgetA() = record(Op.FORGET_A) {
        store.forget(a.id)
        Outcome.Done
    }

    @Operation
    suspend fun forgetPersonas() = record(Op.FORGET_PERSONAS) {
        store.forgetPersonas()
        Outcome.Done
    }

    @Operation
    suspend fun forgetAll() = record(Op.FORGET_ALL) {
        store.forgetAll()
        Outcome.Done
    }

    @Operation
    suspend fun reclaimSpare() = record(Op.RECLAIM) {
        store.reclaimPending(spare.handle)
        Outcome.Done
    }

    @Operation
    suspend fun personas() = record(Op.PERSONAS) {
        store.personas()
        Outcome.Done
    }

    @Operation
    suspend fun pending() = record(Op.PENDING) {
        store.pending()
        Outcome.Done
    }

    @Validate
    fun checkInvariants() = runNow {
        VALIDATIONS.incrementAndGet()
        val calls = history.calls()
        calls.forEach { OPS_RUN[it.op.ordinal].incrementAndGet() }
        val bytes = durable.read(PersonaStore.DEFAULT_STORE_KEY)
        val liveHandles = medium.handles().toSet()
        val reopened = reopenedCopy(bytes)

        // 1. An erased key is never bound.
        for (listed in store.personas() + reopened.personas()) {
            check(listed.key.handle in liveHandles) { "persona ${listed.id.value} is bound to erased key ${listed.key.handle.value}\n$calls" }
        }
        if (bytes != null) {
            val decoded = checkNotNull(PersonaStoreLayout.decode(bytes)) { "the durable bytes do not decode" }
            for (record in decoded.records.filter { !it.forgetting }) {
                check(record.current in liveHandles) {
                    "the stored record of ${record.persona.value} names erased key ${record.current.value}\n$calls"
                }
            }
            // 4. No key is bound to two personas.
            val bound = decoded.records.flatMap { it.former + it.current }
            check(bound.size == bound.toSet().size) { "a key is bound to two personas: $bound\n$calls" }
        }

        // 2. One persona per successful mint, and none from nowhere.
        val mints = calls.filter { it.op == Op.MINT }
        val minted = mints.mapNotNull { (it.outcome as? Outcome.Persona)?.persona }
        check(minted.toSet().size == minted.size) { "two mints answered one persona\n$calls" }
        for (call in mints.filter { it.outcome is Outcome.Persona }) {
            val persona = (call.outcome as Outcome.Persona).persona
            val forgetAfter = calls.any { it.op.forgets && it.end > call.start }
            if (!forgetAfter) check(store.personas().any { it.id == persona }) { "minted ${persona.value} is not held\n$calls" }
        }
        val unexplained = reopened.personas().map { it.id }.filter { it != a.id && it != b.id && it !in minted }
        check(unexplained.size <= mints.size - minted.size) {
            "a fresh open finds ${unexplained.size} personas no successful mint made, from ${mints.size - minted.size} refused mints\n$calls"
        }

        // 3. Nothing names a forgotten persona after its forget returns.
        for (forget in calls.filter { it.op.forgets && it.outcome == Outcome.Done }) {
            val covered = when (forget.op) {
                Op.FORGET_A -> setOf(a.id)
                else -> setOf(a.id, b.id) + calls.filter { it.end < forget.start }.mapNotNull { (it.outcome as? Outcome.Persona)?.persona }
            }
            for (persona in covered) {
                val readopted = calls.any { it.op.adopts && it.end > forget.start && (it.outcome as? Outcome.Persona)?.persona == persona }
                if (readopted) continue
                check(store.personas().none { it.id == persona } && store.graph(persona) == null) {
                    "${persona.value} is still held after ${forget.op} returned\n$calls"
                }
                check(reopened.personas().none { it.id == persona }) { "a fresh open finds ${persona.value} after ${forget.op} returned\n$calls" }
                for (handle in medium.handles()) {
                    val head = keys.personaKey(handle)?.lastSigned()?.let { PersonaStatement.decode(it) as? PersonaScopedStatement }
                    check(head?.persona != persona) { "key ${handle.value} still names ${persona.value} after ${forget.op} returned\n$calls" }
                }
                if (persona == a.id) {
                    val passes = keys.grants().filter { (it.subject as? GrantSubject.Key)?.key in keysOfA }
                    check(passes.isEmpty()) { "${passes.size} passes to A's keys survive ${forget.op}\n$calls" }
                }
            }
        }
    }

    /** A store opened over copies of the durable bytes and the persona keys, so opening changes nothing here. */
    private suspend fun reopenedCopy(bytes: ByteArray?): PersonaStore {
        val durableCopy = InMemoryDurableStore()
        if (bytes != null) durableCopy.write(PersonaStore.DEFAULT_STORE_KEY, bytes)
        val mediumCopy = InMemoryDeviceKeyStore.Medium().apply { restore(medium.snapshot()) }
        val keysCopy = InMemoryDeviceKeyStore.over(mediumCopy, scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
        return PersonaStore.open(durableCopy, keysCopy, scheme)
    }

    @Test
    fun modelCheck() {
        Lincheck.runConcurrentTest(settings(), this::class)
        val ran = OPS_RUN.map { it.get() }
        println("PersonaStoreLincheckTest: ${INVOCATIONS.get()} invocations, ${VALIDATIONS.get()} validations; per operation ${Op.entries.zip(ran)}")
        assertTrue(VALIDATIONS.get() >= RANDOM_SCENARIOS, "rig: the invariants were checked ${VALIDATIONS.get()} times")
        assertTrue(ran.all { it > 0 }, "rig: every operation ran at least once: ${Op.entries.zip(ran)}")
    }

    private fun settings() = LincheckSettings {
        scenarioGeneration {
            randomScenarios = RANDOM_SCENARIOS
            invocationsPerScenario = INVOCATIONS_PER_SCENARIO
            threads = 2
            operationsPerThread = 2
            operationsBefore = 1
            operationsAfter = 0
            verifier = EpsilonVerifier::class.java
        }
        modelChecking {
            analyzeStdLib = false
            // Pure computation over immutable values (statement codecs, graph merges, hashes, the
            // fake scheme): a thread switch inside one cannot change what it returns, and tracing
            // every array write in a SHA-512 trips Lincheck's livelock bound.
            addGuarantee(forClasses { it in PURE || PURE_PREFIXES.any(it::startsWith) }.allMethods().treatAsAtomic())
            addGuarantee(forClasses(History::class).allMethods().ignore())
        }
    }

    /** What one operation call did: its interval on [History]'s clock, and its outcome. */
    class Call(val op: Op, val start: Int, val end: Int, val outcome: Outcome) {
        override fun toString(): String = "$op[$start..$end] $outcome"
    }

    sealed interface Outcome {
        data object Done : Outcome

        data class Persona(val persona: PersonaId, val handle: PersonaKeyHandle) : Outcome

        data class Refused(val failure: String) : Outcome
    }

    enum class Op(val forgets: Boolean = false, val adopts: Boolean = false) {
        MINT, ADOPT_A(adopts = true), ADOPT_B(adopts = true), MERGE_A, FORGET_A(forgets = true),
        FORGET_PERSONAS(forgets = true), FORGET_ALL(forgets = true), RECLAIM, PERSONAS, PENDING,
    }

    /**
     * The calls made, on a logical clock. Lincheck ignores this class, so it adds no thread switches;
     * the store calls themselves run between [begin] and [end], outside it, where Lincheck sees them.
     */
    class History {
        private val clock = AtomicInteger()
        private val seeds = AtomicInteger(100)
        private val calls = ConcurrentLinkedQueue<Call>()

        fun nextSeed(): Int = seeds.incrementAndGet()

        fun calls(): List<Call> = calls.sortedBy { it.start }

        fun begin(): Int = clock.incrementAndGet()

        fun end(op: Op, start: Int, outcome: Outcome) {
            calls += Call(op, start, clock.incrementAndGet(), outcome)
        }
    }

    private suspend fun record(op: Op, block: suspend () -> Outcome) {
        val start = history.begin()
        val outcome = try {
            block()
        } catch (cancelled: CancellationException) {
            // Lincheck cancelling a suspended call: not a refusal, and not ours to swallow.
            throw cancelled
        } catch (refusal: IllegalStateException) {
            Outcome.Refused(refusal.message.orEmpty())
        } catch (refusal: IllegalArgumentException) {
            Outcome.Refused(refusal.message.orEmpty())
        }
        history.end(op, start, outcome)
    }

    private companion object {
        const val RANDOM_SCENARIOS = 30
        const val INVOCATIONS_PER_SCENARIO = 200

        /**
         * Classes Lincheck runs as one step. None of them holds a lock, reads the key store or the
         * durable store, or publishes state: each computes a value from immutable inputs. The store,
         * its key store, the durable store and the coroutine `Mutex` stay analysed.
         */
        val PURE = setOf(
            "us.tractat.kuilt.identity.PersonaStore\$State",
            "us.tractat.kuilt.identity.PersonaStore\$Entry",
            "us.tractat.kuilt.identity.PersonaStoreLayout",
            "us.tractat.kuilt.identity.StoredGrants",
        )
        val PURE_PREFIXES = listOf(
            "us.tractat.kuilt.identity.PersonaGraph",
            "us.tractat.kuilt.identity.PersonaStatement",
            "us.tractat.kuilt.identity.PersonaRules",
            "us.tractat.kuilt.identity.StatementSignature",
            "us.tractat.kuilt.identity.StatementCodec",
            "us.tractat.kuilt.identity.StatementHash",
            "us.tractat.kuilt.identity.Inception",
            "us.tractat.kuilt.identity.Endorsement",
            "us.tractat.kuilt.identity.Commitment",
            "us.tractat.kuilt.identity.CausalFields",
            "us.tractat.kuilt.identity.DidKey",
            "us.tractat.kuilt.identity.Sha256",
            "us.tractat.kuilt.identity.Base58",
            "us.tractat.kuilt.identity.Layout",
            "us.tractat.kuilt.identity.test.",
            "org.kotlincrypto.",
        )

        val INVOCATIONS = AtomicInteger()
        val VALIDATIONS = AtomicInteger()
        val OPS_RUN = List(Op.entries.size) { AtomicInteger() }
        val RECOVERY: DidKey = fakeDidKey(4072)

        /** Runs [block], which must finish without suspending: every store here is uncontended when it runs. */
        fun <T> runNow(block: suspend () -> T): T {
            var outcome: Result<T>? = null
            block.startCoroutine(Continuation(EmptyCoroutineContext) { outcome = it })
            return checkNotNull(outcome) { "the call suspended, with nothing to resume it" }.getOrThrow()
        }
    }
}
