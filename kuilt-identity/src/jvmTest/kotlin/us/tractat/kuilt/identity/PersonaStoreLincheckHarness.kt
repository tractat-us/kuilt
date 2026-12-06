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
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.random.Random
import kotlin.reflect.KClass
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One device for Lincheck to model-check [PersonaStore] on, with the store's operations and the
 * invariants #4072 names. The test classes in `PersonaStoreLincheckTest.kt` choose which operations
 * Lincheck generates scenarios from, by annotating overrides of the operations here.
 *
 * Each invocation builds the device afresh: a [PersonaStore] over an [InMemoryDurableStore] and an
 * [InMemoryDeviceKeyStore], holding personas A and B, with a spare key that both A and B have
 * endorsed, a signer key whose endorsement only a copy of A's graph holds, and a pass to each of A's
 * keys.
 *
 * **Where Lincheck switches threads.** Under the Kover agent of `jvmTest`, where these classes ran until
 * #4116 took them out of every build, Lincheck cannot instrument [PersonaStore]: ASM fails on
 * the class (an irreducible control-flow graph in its coroutine state machines), so the store's own
 * reads of its state and its lock are not switch points. Lincheck switches inside what the store calls:
 * the key store, the durable store, the atomics and locks of both, and the passkey prompt. That still
 * puts a whole forget between a mint's `signNext` and its write, the shape of #4069. It also cannot
 * instrument `kotlinx.coroutines.sync.Mutex` or the Kotlin collection facades. [KNOWN_UNTRANSFORMED]
 * bounds the kuilt classes it skips, so a Lincheck or Kotlin upgrade cannot skip another silently.
 *
 * **No call is cancelled.** The test classes mark every operation `cancellableOnSuspension = false`.
 * Lincheck cancels a suspended call by reporting it `CANCELLED` and validating without resuming its
 * body, so the call's cleanup never runs: in the deep run an adopt cancelled on the store's lock left
 * its key held busy. That models a crash mid-call, not a cancel, so cancellation and #4046's
 * `NonCancellable` shield are not covered here.
 *
 * **Why invariants and not linearizability.** The store is not linearizable by design: while a
 * forget's mark stands every other change refuses, and no sequential run sees a mark between two
 * operations. So each operation accepts only the refusals the store documents for it ([Op.refusals]),
 * records what it did in [History], and never throws: the verifier accepts every result
 * ([EpsilonVerifier]). [checkInvariants] fails on any call recorded as unexpected, a throw or an answer
 * the operation does not document, and then checks, after each scenario:
 *
 * 1. **An erased key is never bound.** Every persona the store lists, and every record in its durable
 *    bytes, names a current key the key store still holds; so does a store opened afresh over copies.
 * 2. **One persona per successful mint.** Successful mints answer distinct personas, each still held
 *    unless a whole-device forget overlapped or followed it, and a fresh open finds no more personas
 *    beyond A, B and theirs than there were mints that did not answer.
 * 3. **Nothing names a forgotten persona after its forget returns**: not the store, a fresh open, any
 *    key's last statement or, for A, any pass. An adopt that answered the persona after the forget
 *    began exempts it only while the persona is held.
 * 4. **Adopt answers the held persona, and binds what it answered.** An adopt that answers names its
 *    graph's persona and its own key; that key ends bound to that persona or gone from the key store;
 *    and no key is bound to two personas.
 * 5. **Nothing is left half done** once every call has returned: no forget's mark, no key held busy
 *    ([PersonaStore.pending] is every unbound key), and the store lists what its durable bytes hold.
 */
