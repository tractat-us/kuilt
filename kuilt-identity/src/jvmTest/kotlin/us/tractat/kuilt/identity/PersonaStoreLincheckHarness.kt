@file:OptIn(TestOnlyKeyScheme::class)

package us.tractat.kuilt.identity

import kotlinx.coroutines.CancellationException
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.forClasses
import org.jetbrains.lincheck.datastructures.verifier.EpsilonVerifier
import us.tractat.kuilt.identity.test.FakeKeyScheme
import us.tractat.kuilt.identity.test.TestOnlyKeyScheme
import us.tractat.kuilt.identity.test.fakeDidKey
import us.tractat.kuilt.store.InMemoryDurableStore
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.random.Random
import kotlin.reflect.KClass
import kotlin.test.assertTrue

/**
 * One device for Lincheck to model-check [PersonaStore] on, with the store's operations and the
 * invariants #4072 names. The test classes in `PersonaStoreLincheckTest.kt` choose which operations
 * Lincheck generates scenarios from, by annotating overrides of the operations here.
 *
 * Each invocation builds the device afresh: a [PersonaStore] over an [InMemoryDurableStore] and an
 * [InMemoryDeviceKeyStore], holding personas A and B, with a spare key that both A and B have
 * endorsed, and a pass to each of A's keys. Lincheck's model checker then enumerates the interleavings
 * of the scenario's operations at every shared read, write, lock and atomic in the store, its key
 * store and its durable store.
 *
 * **Why invariants and not linearizability.** The store is not linearizable by design: while a
 * forget's mark stands every other change refuses, and no sequential run sees a mark between two
 * operations. So each operation catches the store's documented refusals and records what it did in
 * [History], the verifier accepts every result ([EpsilonVerifier]), and [checkInvariants] checks four
 * properties after each scenario:
 *
 * 1. **An erased key is never bound.** Every persona the store lists, and every record in its durable
 *    bytes that is not being forgotten, names a current key the key store still holds; and so does a
 *    store opened afresh over copies of the same two stores.
 * 2. **One persona per successful mint.** Successful mints answer distinct personas, each still held
 *    when no forget overlapped or followed it; and a fresh open finds no more personas beyond A, B
 *    and the successful mints' than there were mints that did not answer (each leaves at most its key).
 * 3. **Nothing names a forgotten persona after its forget returns.** For a forget that returned, every
 *    persona it covered (A for [forgetA]; A, B and every persona a call answered before it began for
 *    [forgetPersonas] and [forgetAll]) is gone from the store, from a fresh open, from every key's last
 *    statement and, for A, from every pass, unless an adopt answered it and ended after the forget
 *    began: an overlapping adopt may bind it again, as `forgetLeavesAKeyAnAdoptIsWorkingOn` pins.
 * 4. **Adopt answers the held persona.** An adopt that answers names its graph's persona and the key it
 *    was given ([adopted]), and no key is bound to two personas.
 *
 * The passkey prompt a mint waits on is [prompt], a [RecoveryKeySource] that touches a shared atomic.
 * Lincheck switches threads at shared-memory events rather than only at suspensions, so that touch is
 * where it can run a whole forget inside a mint's prompt: the shape of #4069.
 */