abstract class PersonaStoreLincheckHarness {
    private val scheme = FakeKeyScheme(Random(4072))
    private val medium = InMemoryDeviceKeyStore.Medium()
    private val keys = InMemoryDeviceKeyStore.over(medium, scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
    private val durable = InMemoryDurableStore()
    private val history = History()
    private val prompts = AtomicInteger()
    private val prompt = RecoveryKeySource { prompts.incrementAndGet(); RecordedRecovery.P256(RECOVERY) }
    private val cancelledPrompt = RecoveryKeySource { prompts.incrementAndGet(); throw IllegalStateException(PROMPT_CANCELLED) }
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
            val endorsement = held.endorse(a.key, signer.id, signer.sealingKey, DeviceRank.Trusted, recoveryIndex = emptyList())
            val withSigner = held.mergeWith(listOf(checkNotNull((endorsement as? PersonaWrite.Written)?.statement)), scheme).graph
            // The signer endorses a key of its own, so its last statement names A while no persona
            // here holds it: the shape of a key a forget must erase and an adopt may be working on.
            val fresh = scheme.generate().id
            check(withSigner.endorse(signer, fresh, PersonaSealingKey(fresh.compressedPoint()), DeviceRank.Ordinary, recoveryIndex = emptyList()) is PersonaWrite.Written)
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
        val write = store.endorse(persona.id, persona.key, key.id, key.sealingKey, DeviceRank.Trusted)
        check(write is PersonaWrite.Written) { "endorse refused: $write" }
        return checkNotNull(store.graph(persona.id))
    }

    open suspend fun mint() = record(Op.MINT) {
        val minted = store.mint(history.nextRandom(), listOf(prompt))
        Outcome.Persona(minted.id, minted.key.handle)
    }

    /** A mint whose passkey prompt is cancelled: it throws and leaves its key for the next [mint] to finish. */
    open suspend fun mintCancelled() = record(Op.MINT_CANCELLED) {
        val minted = store.mint(history.nextRandom(), listOf(cancelledPrompt))
        Outcome.Unexpected("a mint whose passkey prompt was cancelled answered ${minted.id.value}")
    }

    open suspend fun adoptIntoA() = record(Op.ADOPT_A) { adopted(store.adopt(spare, graphA), graphA) }

    open suspend fun adoptIntoB() = record(Op.ADOPT_B) { adopted(store.adopt(spare, graphB), graphB) }

    open suspend fun adoptSignerIntoA() = record(Op.ADOPT_SIGNER) { adopted(store.adopt(signer, graphA), graphA, signer) }