abstract class PersonaStoreLincheckHarness {
    private val scheme = FakeKeyScheme(Random(4072))
    private val medium = InMemoryDeviceKeyStore.Medium()
    private val keys = InMemoryDeviceKeyStore.over(medium, scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
    private val durable = InMemoryDurableStore()
    private val history = History()
    private val prompts = AtomicInteger()
    private val prompt = RecoveryKeySource { prompts.incrementAndGet(); RECOVERY }
    private val cancelledPrompt = RecoveryKeySource { prompts.incrementAndGet(); throw IllegalStateException("passkey prompt cancelled") }
    private val probe = Tally.probe()

    private val store: PersonaStore
    private val a: StoredPersona
    private val b: StoredPersona
    private val spare: PersonaDeviceKey
    private val signer: PersonaDeviceKey
    private val graphA: PersonaGraph
    private val graphB: PersonaGraph
    private val keysOfA: Set<DidKey>

    init {
        store = runNow { PersonaStore.open(durable, keys, scheme) }
        a = runNow { store.mint(Random(1)) }
        b = runNow { store.mint(Random(2)) }
        spare = runNow { keys.newPersonaKey() }
        signer = runNow { keys.newPersonaKey() }
        graphB = runNow { endorsed(b, spare) }
        graphA = runNow {
            endorsed(a, spare)
            // The signer's endorsement goes into a copy of A's graph, not into the store, so until a
            // merge or an adopt carries it there a forget of A finds the signer by its last statement
            // alone, and must take its pass with it (#4061).
            val held = checkNotNull(store.graph(a.id))
            val endorsement = held.endorse(a.key, signer.id, signer.sealingKey, DeviceRank.Trusted)
            val withSigner = held.mergeWith(listOf(checkNotNull((endorsement as? PersonaWrite.Written)?.statement)), scheme).graph
            // The signer endorses a key of its own, so its last statement names A while no persona
            // here holds it: the shape of a key a forget must erase and an adopt may be working on.
            val fresh = scheme.generate().id
            check(withSigner.endorse(signer, fresh, PersonaSealingKey(fresh.compressedPoint()), DeviceRank.Ordinary) is PersonaWrite.Written)
            withSigner
        }
        keysOfA = setOf(a.key.id, spare.id, signer.id)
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

    open suspend fun mint() = record(Op.MINT) {
        val minted = store.mint(Random(history.nextSeed()), listOf(prompt))
        Outcome.Persona(minted.id, minted.key.handle)
    }

    /** A mint whose passkey prompt is cancelled: it throws and leaves its key for the next [mint] to finish. */
    open suspend fun mintCancelled() = record(Op.MINT_CANCELLED) {
        store.mint(Random(history.nextSeed()), listOf(cancelledPrompt))
        error("a mint whose passkey prompt was cancelled answered")
    }

    open suspend fun adoptIntoA() = record(Op.ADOPT_A) { adopted(store.adopt(spare, graphA), graphA) }

    open suspend fun adoptIntoB() = record(Op.ADOPT_B) { adopted(store.adopt(spare, graphB), graphB) }

    open suspend fun adoptSignerIntoA() = record(Op.ADOPT_SIGNER) { adopted(store.adopt(signer, graphA), graphA, signer) }

    private fun adopted(result: StoredPersona?, graph: PersonaGraph, key: PersonaDeviceKey = spare): Outcome {
        result ?: return Outcome.Done
        check(result.id == graph.persona && result.key.handle == key.handle) { "adopt answered $result for ${graph.persona.value}" }
        return Outcome.Persona(result.id, result.key.handle)
    }

    open suspend fun mergeIntoA() = record(Op.MERGE_A) {
        store.merge(a.id, graphA.statements)
        Outcome.Done
    }

    open suspend fun forgetA() = record(Op.FORGET_A) {
        store.forget(a.id)
        Outcome.Done
    }

    open suspend fun forgetPersonas() = record(Op.FORGET_PERSONAS) {
        store.forgetPersonas()
        Outcome.Done
    }

    open suspend fun forgetAll() = record(Op.FORGET_ALL) {
        store.forgetAll()
        Outcome.Done
    }

    open suspend fun reclaimSpare() = record(Op.RECLAIM) {
        store.reclaimPending(spare.handle)
        Outcome.Done
    }

    open suspend fun personas() = record(Op.PERSONAS) {
        store.personas()
        Outcome.Done
    }

    open suspend fun pending() = record(Op.PENDING) {
        store.pending()
        Outcome.Done
    }

    /** The four invariants, after a scenario. Subclasses annotate an override with `@Validate`. */
    open fun checkInvariants(): Unit = runNow {
        val calls = history.calls()
        probe.validated(calls, prompts.get())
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
                check(record.current in liveHandles) { "the stored record of ${record.persona.value} names erased key ${record.current.value}\n$calls" }
            }
            // 4. No key is bound to two personas.
            val bound = decoded.records.flatMap { it.former + it.current }
            check(bound.size == bound.toSet().size) { "a key is bound to two personas: $bound\n$calls" }
        }

        // 2. One persona per successful mint.
        val mints = calls.filter { it.op == Op.MINT || it.op == Op.MINT_CANCELLED }
        val minted = mints.mapNotNull { (it.outcome as? Outcome.Persona)?.persona }
        check(minted.toSet().size == minted.size) { "two mints answered one persona\n$calls" }
        for (call in mints.filter { it.outcome is Outcome.Persona }) {
            val persona = (call.outcome as Outcome.Persona).persona
            if (calls.none { it.op.forgets && it.end > call.start }) {
                check(store.personas().any { it.id == persona }) { "minted ${persona.value} is not held\n$calls" }
            }
        }
        val unexplained = reopened.personas().map { it.id }.filter { it != a.id && it != b.id && it !in minted }
        check(unexplained.size <= mints.size - minted.size) {
            "a fresh open finds ${unexplained.size} personas no successful mint made, from ${mints.size - minted.size} that did not answer\n$calls"
        }

        // 3. Nothing names a forgotten persona after its forget returns.
        for (forget in calls.filter { it.op.forgets && it.outcome == Outcome.Done }) {
            val covered = when (forget.op) {
                Op.FORGET_A -> setOf(a.id)
                else -> setOf(a.id, b.id) + calls.filter { it.end < forget.start }.mapNotNull { (it.outcome as? Outcome.Persona)?.persona }
            }
            for (persona in covered) {
                // An adopt that answered the persona after the forget began may have bound it again,
                // legitimately, once the forget finished: then the persona is held now. One the
                // forget erased after all is checked like any other.
                val readopted = calls.any { it.op.adopts && it.end > forget.start && (it.outcome as? Outcome.Persona)?.persona == persona }
                if (readopted && store.personas().any { it.id == persona }) continue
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

    private suspend fun record(op: Op, block: suspend () -> Outcome) {
        val start = history.begin()
        val outcome = try {
            block()
        } catch (cancelled: CancellationException) {
            // Lincheck cancelling a suspended call: recorded, since a cancelled mint may leave its key, and rethrown.
            history.end(op, start, Outcome.Cancelled)
            throw cancelled
        } catch (refusal: IllegalStateException) {
            Outcome.Refused(refusal.message.orEmpty())
        } catch (refusal: IllegalArgumentException) {
            Outcome.Refused(refusal.message.orEmpty())
        }
        history.end(op, start, outcome)
    }

    /** What one operation call did: its interval on [History]'s clock, and its outcome. */
    class Call(val op: Op, val start: Int, val end: Int, val outcome: Outcome) {
        override fun toString(): String = "$op[$start..$end] $outcome"
    }

    sealed interface Outcome {
        data object Done : Outcome

        data object Cancelled : Outcome

        data class Persona(val persona: PersonaId, val handle: PersonaKeyHandle) : Outcome

        data class Refused(val failure: String) : Outcome
    }

    enum class Op(val forgets: Boolean = false, val adopts: Boolean = false) {
        MINT, MINT_CANCELLED, ADOPT_A(adopts = true), ADOPT_B(adopts = true), ADOPT_SIGNER(adopts = true), MERGE_A, FORGET_A(forgets = true),
        FORGET_PERSONAS(forgets = true), FORGET_ALL(forgets = true), RECLAIM, PERSONAS, PENDING,
    }

    /**
     * The calls made, on a logical clock. Lincheck ignores this class, so it adds no thread switches;
     * the store calls run between [begin] and [end], outside it, where Lincheck sees them.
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

    /**
     * What one invocation's validation saw. Lincheck restores, after each invocation, the static state
     * the invocation wrote, so a static counter bumped from [checkInvariants] reads zero after a green
     * run. A probe is made in the constructor, which Lincheck runs outside the invocation, and the
     * validation reaches it through the test instance rather than through a static, so its writes stay.
     */
    class Probe {
        @Volatile var validations = 0
        @Volatile var prompts = 0
        @Volatile var calls: List<Op> = emptyList()

        fun validated(made: List<Call>, promptsSeen: Int) {
            validations++
            prompts = promptsSeen
            calls = made.map { it.op }
        }
    }

    /** Every [Probe] of the current run, one per test instance Lincheck made. */
    object Tally {
        private val probes = ConcurrentLinkedQueue<Probe>()

        fun probe(): Probe = Probe().also { probes += it }

        fun reset() = probes.clear()

        fun instances(): Int = probes.size

        fun validations(): Int = probes.sumOf { it.validations }

        fun prompts(): Int = probes.sumOf { it.prompts }

        fun calls(): Map<Op, Int> = Op.entries.associateWith { op -> probes.sumOf { probe -> probe.calls.count { it == op } } }
    }

    companion object {
        private val RECOVERY: DidKey = fakeDidKey(4072)

        /**
         * Model-checks [test] over [randomScenarios] generated scenarios plus [custom], with
         * [invocations] interleavings each, and asserts the run explored something: the invariants
         * were checked at least once per scenario, and every operation in [expected] ran.
         */
        fun runModelCheck(
            test: KClass<out PersonaStoreLincheckHarness>,
            expected: Set<Op>,
            randomScenarios: Int,
            invocations: Int,
            custom: List<DSLScenarioBuilder.() -> Unit> = emptyList(),
        ) {
            Tally.reset()
            Lincheck.runConcurrentTest(settings(randomScenarios, invocations, custom), test)
            val ran = Tally.calls()
            val validations = Tally.validations()
            println(
                "${test.simpleName}: ${Tally.instances()} test instances, $validations validations, " +
                    "${Tally.prompts()} passkey prompts; calls per operation $ran",
            )
            val scenarios = randomScenarios + custom.size
            assertTrue(validations >= scenarios, "rig: the invariants were checked $validations times for $scenarios scenarios")
            assertTrue(expected.all { (ran[it] ?: 0) > 0 }, "rig: every operation in $expected ran at least once: $ran")
            if (Op.MINT in expected) assertTrue(Tally.prompts() > 0, "rig: a mint reached its passkey prompt")
        }

        private fun settings(randomScenarios: Int, invocations: Int, custom: List<DSLScenarioBuilder.() -> Unit>) = LincheckSettings {
            scenarioGeneration {
                this.randomScenarios = randomScenarios
                invocationsPerScenario = invocations
                threads = 2
                operationsPerThread = 2
                operationsBefore = 1
                operationsAfter = 0
                verifier = EpsilonVerifier::class.java
                custom.forEach { addCustomScenario(it) }
            }
            modelChecking {
                analyzeStdLib = false
                // Pure computation over immutable values: a thread switch inside one cannot change
                // what it returns, and tracing every array write of a SHA-512 trips Lincheck's
                // livelock bound.
                addGuarantee(forClasses { it in PURE || PURE_PREFIXES.any(it::startsWith) }.allMethods().treatAsAtomic())
                // Bookkeeping, and the platform random behind handles and device ids.
                addGuarantee(forClasses { it in BOOKKEEPING || it.startsWith(RANDOM_PREFIX) }.allMethods().ignore())
            }
        }

        /**
         * Classes Lincheck runs as one step. None holds a lock, reads the key store or the durable
         * store, or publishes state: each computes a value from immutable inputs. The store, its key
         * store, its durable store and the coroutine `Mutex` stay analysed.
         */
        private val PURE = setOf(
            "us.tractat.kuilt.identity.PersonaStore\$State",
            "us.tractat.kuilt.identity.PersonaStore\$Entry",
            "us.tractat.kuilt.identity.PersonaStoreLayout",
            "us.tractat.kuilt.identity.StoredGrants",
        )
        private val PURE_PREFIXES = listOf(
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
        private val BOOKKEEPING = setOf(History::class.java.name, Tally::class.java.name)
        private const val RANDOM_PREFIX = "dev.whyoleg.cryptography.random."

        /** Runs [block], which must finish without suspending: every store here is uncontended when it runs. */
        fun <T> runNow(block: suspend () -> T): T {
            var outcome: Result<T>? = null
            block.startCoroutine(Continuation(EmptyCoroutineContext) { outcome = it })
            return checkNotNull(outcome) { "the call suspended, with nothing to resume it" }.getOrThrow()
        }
    }
}