    private fun adopted(result: StoredPersona?, graph: PersonaGraph, key: PersonaDeviceKey = spare): Outcome {
        result ?: return Outcome.Done
        if (result.id != graph.persona || result.key.handle != key.handle) {
            return Outcome.Unexpected("adopt answered ${result.id.value} under ${result.key.handle.value} for ${graph.persona.value} under ${key.handle.value}")
        }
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

    /** The invariants, after a scenario. Subclasses annotate an override with `@Validate`. */
    open fun checkInvariants(): Unit = runNow {
        val calls = history.calls()
        probe.validated(calls, prompts.get())
        val bytes = durable.read(PersonaStore.DEFAULT_STORE_KEY)
        val liveHandles = medium.handles().toSet()
        val reopened = reopenedCopy(bytes)
        val decoded = bytes?.let { checkNotNull(PersonaStoreLayout.decode(it)) { "the durable bytes do not decode" } }
        val records = decoded?.records.orEmpty()
        val ownerOf = records.flatMap { record -> (record.former + record.current).map { it to record.persona } }.toMap()

        // 0. Every call answered or refused as documented.
        val unexpected = calls.filter { it.outcome is Outcome.Unexpected }
        check(unexpected.isEmpty()) { "a call did what it does not document: $unexpected\n$calls" }

        // 1. An erased key is never bound.
        for (listed in store.personas() + reopened.personas()) {
            check(listed.key.handle in liveHandles) { "persona ${listed.id.value} is bound to erased key ${listed.key.handle.value}\n$calls" }
        }
        for (record in records) {
            check(record.current in liveHandles) { "the stored record of ${record.persona.value} names erased key ${record.current.value}\n$calls" }
        }

        // 2. One persona per successful mint.
        val mints = calls.filter { it.op == Op.MINT || it.op == Op.MINT_CANCELLED }
        val minted = mints.mapNotNull { (it.outcome as? Outcome.Persona)?.persona }
        check(minted.toSet().size == minted.size) { "two mints answered one persona\n$calls" }
        for (call in mints.filter { it.outcome is Outcome.Persona }) {
            val persona = (call.outcome as Outcome.Persona).persona
            if (calls.none { it.op.forgetsMinted && it.end > call.start }) {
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

        // 4. Adopt binds what it answered, and no key is bound to two personas.
        for (call in calls.filter { it.op.adopts }) {
            val answered = call.outcome as? Outcome.Persona ?: continue
            check(answered.handle !in liveHandles || ownerOf[answered.handle] == answered.persona) {
                "adopt answered ${answered.persona.value} under ${answered.handle.value}, which is kept but bound to ${ownerOf[answered.handle]?.value}\n$calls"
            }
        }
        val bound = records.flatMap { it.former + it.current }
        check(bound.size == bound.toSet().size) { "a key is bound to two personas: $bound\n$calls" }

        // 5. Nothing is left half done.
        check(decoded == null || (!decoded.wiping && !decoded.clearing && records.none { it.forgetting })) {
            "a forget's mark stands after every call returned: wiping=${decoded?.wiping} clearing=${decoded?.clearing} " +
                "forgetting=${records.filter { it.forgetting }.map { it.persona.value }}\n$calls"
        }
        // A key whose mint kept its plan is the next mint's, so it is unbound and not pending.
        val planned = decoded?.pending.orEmpty().map { it.handle }.toSet()
        check(planned.none { it in bound }) { "a plan on a bound key $planned\n$calls" }
        val unbound = liveHandles - bound.toSet() - planned
        check(store.pending().toSet() == unbound) { "pending ${store.pending()} is not every unbound key without a plan $unbound: a key is held busy\n$calls" }
        val listed = store.personas().map { it.id to it.key.handle }.toSet()
        check(listed == records.map { it.persona to it.current }.toSet()) { "the store lists $listed, its durable bytes ${records.map { it.persona to it.current }}\n$calls" }
    }

    /** A store opened over copies of the durable bytes and the persona keys, so opening changes nothing here. */
    private suspend fun reopenedCopy(bytes: ByteArray?): PersonaStore {
        val durableCopy = InMemoryDurableStore()
        if (bytes != null) durableCopy.write(PersonaStore.DEFAULT_STORE_KEY, bytes)
        val mediumCopy = InMemoryDeviceKeyStore.Medium().apply { restore(medium.snapshot()) }
        val keysCopy = InMemoryDeviceKeyStore.over(mediumCopy, scheme) { PersonaSealingKey(scheme.generate().id.compressedPoint()) }
        return PersonaStore.open(durableCopy, keysCopy, scheme)
    }

    /**
     * Runs [block] as one call of [op] and records it. A refusal [op] documents is recorded as one;
     * anything else is recorded as [Outcome.Unexpected], which [checkInvariants] fails on. An
     * operation must not throw it instead: Lincheck takes an operation's throw as its result, and
     * [EpsilonVerifier] accepts every result.
     */
    private suspend fun record(op: Op, block: suspend () -> Outcome) {
        val start = history.begin()
        val outcome = try {
            block()
        } catch (cancelled: CancellationException) {
            // Lincheck cancelling a suspended call: recorded, since a cancelled mint may leave its key, and rethrown.
            history.end(op, start, Outcome.Cancelled)
            throw cancelled
        } catch (refusal: IllegalStateException) {
            refused(op, refusal)
        } catch (refusal: IllegalArgumentException) {
            refused(op, refusal)
        } catch (unexpected: Throwable) {
            Outcome.Unexpected("$op threw $unexpected")
        }
        history.end(op, start, outcome)
    }

    private fun refused(op: Op, refusal: RuntimeException): Outcome {
        val message = refusal.message.orEmpty()
        return if (op.refusals.any { it in message }) Outcome.Refused(message) else Outcome.Unexpected("$op threw what it does not document: $refusal")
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

        /** A throw or an answer the operation does not document. */
        data class Unexpected(val what: String) : Outcome
    }

    /**
     * The operations, and the refusals each may answer with: substrings of the messages the store
     * documents for that call. [forgetsMinted] marks the forgets that can erase a persona a mint made.
     */
    enum class Op(
        val refusals: List<String> = emptyList(),
        val forgets: Boolean = false,
        val forgetsMinted: Boolean = false,
        val adopts: Boolean = false,
        val answers: Boolean = false,
    ) {
        MINT(MINT_REFUSALS, answers = true),
        MINT_CANCELLED(MINT_REFUSALS + PROMPT_CANCELLED),
        ADOPT_A(ADOPT_REFUSALS, adopts = true, answers = true),
        ADOPT_B(ADOPT_REFUSALS, adopts = true, answers = true),
        ADOPT_SIGNER(ADOPT_REFUSALS, adopts = true, answers = true),
        MERGE_A(listOf(MARKED, NOT_HELD)),
        FORGET_A(listOf(MARKED), forgets = true),
        FORGET_PERSONAS(listOf(WIPING), forgets = true, forgetsMinted = true),
        FORGET_ALL(forgets = true, forgetsMinted = true),
        RECLAIM(listOf(BUSY, NOT_PENDING)),
        PERSONAS,
        PENDING,
    }

    /**
     * The calls made, on a logical clock, and each mint's salt source. The store calls run between
     * [begin] and [end]. The `ignore` guarantee in [settings] names this class, but Lincheck's trace of
     * the deep run shows it analysed, so its atomics may add switch points between calls: more
     * interleavings, none that changes what a call does.
     */
    class History {
        private val clock = AtomicInteger()
        private val next = AtomicInteger()

        /**
         * Made before the invocation: a [Random]'s constructor discards 64 draws in a loop, which
         * Lincheck's deep run reported as a livelock when a mint made one. Five operations a scenario
         * at most, so eight is room to spare.
         */
        private val salts = List(8) { Random(101 + it) }
        private val calls = ConcurrentLinkedQueue<Call>()

        /** A seeded salt source no other call of this invocation draws from. */
        fun nextRandom(): Random = salts[next.getAndIncrement()]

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
        @Volatile var calls: List<Call> = emptyList()

        fun validated(made: List<Call>, promptsSeen: Int) {
            validations++
            prompts = promptsSeen
            calls = made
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

        fun calls(): Map<Op, Int> = Op.entries.associateWith { op -> probes.sumOf { probe -> probe.calls.count { it.op == op } } }

        fun answered(): Map<Op, Int> =
            Op.entries.associateWith { op -> probes.sumOf { probe -> probe.calls.count { it.op == op && it.outcome is Outcome.Persona } } }

        fun cancelled(): Int = probes.sumOf { probe -> probe.calls.count { it.outcome == Outcome.Cancelled } }
    }

    /**
     * How hard one run looks: [randomScenarios] generated scenarios at [perRandom] invocations each,
     * then each custom scenario at [perCustom].
     */
    class Budget(val randomScenarios: Int, val perRandom: Int, val perCustom: Int) {
        override fun toString(): String = "$randomScenarios random × $perRandom, custom × $perCustom"
    }

    companion object {
        private val RECOVERY: DidKey = fakeDidKey(4072)

        /**
         * The budget of the classes `jvmTest` ran until #4116 took them out of every build: by hand
         * now, through `personaStoreLincheckDeep` with `-Ppersona.lincheck.tests`. It checks what
         * breaks in a handful of interleavings, too small to find a race. It runs every operation and every custom pair, validates each invocation,
         * and fails when the store answers what it does not document, leaves a key busy or a mark
         * standing, or keeps a forgotten persona: a mutant of each was red at this budget. It does
         * not catch a regression of #4069: with the mint's forget epoch removed Lincheck first broke
         * an invariant at invocation 79 to 110 of a mint against a whole-device forget, and only
         * [DEEP] runs that far. Each invocation costs about 0.1 s on a 16-core Mac and four times that
         * on a CI runner, where `:kuilt-identity:jvmTest` was already 6 to 13 minutes of its 15
         * before Lincheck (#4072).
         */
        val DEFAULT = Budget(randomScenarios = 2, perRandom = 5, perCustom = 5)

        /** The `-Ppersona.modelcheck.deep=true` run, `personaStoreLincheckDeep`: where races are hunted. */
        val DEEP = Budget(randomScenarios = 40, perRandom = 300, perCustom = 2_500)

        /** Lincheck's own log, where it names each class it could not instrument. Set before Lincheck loads. */
        private val LINCHECK_LOG: File = File.createTempFile("lincheck", ".log").also {
            it.deleteOnExit()
            System.setProperty("lincheck.logFile", it.path)
        }

        /** The kuilt classes Lincheck 4.0 cannot instrument, outside the test classes themselves. */
        val KNOWN_UNTRANSFORMED = setOf("us/tractat/kuilt/identity/PersonaStore", "us/tractat/kuilt/identity/Inception\$Companion")

        /**
         * Model-checks [test] at [budget] over its random scenarios and [custom], and asserts the run
         * explored what it claims: one validation per invocation, at least the budget's invocations,
         * every operation in [expected] run, and each operation that answers a persona answering one.
         */
        fun runModelCheck(
            test: KClass<out PersonaStoreLincheckHarness>,
            expected: Set<Op>,
            budget: Budget,
            custom: List<DSLScenarioBuilder.() -> Unit> = emptyList(),
        ) {
            Tally.reset()
            if (budget.randomScenarios > 0) Lincheck.runConcurrentTest(settings(budget.randomScenarios, budget.perRandom, emptyList()), test)
            if (custom.isNotEmpty()) Lincheck.runConcurrentTest(settings(0, budget.perCustom, custom), test)
            val ran = Tally.calls()
            val answered = Tally.answered()
            val validations = Tally.validations()
            val floor = budget.randomScenarios * budget.perRandom + custom.size * budget.perCustom
            println(
                "${test.simpleName} at $budget: ${Tally.instances()} test instances, $validations validations, ${Tally.prompts()} passkey prompts, " +
                    "${Tally.cancelled()} cancelled calls; calls per operation $ran; answers $answered",
            )
            assertAll(
                { assertEquals(Tally.instances(), validations, "rig: every test instance Lincheck made was validated") },
                { assertTrue(validations >= floor, "rig: $validations validations, fewer than the $floor invocations of $budget") },
                { assertTrue(expected.all { (ran[it] ?: 0) > 0 }, "rig: every operation in $expected ran at least once: $ran") },
                {
                    val answering = expected.filter { it.answers }
                    assertTrue(answering.all { (answered[it] ?: 0) > 0 }, "rig: each of $answering answered a persona at least once: $answered")
                },
                { if (Op.MINT in expected) assertTrue(Tally.prompts() > 0, "rig: a mint reached its passkey prompt") },
                { assertUntransformedAsKnown() },
            )
        }

        /**
         * The kuilt classes Lincheck logged it could not instrument are among [KNOWN_UNTRANSFORMED] and
         * the Lincheck test classes: a class newly skipped drops switch points silently.
         *
         * One-sided on purpose. In `jvmTest` Lincheck logs exactly [KNOWN_UNTRANSFORMED]; in
         * `personaStoreLincheckDeep`, on the same classpath, it logged no kuilt class at all, for a
         * reason not established. So whether [PersonaStore] is instrumented may differ between the two
         * runs, and a check for equality would fail one of them.
         */
        private fun assertUntransformedAsKnown() {
            val skipped = LINCHECK_LOG.readLines()
                .mapNotNull { Regex("Unable to transform (us/tractat/\\S+?),").find(it)?.groupValues?.get(1) }
                .filterNot { "Lincheck" in it }
                .toSet()
            assertTrue(KNOWN_UNTRANSFORMED.containsAll(skipped), "Lincheck could not instrument ${skipped - KNOWN_UNTRANSFORMED}; see $LINCHECK_LOG")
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
                // Lincheck takes a loop past 50 iterations for a hang. A thread waiting on the key
                // store's lock spins once per switch while the holder walks a 32-character handle,
                // and the deep run reported that wait as a livelock. Nothing here loops unboundedly.
                loopDetection { loopBound = 1_000 }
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
         * store, or publishes state: each computes a value from immutable inputs. The key store, the
         * durable store and their locks stay analysed.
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

private const val PROMPT_CANCELLED = "passkey prompt cancelled"
private const val MARKED = "every persona on this device is being forgotten"
private const val WIPING = "every persona and the device key are being forgotten"
private const val FORGET_RAN = "a forget ran while this mint was under way"

/**
 * The in-memory key store's refusals of a key a forget erased, before or while it signed: how "a
 * forget that runs while a mint is under way wins" on [PersonaStore.mint] reaches the caller.
 */
private const val FORGOTTEN_WHILE_SIGNING = "was forgotten or restored while it signed"
private const val FORGOTTEN = "has been forgotten"
private val MINT_REFUSALS = listOf(MARKED, FORGET_RAN, FORGOTTEN_WHILE_SIGNING, FORGOTTEN)
private const val BUSY = "is being minted, adopted or reclaimed already"
private const val NOT_HELD = "this device does not hold persona"
private const val NOT_PENDING = "it is not pending"
private val ADOPT_REFUSALS = listOf(MARKED, BUSY, "is being forgotten", "is bound to", "is not one of this store's keys", "a forget ran while this adopt was under way")
