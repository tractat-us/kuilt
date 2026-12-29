package us.tractat.kuilt.conformance

import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.raft.ClientId
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.ConfigPayload
import us.tractat.kuilt.raft.DedupKey
import us.tractat.kuilt.raft.LeaderForTerm
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftStorage
import us.tractat.kuilt.raft.SnapshotMeta
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Reusable contract test suite for [RaftStorage] implementations.
 *
 * Subclass and implement [newStorage] and [reopen] to bind any storage under test.
 * Every [Test] in this class encodes a required invariant of the [RaftStorage]
 * contract — a conforming implementation must pass all of them.
 *
 * Lives in `commonMain` of `:kuilt-conformance` (not a module's `commonTest`)
 * so every storage adapter can subclass it from its own test source set.
 *
 * ```kotlin
 * class SqliteRaftStorageConformanceTest : RaftStorageConformanceSuite() {
 *     override suspend fun newStorage(): RaftStorage = SqliteRaftStorage(inMemoryDb())
 *     override suspend fun reopen(storage: RaftStorage): RaftStorage =
 *         SqliteRaftStorage((storage as SqliteRaftStorage).closeAndReopenTheSameFile())
 * }
 * ```
 *
 * [newStorage] must return a **fresh, empty** instance on every call — term `0`,
 * no vote, no established leader, empty log. [reopen] must return a **second handle onto the
 * medium the given instance wrote to**, which is what makes the durability half of this contract
 * checkable at all (#2301).
 *
 * ## Faithfulness, not validation (#1922)
 *
 * Since #1887 the engine refuses to start (`CorruptDurableStateException`) on durable state it cannot
 * believe: a term, snapshot baseline, or restored entry outside `0..2^60`, a log with a gap, or terms
 * that decrease along the log. This suite exists so an adapter bug of that class surfaces at the
 * adapter's own test time rather than at a consumer's startup — for kuilt's own
 * `DurableStoreRaftStorage` (bound by `DurableStoreRaftStorageConformanceTest` and its three
 * platform-medium siblings) as much as for a consumer's.
 *
 * The line this suite holds: it may require an adapter to **round-trip faithfully** the values the
 * engine's restore checks make load-bearing; it may **not** require it to **reject garbage it was never
 * given**. The adapter is not the validation point — the engine is. So every assertion below writes a
 * value the engine's checks *admit*, and requires it back unchanged. None asserts that an adapter
 * rejects, clamps, or repairs anything.
 */
public abstract class RaftStorageConformanceSuite {

    /**
     * Returns a fresh, empty [RaftStorage] instance.
     *
     * Called once per test — each test drives its own independent storage.
     * The instance must start with `term() == 0L`, `votedFor() == null`,
     * `leaderForTerm() == null`, and `entries() == emptyList()`.
     *
     * `suspend`, because opening a durable medium is a suspending act: an adapter over a
     * [us.tractat.kuilt.store.DurableStore] has to *read* the medium before it can answer a single
     * one of the four values above, and there is no sound non-suspending way to do that. The
     * alternative — a constructor that assumes an empty medium — is not a shortcut but a data-loss
     * bug: an adapter that skipped the read would answer `entries() == emptyList()` for a medium
     * holding a log, and its first `appendEntries` would then write that empty log back over it.
     * [DurableStoreConformanceSuite.newStore] has been `suspend` for the same reason since it was
     * written; this hook was not only because the sole implementation at the time had a
     * non-suspending constructor.
     *
     * Every call site is already inside a `runTest { }` body, so nothing but the modifier changed.
     */
    public abstract suspend fun newStorage(): RaftStorage

    /**
     * A **new handle onto the same durable medium** [storage] wrote to — what a process restart
     * hands back. Reopening the file, re-running the decoder, re-issuing the `SELECT`: whatever
     * "come back after a crash" means for this implementation, performed deterministically.
     *
     * ## Why this is not nullable (#2301)
     *
     * [RaftStorage]'s own contract opens with *"durable state that a Raft node must persist to
     * survive restarts"*, and until this hook existed **no property in this suite obtained a second
     * handle onto anything**. Every read-back above is off the same live object that just took the
     * write, so an adapter that buffers each write in a `HashMap` and flushes on `close()` — or
     * never — passes all of them, as does one whose write is an `INSERT` with no `COMMIT`, as does
     * the `NSUserDefaults`-without-`synchronize()` shape [RaftStorage.saveTermAndVotedFor]'s KDoc
     * warns about **by name**.
     *
     * An `if (cannotReopen) return` opt-out would move that vacuity one level up, where it is
     * harder to see: the suite would go green for an adapter that never crossed its own
     * encode/decode boundary at all. There is no adapter for which the state is unreachable —
     * a durable one reopens its medium, and an in-memory one models a restart by rebuilding a
     * fresh instance from what its **public read surface** reports.
     *
     * ## What the reference must not do, and what this suite can and cannot check
     *
     * **Rebuild through the public read surface; never copy fields.** A reopen that aliases the
     * original's internals makes both handles move together — the two sides agree by construction
     * and the property is a tautology dressed as durability, which is precisely the shape #2240
     * shipped twice one module over. `InMemoryRaftStorage` keeps all five of its fields private, so
     * a field-copying reopen is not even writable from a subclass here; that is structure doing the
     * work rather than a convention.
     *
     * The suite checks the one half of that it can: every property below asserts, before anything
     * else, that what came back is a **different object** (see [reopened]), so an implementation
     * returning `this` fails loudly instead of passing quietly. What it **cannot** detect, stated
     * plainly: a thin wrapper delegating every call to the original object is indistinguishable
     * from a genuine reopen through this contract, because nothing in [RaftStorage] exposes the
     * medium. That residual is narrow — it takes deliberate effort to write — and the alternative
     * (a `medium()` accessor on the contract, invented so a test could check it) would put a knob
     * in the interface that no consumer asked for.
     *
     * ## Mutation receipt
     *
     * Measured over `:kuilt-conformance:jvmTest --tests "*InMemoryRaftStorageConformanceTest*"`
     * (36 tests, green at baseline). Each mutation applied alone, reverted, the revert verified with
     * `git status`; the results XML deleted before every run and the log grepped for compile errors,
     * because a mutation that does not compile leaves Gradle serving the previous run's XML and
     * fabricates a plausible copy of the row above it.
     *
     * | Mutation | Reds |
     * |---|---|
     * | **Fixture:** `reopen` returns the instance it was given | the **precondition** in all five — no durability assertion is reached |
     * | **Fixture:** `reopen` returns a fresh empty storage | [termAndVoteSurviveAReopen] (3 of its 4), [theEstablishedLeaderSurvivesAReopen], [theLogSurvivesAReopenWhole], [theSnapshotSurvivesAReopen] |
     * | **Fixture:** drop the term/vote restore | [termAndVoteSurviveAReopen] only (3 of 4) |
     * | **Fixture:** drop the pin restore | [theEstablishedLeaderSurvivesAReopen] only |
     * | **Fixture:** drop the log restore | [theLogSurvivesAReopenWhole] only |
     * | **Fixture:** drop the snapshot restore | [theSnapshotSurvivesAReopen] only |
     * | **Fixture, synthetic:** resurrect a cleared vote (`storage.votedFor() ?: NodeId("node-a")`) | one assertion in [termAndVoteSurviveAReopen], one in [anUnwrittenMediumReopensEmpty] |
     * | **Production:** drop `currentTerm = term` in `InMemoryRaftStorage.saveTermAndVotedFor` | [termAndVoteSurviveAReopen] **and four pre-existing properties** |
     *
     * **Scope of "and nothing else", which is two different claims here.** Rows 1–7 mutate the
     * reference *subclass*, which nothing outside this one test class references, so their
     * confinement is **structural** rather than measured — no other test could see them. Row 8
     * mutates production `InMemoryRaftStorage`, which also backs `:kuilt-raft`, `:kuilt-raft-test`,
     * `:kuilt-cluster`, `:kuilt-game` and `examples`; it was measured **only within
     * `InMemoryRaftStorageConformanceTest`**, so its true blast radius is larger than the entry
     * says, not smaller. That cuts the way the row already argues, and it is written down because
     * "reds nothing else" is the kind of claim that gets read as measured when it was assumed.
     *
     * **Row 7 is synthetic** — `InMemoryRaftStorage` has no NULL column to omit, so the bug it
     * models cannot exist in the reference; the mutation puts it in the reopen by hand. It stays in
     * the table because it is the *only* thing measured that moves the cleared-vote assertion, and
     * an assertion nothing has ever reddened is an assertion nobody has checked.
     *
     * **The fixture rows were the load-bearing ones, and that was the finding rather than a dodge.**
     * When they were measured, the reference's own `reopen` was the closest this tree had to an
     * adapter's persistence layer — mutating it *was* mutating the thing under test. Rows 3 to 6 are
     * what make these five properties per-record rather than one property counted five times.
     *
     * **The last row is blast radius, not discrimination, and no production row over the reference
     * could be otherwise.** The reference's reopen reads through the same public surface the
     * same-handle properties read, so every mutation of `InMemoryRaftStorage` that reaches a restart
     * property reaches an older one first. Said outright: over `InMemoryRaftStorage` *alone*, these
     * five properties add no discriminating power at all.
     *
     * ## The adapter that closed the gap (#2750)
     *
     * The paragraph above used to end *"they discriminate over the adapters that do not exist in this
     * tree"*. That sentence was the whole of #2247's thesis and it is now **false**: `:kuilt-raft`
     * ships `DurableStoreRaftStorage`, and `DurableStoreRaftStorageConformanceTest` binds this suite
     * to it over an `InMemoryDurableStore`, with three more subclasses in `:kuilt-store` binding it
     * over the real file, Apple and IndexedDB media. Those fixtures do what the reference structurally
     * cannot: `reopen` throws the handle away and decodes the medium again.
     *
     * So the restart properties now have measured discriminating power over **production** code.
     * There are **eight** of them — every property that calls `reopened(…)`, which is the five the
     * table above was written against plus the three added since (#2302); the "five" in the
     * paragraphs above is left as it was measured rather than silently restated.
     *
     * These rows are the receipt — measured over `:kuilt-conformance:jvmTest` and
     * `:kuilt-store:jvmTest` (42 tests each, `failures=0` at baseline), one mutation at a time,
     * reverted after, with the results XML deleted before every run and the log checked for compile
     * errors (a mutation that does not compile leaves Gradle serving the previous run's XML):
     *
     * | Mutation in `DurableStoreRaftStorage` | Reds in **each** 42-test subclass |
     * |---|---|
     * | `appendEntries` updates memory and skips the `raft/log` write | [theLogSurvivesAReopenWhole], [logEntryInternalFields_surviveAReopen] |
     * | `saveTermAndVotedFor` writes the term and leaves the previous vote in the record | [termAndVoteSurviveAReopen], [saveTermAndVotedFor_persistsBoth], [saveTermAndVotedFor_doesNotDisturbTheEstablishedLeader] |
     * | `open` ignores `raft/snapshot` | [theSnapshotSurvivesAReopen], [theSnapshotConfigSurvivesAReopen], [saveSnapshot_overwritesThePriorSnapshotWhole] |
     *
     * The first row is the one worth reading twice: it is precisely the "buffers each write in a
     * `HashMap` and flushes on `close()` — or never" adapter this hook's own argument above says
     * nothing else in the suite could catch, and both properties that red on it are restart
     * properties.
     *
     * **The two fixture arms were re-measured against the new subclass too**, so the rows above are
     * not resting on a fixture that had stopped discriminating: a `reopen` returning
     * `open(freshEmptyStore)` reds **7 of those 8** — every one but
     * [anUnwrittenMediumReopensEmpty], which has no state to lose and so cannot tell a fresh empty
     * store from a faithful reopen — and one returning the instance it was given reds **8 of 8**,
     * the extra one being [anUnwrittenMediumReopensEmpty] reached through the `assertNotSame`
     * precondition rather than through any durability assertion.
     *
     * **Row 2 reds 3 of 4 assertions, not 4** — the cleared-vote arm survives it, because a fresh
     * empty storage happens to have no vote either. Row 7 is the mutation that reds *that* arm, and
     * it is in the table for exactly that reason: without it the arm would be an assertion no
     * measurement had ever moved.
     */
    protected abstract suspend fun reopen(storage: RaftStorage): RaftStorage

    // ── Term / vote ──────────────────────────────────────────────────────────

    @Test
    public fun initialTermIsZero(): TestResult = runTest {
        assertEquals(0L, newStorage().term())
    }

    @Test
    public fun initialVotedForIsNull(): TestResult = runTest {
        assertNull(newStorage().votedFor())
    }

    @Test
    public fun savesAndLoadsTerm(): TestResult = runTest {
        val storage = newStorage()
        storage.saveTerm(7L)
        assertEquals(7L, storage.term())
    }

    @Test
    public fun savesAndLoadsVotedFor(): TestResult = runTest {
        val storage = newStorage()
        storage.saveVotedFor(NodeId("node-1"))
        assertEquals(NodeId("node-1"), storage.votedFor())
    }

    @Test
    public fun saveVotedForNull_clearsVote(): TestResult = runTest {
        val storage = newStorage()
        storage.saveVotedFor(NodeId("node-1"))
        storage.saveVotedFor(null)
        assertNull(storage.votedFor())
    }

    // ── saveTermAndVotedFor atomicity ────────────────────────────────────────

    /**
     * Verifies the §5.1/§5.2 atomicity contract: after [RaftStorage.saveTermAndVotedFor]
     * both `term` and `votedFor` are visible together. Persistent implementations
     * must write both in a single transaction so a mid-write crash cannot leave
     * a node with an advanced term but stale vote (or vice-versa), which would
     * allow it to vote twice in the same term.
     */
    @Test
    public fun saveTermAndVotedFor_persistsBoth(): TestResult = runTest {
        val storage = newStorage()
        storage.saveTermAndVotedFor(5L, NodeId("node-a"))
        val term = storage.term()
        val votedFor = storage.votedFor()
        assertAll(
            { assertEquals(5L, term, "term must be persisted") },
            { assertEquals(NodeId("node-a"), votedFor, "votedFor must be persisted") },
        )
    }

    @Test
    public fun saveTermAndVotedFor_withNullVote(): TestResult = runTest {
        val storage = newStorage()
        storage.saveTermAndVotedFor(7L, null)
        val term = storage.term()
        val votedFor = storage.votedFor()
        assertAll(
            { assertEquals(7L, term, "term must be persisted") },
            { assertNull(votedFor, "votedFor must be null") },
        )
    }

    @Test
    public fun saveTermAndVotedFor_overwritesPriorVote(): TestResult = runTest {
        val storage = newStorage()
        storage.saveTermAndVotedFor(3L, NodeId("node-a"))
        storage.saveTermAndVotedFor(4L, null)
        val term = storage.term()
        val votedFor = storage.votedFor()
        assertAll(
            { assertEquals(4L, term, "term must be updated") },
            { assertNull(votedFor, "prior vote must be cleared") },
        )
    }

    // ── Log ─────────────────────────────────────────────────────────────────

    @Test
    public fun entriesOnEmptyLog_isEmpty(): TestResult = runTest {
        assertEquals(emptyList(), newStorage().entries())
    }

    @Test
    public fun appendsAndRetrievesEntries(): TestResult = runTest {
        val storage = newStorage()
        val toAppend = listOf(
            LogEntry(index = 1L, term = 1L, command = byteArrayOf(1)),
            LogEntry(index = 2L, term = 1L, command = byteArrayOf(2)),
            LogEntry(index = 3L, term = 2L, command = byteArrayOf(3)),
        )
        storage.appendEntries(toAppend)
        val retrieved = storage.entries()
        // List-shaped, not `retrieved[0]`/`[1]`/`[2]`: a storage that drops an entry makes those
        // throw IndexOutOfBoundsException. Since #2283 that no longer costs the sibling diagnoses —
        // `assertAll` carries them along on it — but the implementor still reads the throw first,
        // where a named count/content failure prints both sides outright.
        assertAll(
            { assertEquals(3, retrieved.size, "should have 3 entries") },
            { assertEquals(listOf(1L, 2L, 3L), retrieved.map { it.index }, "every appended index, in order") },
            { assertEquals(toAppend, retrieved, "every appended entry round-trips whole, in order") },
        )
    }

    @Test
    public fun entriesFromIndex_filters(): TestResult = runTest {
        val storage = newStorage()
        storage.appendEntries(
            listOf(
                LogEntry(index = 1L, term = 1L, command = byteArrayOf(1)),
                LogEntry(index = 2L, term = 1L, command = byteArrayOf(2)),
                LogEntry(index = 3L, term = 2L, command = byteArrayOf(3)),
            )
        )
        val fromTwo = storage.entries(fromIndex = 2L)
        assertAll(
            { assertEquals(2, fromTwo.size, "entries from index 2 should have 2 items") },
            { assertEquals(listOf(2L, 3L), fromTwo.map { it.index }, "entries(fromIndex = 2) yields indices 2 and 3, in order") },
        )
    }

    @Test
    public fun truncateFrom_removesTailEntries(): TestResult = runTest {
        val storage = newStorage()
        storage.appendEntries(
            listOf(
                LogEntry(index = 1L, term = 1L, command = byteArrayOf(1)),
                LogEntry(index = 2L, term = 1L, command = byteArrayOf(2)),
                LogEntry(index = 3L, term = 2L, command = byteArrayOf(3)),
            )
        )
        storage.truncateFrom(2L)
        val remaining = storage.entries()
        assertAll(
            { assertEquals(1, remaining.size, "only index 1 should remain") },
            { assertEquals(listOf(1L), remaining.map { it.index }, "the surviving entry is index 1") },
        )
    }

    @Test
    public fun truncateFrom_belowAllEntries_clearsLog(): TestResult = runTest {
        val storage = newStorage()
        storage.appendEntries(
            listOf(
                LogEntry(index = 1L, term = 1L, command = byteArrayOf(1)),
                LogEntry(index = 2L, term = 1L, command = byteArrayOf(2)),
                LogEntry(index = 3L, term = 2L, command = byteArrayOf(3)),
            )
        )
        storage.truncateFrom(1L)
        assertEquals(emptyList(), storage.entries())
    }

    @Test
    public fun appendAfterTruncate_works(): TestResult = runTest {
        val storage = newStorage()
        storage.appendEntries(
            listOf(
                LogEntry(index = 1L, term = 1L, command = byteArrayOf(1)),
                LogEntry(index = 2L, term = 1L, command = byteArrayOf(2)),
                LogEntry(index = 3L, term = 2L, command = byteArrayOf(3)),
            )
        )
        storage.truncateFrom(2L)
        val replacement = LogEntry(index = 2L, term = 3L, command = byteArrayOf(99))
        storage.appendEntries(listOf(replacement))
        val entries = storage.entries()
        assertAll(
            { assertEquals(2, entries.size, "should have 2 entries after re-append") },
            { assertEquals(listOf(1L, 2L), entries.map { it.index }, "the head survives and the tail is re-appended") },
            { assertEquals(listOf(replacement), entries.drop(1), "the replacement entry sits at index 2") },
        )
    }

    // ── Numeric faithfulness at the engine's plausibility edges (#1922) ───────

    /**
     * Mirrors `RaftEngine.checkedRestoredTerm` (#1855): the engine admits a restored
     * `storage.term()` in `0..`[MAX_PLAUSIBLE] and refuses to start outside it.
     *
     * A term is a `Long` and both endpoints are admitted, so an adapter whose term column cannot
     * hold one — a 32-bit integer, a `REAL`/`Double`, a JSON number in a JS-backed store — silently
     * hands the engine a different node identity than the one it persisted, which is a double-vote
     * in a term the node has forgotten (§5.2).
     */
    @Test
    public fun savesAndLoadsTerm_atPlausibilityEdges(): TestResult = runTest {
        val zero = newStorage().also { it.saveTerm(0L) }.term()
        val belowCeiling = newStorage().also { it.saveTerm(MAX_PLAUSIBLE - 1L) }.term()
        val ceiling = newStorage().also { it.saveTerm(MAX_PLAUSIBLE) }.term()
        assertAll(
            { assertEquals(0L, zero, "term 0 must round-trip") },
            { assertEquals(MAX_PLAUSIBLE - 1L, belowCeiling, "term ${MAX_PLAUSIBLE - 1L} must round-trip exactly") },
            { assertEquals(MAX_PLAUSIBLE, ceiling, "term $MAX_PLAUSIBLE must round-trip exactly") },
        )
    }

    /**
     * The [RaftStorage.saveTermAndVotedFor] half of [savesAndLoadsTerm_atPlausibilityEdges] — the
     * atomic writer the engine actually uses at every term-advance site, so it is the path a lossy
     * term column is reached through in practice.
     */
    @Test
    public fun saveTermAndVotedFor_persistsTermAtPlausibilityEdges(): TestResult = runTest {
        val zero = newStorage().also { it.saveTermAndVotedFor(0L, null) }.term()
        val belowCeiling = newStorage()
            .also { it.saveTermAndVotedFor(MAX_PLAUSIBLE - 1L, NodeId("node-a")) }
            .term()
        val ceiling = newStorage().also { it.saveTermAndVotedFor(MAX_PLAUSIBLE, NodeId("node-a")) }.term()
        assertAll(
            { assertEquals(0L, zero, "term 0 must round-trip") },
            { assertEquals(MAX_PLAUSIBLE - 1L, belowCeiling, "term ${MAX_PLAUSIBLE - 1L} must round-trip exactly") },
            { assertEquals(MAX_PLAUSIBLE, ceiling, "term $MAX_PLAUSIBLE must round-trip exactly") },
        )
    }

    // ── Per-term leader identity (#1900) ─────────────────────────────────────

    @Test
    public fun leaderForTermBeforeAnySave_isNull(): TestResult = runTest {
        assertNull(
            newStorage().leaderForTerm(),
            "a storage that has never established a leader must report none, not a zero-term sentinel",
        )
    }

    /**
     * The round trip §3.10 sender-authentication rests on: `RaftEngine` restores this record on start-up
     * and refuses a `TimeoutNow` from anyone but the [LeaderForTerm.leaderId] it names, so **both** halves
     * must come back exactly as written.
     *
     * The term half is the one an adapter is most likely to lose, and losing it is worse than losing the
     * whole record: the engine decides relevance by comparing the stored term to its own, so a term that
     * comes back wrong either hides a live pin (the honest transfer target refuses its own leader) or
     * exposes a stale one (an identity from an older term is admitted as this term's authority).
     */
    @Test
    public fun savesAndLoadsLeaderForTerm(): TestResult = runTest {
        val storage = newStorage()
        storage.saveLeaderForTerm(7L, NodeId("node-a"))
        val restored = assertNotNull(storage.leaderForTerm(), "the established leader must be readable back")
        assertAll(
            { assertEquals(7L, restored.term, "the term the leader was established for must round-trip") },
            { assertEquals(NodeId("node-a"), restored.leaderId, "the leader identity must round-trip") },
        )
    }

    /**
     * The record is **one** value, not two independent keys. Overwriting it must replace both halves
     * together: an adapter that writes the term and the identity to separate rows can leave the new term
     * beside the old identity, which is precisely the mismatched pin
     * [RaftStorage.saveLeaderForTerm]'s single-write requirement exists to prevent — and the engine has
     * no way to detect it, since a pin at the current term is exactly what it is looking for.
     *
     * Written with both halves changing at once so a per-field write survives neither.
     */
    @Test
    public fun saveLeaderForTerm_replacesBothHalvesTogether(): TestResult = runTest {
        val storage = newStorage()
        storage.saveLeaderForTerm(3L, NodeId("node-a"))
        storage.saveLeaderForTerm(4L, NodeId("node-b"))
        val restored = assertNotNull(storage.leaderForTerm())
        assertAll(
            { assertEquals(4L, restored.term, "the term must be updated") },
            { assertEquals(NodeId("node-b"), restored.leaderId, "the identity must be updated with it") },
        )
    }

    /**
     * The [savesAndLoadsTerm_atPlausibilityEdges] argument, applied to the pin's term: it is compared
     * for **equality** with `currentTerm`, which the engine admits anywhere in `0..`[MAX_PLAUSIBLE].
     * A term column that cannot hold a `Long` therefore does not merely round-trip a slightly different
     * number — it makes the pin permanently invisible at the one term it was written for, and §3.10
     * transfer to that node fails on its auto-timeout with nothing to point at.
     *
     * `0` is included because it is a real term for this record even though no leader is ever established
     * at term 0: an adapter that encodes absence as a `0` sentinel fails
     * [leaderForTermBeforeAnySave_isNull] and this together.
     */
    @Test
    public fun savesAndLoadsLeaderForTerm_atPlausibilityEdges(): TestResult = runTest {
        val zero = newStorage().also { it.saveLeaderForTerm(0L, NodeId("node-a")) }.leaderForTerm()
        val belowCeiling = newStorage()
            .also { it.saveLeaderForTerm(MAX_PLAUSIBLE - 1L, NodeId("node-a")) }
            .leaderForTerm()
        val ceiling = newStorage().also { it.saveLeaderForTerm(MAX_PLAUSIBLE, NodeId("node-a")) }.leaderForTerm()
        assertAll(
            { assertEquals(LeaderForTerm(0L, NodeId("node-a")), zero, "a pin at term 0 must round-trip") },
            {
                assertEquals(
                    LeaderForTerm(MAX_PLAUSIBLE - 1L, NodeId("node-a")), belowCeiling,
                    "a pin at term ${MAX_PLAUSIBLE - 1L} must round-trip exactly",
                )
            },
            {
                assertEquals(
                    LeaderForTerm(MAX_PLAUSIBLE, NodeId("node-a")), ceiling,
                    "a pin at term $MAX_PLAUSIBLE must round-trip exactly",
                )
            },
        )
    }

    /**
     * The pin and the term/vote pair are **independent** records. The engine writes them at different
     * moments by construction — the pin on first leader-contact of a term, the term/vote at every
     * term-advance — so an adapter that stores them in one slot, or that clears one when the other is
     * written, loses the pin on the very next heartbeat-driven term observation.
     */
    @Test
    public fun saveTermAndVotedFor_doesNotDisturbTheEstablishedLeader(): TestResult = runTest {
        val storage = newStorage()
        storage.saveLeaderForTerm(5L, NodeId("node-a"))
        storage.saveTermAndVotedFor(6L, NodeId("node-b"))
        val restored = storage.leaderForTerm()
        val votedFor = storage.votedFor()
        assertAll(
            { assertEquals(LeaderForTerm(5L, NodeId("node-a")), restored, "the pin must survive a term/vote write") },
            { assertEquals(NodeId("node-b"), votedFor, "and the vote must not have been overwritten by the pin") },
        )
    }

    // ── Snapshot ─────────────────────────────────────────────────────────────

    @Test
    public fun loadSnapshotBeforeAnySave_isNull(): TestResult = runTest {
        assertNull(newStorage().loadSnapshot(), "a storage with no saved snapshot must report none")
    }

    /**
     * A snapshot saved at the **zero baseline** must come back *present*, with both metadata fields
     * intact.
     *
     * `0` is the lower bound `RaftEngine.checkedRestoredSnapshotMeta` admits on both halves, and the
     * engine distinguishes "no snapshot" (`loadSnapshot() == null`) from "a snapshot at index 0" —
     * the latter still seeds `state.snapshotConfig`, the membership baseline a node that compacted
     * past a config change recovers under. An adapter that encodes absence as a `0` sentinel, or
     * whose metadata columns are nullable-with-default, loses that config and comes back under the
     * wrong cluster configuration.
     */
    @Test
    public fun snapshotAtZeroBaseline_roundTrips(): TestResult = runTest {
        val storage = newStorage()
        storage.saveSnapshot(SnapshotMeta(lastIncludedIndex = 0L, lastIncludedTerm = 0L), byteArrayOf(7, 8, 9))
        val stored = storage.loadSnapshot()
        assertAll(
            { assertNotNull(stored, "a snapshot saved at index 0 is a snapshot, not an absent one") },
            { assertEquals(0L, stored?.meta?.lastIncludedIndex, "lastIncludedIndex 0 must round-trip") },
            { assertEquals(0L, stored?.meta?.lastIncludedTerm, "lastIncludedTerm 0 must round-trip") },
            { assertContentEquals(byteArrayOf(7, 8, 9), stored?.state, "snapshot bytes must round-trip") },
        )
    }

    /**
     * Mirrors `RaftEngine.checkedRestoredSnapshotMeta` (#1887): both halves of [SnapshotMeta] are
     * admitted up to and including [MAX_PLAUSIBLE], so both must survive a save/load cycle exactly.
     *
     * The engine adopts `lastIncludedTerm` as `state.snapshotTerm` and `lastIncludedIndex` as
     * `state.snapshotIndex`, which seeds the positional log math, the compaction floor, `commitIndex`,
     * and the `entries(snapshotIndex + 1)` filter. §5.4.1 orders log positions by `(term, index)`
     * lexicographically, so a value that drifts *upward* through a lossy column makes the node
     * unbeatable in every election while carrying a log it cannot justify.
     *
     * **Why `MAX_PLAUSIBLE - 1` and not just the ceiling.** The ceiling is `2^60`, a power of two and
     * therefore *exactly* representable as an IEEE-754 `Double` — the adapter persisting a `Long`
     * through a `Double` that this suite exists to catch round-trips it byte-for-byte. `2^60 - 1`
     * needs 60 mantissa bits, so it is the value that actually probes precision. Both are asserted:
     * a 32-bit column fails on either, a `Double` column only on `MAX_PLAUSIBLE - 1`.
     */
    @Test
    public fun snapshotMeta_roundTripsAtPlausibilityCeiling(): TestResult = runTest {
        val storage = newStorage()
        storage.saveSnapshot(
            SnapshotMeta(lastIncludedIndex = MAX_PLAUSIBLE, lastIncludedTerm = MAX_PLAUSIBLE),
            byteArrayOf(1),
        )
        val meta = storage.loadSnapshot()?.meta
        assertAll(
            { assertNotNull(meta, "snapshot must be present") },
            { assertEquals(MAX_PLAUSIBLE, meta?.lastIncludedIndex, "lastIncludedIndex must round-trip exactly") },
            { assertEquals(MAX_PLAUSIBLE, meta?.lastIncludedTerm, "lastIncludedTerm must round-trip exactly") },
        )
    }

    /** The precision probe described in [snapshotMeta_roundTripsAtPlausibilityCeiling]. */
    @Test
    public fun snapshotMeta_roundTripsBelowPlausibilityCeiling(): TestResult = runTest {
        val storage = newStorage()
        val edge = MAX_PLAUSIBLE - 1L
        storage.saveSnapshot(SnapshotMeta(lastIncludedIndex = edge, lastIncludedTerm = edge), byteArrayOf(1))
        val meta = storage.loadSnapshot()?.meta
        assertAll(
            { assertNotNull(meta, "snapshot must be present") },
            { assertEquals(edge, meta?.lastIncludedIndex, "lastIncludedIndex $edge must round-trip exactly") },
            { assertEquals(edge, meta?.lastIncludedTerm, "lastIncludedTerm $edge must round-trip exactly") },
        )
    }

    // ── Log entry field faithfulness ─────────────────────────────────────────

    /**
     * Mirrors the range half of `RaftEngine.checkedRestoredEntries` (#1887): a restored
     * [LogEntry.index] is admitted in `0..`[MAX_PLAUSIBLE] and a [LogEntry.term] in
     * `0..currentTerm`, itself bounded by the same ceiling.
     *
     * Same precision reasoning as [snapshotMeta_roundTripsAtPlausibilityCeiling] — the run spans
     * `MAX_PLAUSIBLE - 2 .. MAX_PLAUSIBLE`, so it covers the inclusive boundary *and* the two
     * neighbours a `Double` cannot represent, while staying contiguous (which is separately
     * required, below). The final read also exercises [RaftStorage.entries] with a `fromIndex` past
     * `Int.MAX_VALUE` — the shape the engine's own `entries(snapshotIndex + 1)` takes on a compacted
     * node, and one an adapter comparing through a 32-bit column gets wrong.
     */
    @Test
    public fun logEntryIndexAndTerm_roundTripAtPlausibilityCeiling(): TestResult = runTest {
        val storage = newStorage()
        val top = MAX_PLAUSIBLE
        val written = listOf(
            LogEntry(index = top - 2L, term = MAX_PLAUSIBLE - 1L, command = byteArrayOf(1)),
            LogEntry(index = top - 1L, term = MAX_PLAUSIBLE - 1L, command = byteArrayOf(2)),
            LogEntry(index = top, term = MAX_PLAUSIBLE, command = byteArrayOf(3)),
        )
        storage.appendEntries(written)
        val read = storage.entries()
        val fromTop = storage.entries(fromIndex = top)
        assertAll(
            { assertEquals(3, read.size, "all three entries must be readable") },
            { assertEquals(written, read, "indices and terms must round-trip exactly at the ceiling") },
            { assertEquals(1, fromTop.size, "entries(fromIndex = $top) must select exactly the last entry") },
            { assertEquals(top, fromTop.firstOrNull()?.index, "the selected entry's index must be $top") },
        )
    }

    /**
     * The lower edge of the term half of `RaftEngine.checkedRestoredEntries` — `term = 0` is
     * admitted, and an adapter treating `0` as "unset" (a nullable column, a sentinel) corrupts it.
     *
     * The index half is deliberately **not** probed at `0`: the engine's own contiguity check
     * requires the restored log to begin at `snapshotIndex + 1`, which is `>= 1` because
     * `lastIncludedIndex >= 0`, and the restore reads `entries(snapshotIndex + 1)` — so an entry at
     * index `0` is never written by the engine and never visible to it. Requiring an adapter to
     * store one would test past faithfulness.
     */
    @Test
    public fun logEntryTerm_roundTripsAtZero(): TestResult = runTest {
        val storage = newStorage()
        storage.appendEntries(listOf(LogEntry(index = 1L, term = 0L, command = byteArrayOf(1))))
        assertEquals(0L, storage.entries().singleOrNull()?.term, "term 0 must round-trip")
    }

    // ── Contiguity and ordering across a save/load cycle ─────────────────────

    /**
     * Mirrors the contiguity half of `RaftEngine.checkedRestoredEntries` (#1887): entries written
     * contiguously must come back contiguous, in ascending index order, with no gap and no
     * reordering — across however many [RaftStorage.appendEntries] calls produced them.
     *
     * `RaftLogMath` resolves `entryAt(i)` positionally as `log[i - snapshotIndex - 1]`, valid only
     * while the restored list begins at `snapshotIndex + 1` and steps by one. A gap or a swap
     * silently returns the **wrong entry for every lookup** above it — wrong `prevTerm`, wrong
     * conflict resolution, wrong applies, no error anywhere. The adapter shape that produces it is
     * ordinary: a `SELECT` with no `ORDER BY`, or a hash-keyed store iterated in bucket order.
     */
    @Test
    public fun entries_areContiguousAndAscending_acrossSeparateAppends(): TestResult = runTest {
        val storage = newStorage()
        storage.appendEntries(
            listOf(
                LogEntry(index = 1L, term = 1L, command = byteArrayOf(1)),
                LogEntry(index = 2L, term = 1L, command = byteArrayOf(2)),
            )
        )
        storage.appendEntries(listOf(LogEntry(index = 3L, term = 2L, command = byteArrayOf(3))))
        storage.appendEntries(
            listOf(
                LogEntry(index = 4L, term = 2L, command = byteArrayOf(4)),
                LogEntry(index = 5L, term = 3L, command = byteArrayOf(5)),
            )
        )
        val read = storage.entries()
        assertAll(
            { assertEquals(5, read.size, "all five entries must be readable") },
            { assertEquals((1L..5L).toList(), read.map { it.index }, "indices must be contiguous and ascending") },
            { assertEquals(listOf(1L, 1L, 2L, 2L, 3L), read.map { it.term }, "terms must stay with their entries") },
        )
    }

    /**
     * The filtered view the engine actually restores from — `entries(snapshotIndex + 1)` — must be
     * contiguous and ascending too, not just the unfiltered log.
     */
    @Test
    public fun entriesFromIndex_areContiguousAndAscending(): TestResult = runTest {
        val storage = newStorage()
        storage.appendEntries((1L..5L).map { LogEntry(index = it, term = 1L, command = byteArrayOf(it.toByte())) })
        val suffix = storage.entries(fromIndex = 3L)
        assertEquals(listOf(3L, 4L, 5L), suffix.map { it.index }, "suffix must be contiguous and ascending")
    }

    // ── The #1221 crash window ───────────────────────────────────────────────

    /**
     * [RaftStorage.saveSnapshot] must be durable **before** [RaftStorage.discardLogPrefix] runs, so a
     * crash between the two legally leaves the snapshot *plus* the un-discarded prefix (#1221). An
     * adapter is **not** required to have discarded anything at this point, and this suite does not
     * assert that it has.
     *
     * What it does assert is the read the engine performs regardless of which side of that window a
     * node crashed on: `entries(snapshotIndex + 1)` returns exactly the suffix above the baseline.
     * The unfiltered log is checked only for the property that holds either way — still contiguous,
     * still ascending, still ending at the tail — so an adapter that keeps the prefix passes and one
     * that mangles the log on `saveSnapshot` does not.
     */
    @Test
    public fun snapshotSavedWithoutDiscard_leavesSuffixReadable(): TestResult = runTest {
        val storage = newStorage()
        storage.appendEntries((1L..5L).map { LogEntry(index = it, term = 1L, command = byteArrayOf(it.toByte())) })
        storage.saveSnapshot(SnapshotMeta(lastIncludedIndex = 3L, lastIncludedTerm = 1L), byteArrayOf(42))
        val suffix = storage.entries(fromIndex = 4L)
        val all = storage.entries()
        assertAll(
            { assertEquals(listOf(4L, 5L), suffix.map { it.index }, "entries above the baseline must be exactly 4,5") },
            // Deliberately NOT assertEquals(listOf(4L, 5L), all.map { it.index }): keeping the prefix
            // is the legal #1221 crash-window state. Only shape-preservation is required here.
            { assertTrue(all.isNotEmpty(), "saveSnapshot must not empty the log") },
            { assertEquals(5L, all.lastOrNull()?.index, "saveSnapshot must not drop the log tail") },
            { assertContiguousAscending(all) },
        )
    }

    /**
     * The other side of the #1221 window: once [RaftStorage.discardLogPrefix] does run it removes
     * everything at or below its floor and leaves a contiguous suffix — and, per its contract, it is
     * idempotent and tolerates a floor below the first retained entry (the repeat a node performs
     * after recovering from a crash inside the window).
     */
    @Test
    public fun discardLogPrefix_isIdempotentAndToleratesLowFloor(): TestResult = runTest {
        val storage = newStorage()
        storage.appendEntries((1L..5L).map { LogEntry(index = it, term = 1L, command = byteArrayOf(it.toByte())) })
        storage.discardLogPrefix(3L)
        val afterFirst = storage.entries().map { it.index }
        storage.discardLogPrefix(3L)
        val afterRepeat = storage.entries().map { it.index }
        storage.discardLogPrefix(1L)
        val afterLowFloor = storage.entries().map { it.index }
        assertAll(
            { assertEquals(listOf(4L, 5L), afterFirst, "prefix at or below 3 must be gone, suffix contiguous") },
            { assertEquals(listOf(4L, 5L), afterRepeat, "discardLogPrefix must be idempotent") },
            { assertEquals(listOf(4L, 5L), afterLowFloor, "a floor below the first retained entry must be a no-op") },
        )
    }

    // ── Durability across a restart (#2301) ──────────────────────────────────

    /**
     * The §5.1/§5.2 pair, on the far side of a restart — the property [RaftStorage] exists for.
     *
     * [saveTermAndVotedFor_persistsBoth] proves the two are visible *together*; it cannot prove
     * either was written anywhere, because it reads them back off the object that took the write.
     * A node that comes back having forgotten a vote it cast votes **twice in one term**, which is
     * the §5.2 Election Safety violation the whole interface is arranged around. A node that comes
     * back having forgotten only the *term* is worse still: it re-enters an election at a term it
     * already resolved.
     *
     * The second arm is the shape a durable adapter gets wrong in the other direction. A cleared
     * vote must come back **cleared**, not resurrected from the row that preceded it — the
     * `UPDATE … SET voted_for = NULL` an adapter writes as an `INSERT` that simply omits the column,
     * or the key-value store whose `remove` is a no-op on a missing key. That costs liveness rather
     * than safety (the node believes it already voted this term and refuses everyone), but it is
     * indistinguishable from a wedge at the cluster level and unattributable without this.
     *
     * **The knob here is the term value, and a small literal would switch this property's sharpest
     * detection off.** A restart is the only path in this suite that crosses an encode/decode
     * boundary, which is exactly where a term column too narrow to hold a `Long` bites — so the
     * term is written at `MAX_PLAUSIBLE - 1`, the value [snapshotMeta_roundTripsAtPlausibilityCeiling]
     * explains needs 60 mantissa bits and therefore survives neither a 32-bit column nor a `Double`.
     * `7L` would be round-tripped correctly by both.
     */
    @Test
    public fun termAndVoteSurviveAReopen(): TestResult = runTest {
        val storage = newStorage()
        storage.saveTermAndVotedFor(DURABLE_TERM, NodeId("node-a"))
        val restarted = reopened(storage)
        val cleared = newStorage()
        cleared.saveTermAndVotedFor(DURABLE_TERM, NodeId("node-a"))
        cleared.saveTermAndVotedFor(DURABLE_TERM + 1L, null)
        val afterClear = reopened(cleared)
        val term = restarted.term()
        val votedFor = restarted.votedFor()
        val clearedTerm = afterClear.term()
        val clearedVote = afterClear.votedFor()
        assertAll(
            { assertEquals(DURABLE_TERM, term, "the term must survive a restart, exactly") },
            { assertEquals(NodeId("node-a"), votedFor, "and the vote with it — or the node votes twice") },
            { assertEquals(DURABLE_TERM + 1L, clearedTerm, "the later term must survive too") },
            { assertNull(clearedVote, "a vote CLEARED before the restart must not come back") },
        )
    }

    /**
     * The §3.10 sender-authority pin, on the far side of a restart — and the restart is the only
     * moment it matters at all.
     *
     * [saveLeaderForTerm]'s KDoc makes the argument in full: a node that comes back holding no
     * leader for a term it durably restored cannot tell the real leader's `TimeoutNow` from any
     * other voter's. Every other property in this suite reads the pin back off the handle that
     * wrote it, so an adapter that keeps this record in memory and writes only the term/vote pair —
     * a very natural omission, since the pin is *not* a §5.2 safety requirement — is green across
     * all of them and loses the record on every restart.
     *
     * Both halves are asserted through one [LeaderForTerm] equality rather than separately, for the
     * reason [savesAndLoadsLeaderForTerm] gives: an identity paired with a term it was never
     * established for is worse than no record, and it is the *pair* that has to cross the boundary
     * intact. Same term-value reasoning as [termAndVoteSurviveAReopen] — the pin's term is compared
     * for **equality** with `currentTerm`, so a column that narrows it makes the pin permanently
     * invisible at the one term it was written for.
     */
    @Test
    public fun theEstablishedLeaderSurvivesAReopen(): TestResult = runTest {
        val storage = newStorage()
        storage.saveLeaderForTerm(DURABLE_TERM, NodeId("node-a"))
        val restarted = reopened(storage)
        assertEquals(
            LeaderForTerm(DURABLE_TERM, NodeId("node-a")),
            restarted.leaderForTerm(),
            "the leader established for a term must survive the restart that is the only reason to store it",
        )
    }

    /**
     * The log, whole and in order, on the far side of a restart — including the filtered read the
     * engine actually restores from.
     *
     * The fixture is [logEntryIndexAndTerm_roundTripAtPlausibilityCeiling]'s, deliberately: that
     * property can be satisfied by a live field holding the entries, so it says nothing about the
     * column they were written to. Here the same values cross the encode/decode boundary, which is
     * where a 32-bit index, a `Double` term, or a `SELECT` with no `ORDER BY` actually bites —
     * `RaftLogMath` resolves `entryAt(i)` positionally, so a restored log that is short, reordered,
     * or gapped returns the wrong entry for every lookup above the defect, with no error anywhere.
     *
     * The `entries(fromIndex = top)` read is the shape `RaftEngine`'s own restore takes on a
     * compacted node (`entries(snapshotIndex + 1)`), and `top` is past `Int.MAX_VALUE`, so an
     * adapter whose reopened handle rebuilds its index through a 32-bit comparison fails here and
     * nowhere else.
     */
    @Test
    public fun theLogSurvivesAReopenWhole(): TestResult = runTest {
        val storage = newStorage()
        val top = MAX_PLAUSIBLE
        val written = listOf(
            LogEntry(index = top - 2L, term = MAX_PLAUSIBLE - 1L, command = byteArrayOf(1)),
            LogEntry(index = top - 1L, term = MAX_PLAUSIBLE - 1L, command = byteArrayOf(2)),
            LogEntry(index = top, term = MAX_PLAUSIBLE, command = byteArrayOf(3)),
        )
        storage.appendEntries(written)
        val restarted = reopened(storage)
        val restored = restarted.entries()
        val fromTop = restarted.entries(fromIndex = top)
        assertAll(
            { assertEquals(3, restored.size, "every appended entry must survive the restart") },
            { assertEquals(written, restored, "whole and in order — indices, terms and commands alike") },
            { assertEquals(listOf(written.last()), fromTop, "the filtered read the engine restores from must work too") },
        )
    }

    /**
     * The snapshot — metadata and bytes — on the far side of a restart.
     *
     * A node whose log was compacted has nothing else: the entries the snapshot covers were
     * discarded, so an adapter that persists the log but keeps the snapshot in memory comes back
     * with a *hole* rather than a short history, and the engine's contiguity check refuses to start
     * (`CorruptDurableStateException`) if it is lucky. The metadata halves seed `state.snapshotIndex`
     * / `state.snapshotTerm`, which §5.4.1 orders elections by, so a value that drifts upward through
     * a lossy column across the restart makes the node unbeatable while carrying a log it cannot
     * justify.
     *
     * [SnapshotMeta.config] is deliberately **not** exercised here — that round trip is
     * [theSnapshotConfigSurvivesAReopen]'s (#2302), and pinning it in two places would leave two
     * things to keep in step.
     */
    @Test
    public fun theSnapshotSurvivesAReopen(): TestResult = runTest {
        val storage = newStorage()
        val edge = MAX_PLAUSIBLE - 1L
        storage.saveSnapshot(SnapshotMeta(lastIncludedIndex = edge, lastIncludedTerm = edge), byteArrayOf(7, 8, 9))
        val restarted = reopened(storage)
        val stored = restarted.loadSnapshot()
        assertAll(
            { assertNotNull(stored, "a saved snapshot must still be there after a restart") },
            { assertEquals(edge, stored?.meta?.lastIncludedIndex, "lastIncludedIndex must survive exactly") },
            { assertEquals(edge, stored?.meta?.lastIncludedTerm, "lastIncludedTerm must survive exactly") },
            { assertContentEquals(byteArrayOf(7, 8, 9), stored?.state, "and the state bytes with them") },
        )
    }

    /**
     * The **decode-of-absence** half, which none of the four properties above can reach: reopening a
     * medium nothing was ever written to must yield the same empty state [newStorage] promises, not
     * a fabricated one.
     *
     * Every property above writes a value first, so all of them are blind to an adapter whose
     * *decoder* invents state from nothing — the `SELECT … LIMIT 1` over an empty table that returns
     * a default row, the JSON store whose missing document decodes to `SnapshotMeta(0, 0)`, the
     * key-value read that maps a missing key to `0`. Each of those is the sentinel confusion
     * [leaderForTermBeforeAnySave_isNull] and [snapshotAtZeroBaseline_roundTrips] guard on the write
     * path, arriving through the one door only a restart opens. A node that starts believing it
     * established a leader, or holds a snapshot at index 0 with an empty config, adopts the wrong
     * membership baseline on its very first read.
     *
     * **Measured: green under every mutation that LOSES state — including the one that returns a
     * fresh empty storage — and red under the one that FABRICATES it.** That is the split it exists
     * for, and it is worth stating both halves rather than only the flattering one. A reopen rigged
     * to resurrect a cleared vote (`storage.votedFor() ?: NodeId("node-a")`, the shape of an adapter
     * whose `UPDATE … SET voted_for = NULL` is written as an `INSERT` that omits the column) reds
     * exactly one assertion here and one in [termAndVoteSurviveAReopen], and nothing else in the
     * suite. Every property above writes a value first, so none of them can be handed an empty
     * medium to decode — this is the only place that door is opened.
     */
    @Test
    public fun anUnwrittenMediumReopensEmpty(): TestResult = runTest {
        val restarted = reopened(newStorage())
        val term = restarted.term()
        val votedFor = restarted.votedFor()
        val pin = restarted.leaderForTerm()
        val entries = restarted.entries()
        val snapshot = restarted.loadSnapshot()
        assertAll(
            { assertEquals(0L, term, "an unwritten medium must decode to term 0, not a fabricated one") },
            { assertNull(votedFor, "and to no vote") },
            { assertNull(pin, "and to no established leader — absence is not a zero-term sentinel") },
            { assertEquals(emptyList(), entries, "and to an empty log") },
            { assertNull(snapshot, "and to no snapshot — not one at index 0 with an empty config") },
        )
    }

    // ── Fields the records carry beyond the obvious ones (#2302) ─────────────

    /**
     * [LogEntry] has seven fields; every property above constructs entries from three.
     *
     * That is not an omission with a cosmetic cost. [LogEntry.isNoOp] left unset is `false`,
     * [LogEntry.config] is `null`, [LogEntry.dedupKey] is `null` and [LogEntry.needs] is 0 — **exactly
     * the values a dropped field decodes to**. So a storage with the obvious `(index, term, command)` schema, which
     * silently defaults the other four, is green on every property above; the suite writes the
     * defaults and reads the defaults back and cannot tell the two apart. `assertEquals(written,
     * read)` was already a full check of every field ([LogEntry.equals] is hand-written and compares all
     * of them) — what was missing was a single entry whose internal fields were not their defaults.
     *
     * What each dropped field costs the node that restarts on it:
     *
     * - **[LogEntry.isNoOp]** — the §5.4.2 election no-op restores as application data and is
     *   delivered on `RaftNode.committed`: the application applies a command nobody proposed.
     * - **[LogEntry.config]** — a §6 membership entry restores as an ordinary one, so it is not
     *   adopted on append (the cardinal §6 rule) and the node comes back under the wrong cluster
     *   membership. This one is consensus-critical: the restored voter set decides quorum.
     * - **[LogEntry.dedupKey]** — §8 client-serial dedup is lost, and a client command that already
     *   committed is applied a second time after the restart.
     * - **[LogEntry.needs]** — the node no longer knows that a newer kuilt wrote the entry, and hands
     *   its application bytes that this kuilt is too old to read.
     *
     * **Four entries rather than one**, each field non-default in **exactly one** of them and
     * default in the others, mirroring the shapes `RaftEngine` actually writes: the no-op
     * it appends on winning an election, the config entry `appendConfigEntry` writes, the
     * `dedupKey`-stamped application entry `propose` writes, and an entry from a newer build.
     *
     * **The measured reason for that arrangement is narrower than the obvious one, and the obvious
     * one is wrong.** It is tempting to say the single-entry version would be passed by a storage
     * that *hardcodes* `isNoOp = true`. It would — but the **suite** would still catch it, on four
     * pre-existing properties, because every entry those properties construct leaves `isNoOp` at
     * `false` and `assertEquals(toAppend, retrieved)` compares it (measured: that mutation reds
     * `appendsAndRetrievesEntries`, `appendAfterTruncate_works`,
     * `logEntryIndexAndTerm_roundTripAtPlausibilityCeiling` and `theLogSurvivesAReopenWhole`
     * alongside these two). The *fabrication* direction was already covered; only the **drop**
     * direction was the hole, and that is what this property is for.
     *
     * What the arrangement genuinely buys, and what nothing else in the suite reaches, is the
     * storage that **derives** a field instead of persisting it. `isNoOp = command.isEmpty()` is the
     * plausible shortcut — no-ops do carry an empty command — and it is wrong for the reason
     * [LogEntry.command]'s own KDoc gives: *"An application may legitimately propose an empty
     * command — emptiness alone does not mark an entry internal."* Every pre-existing entry in this
     * suite has a non-empty command, so all 36 of them are green under that mutation. These two are
     * not, because entry 2 has an empty command and is **not** a no-op. Measured, and the only
     * mutation in the receipt that no pre-existing property sees.
     *
     * **What this cannot detect:** anything about durability. Every read here is off the handle that
     * took the write, so a storage holding these fields in a live object and persisting none of them
     * passes. [logEntryInternalFields_surviveAReopen] is that half.
     *
     * ## Mutation receipt (#2302)
     *
     * Measured over `:kuilt-conformance:jvmTest --tests "*RaftStorage*"` (42 tests, green at
     * baseline). One mutation at a time, reverted after, the revert verified with `git status`;
     * results XML deleted before every run and the log grepped for compile errors, because a
     * mutation that does not compile leaves Gradle serving the previous run's XML.
     *
     * Every row is a **reference-subclass** mutation — a decorator written inside
     * `InMemoryRaftStorageConformanceTest.kt`, which nothing outside that file references, so the
     * confinement is **structural** rather than measured. No production mutation appears, and none
     * was available: `InMemoryRaftStorage` holds [LogEntry] and `StoredSnapshot` **by reference**,
     * so it has no field-by-field boundary at which a value could be dropped. That is the same fact
     * that let the hole exist.
     *
     * "What the pre-existing suite did" is read off the same run rather than assumed: every property
     * added by #2302 is a new method name, so a failure list containing only new names *is* the
     * measurement that the other 36 were green.
     *
     * | Mutation | Reds, of #2302's properties | Reds, of the 36 pre-existing |
     * |---|---|---|
     * | `appendEntries` drops `isNoOp` | this and [logEntryInternalFields_surviveAReopen] | **none** |
     * | `appendEntries` drops `config` | the same two | **none** |
     * | `appendEntries` drops `dedupKey` | the same two | **none** |
     * | `appendEntries` derives `isNoOp = command.isEmpty()` | the same two | **none** |
     * | `appendEntries` hardcodes `isNoOp = true` | the same two | **four** — see above |
     * | `saveSnapshot` drops `meta.config` | [snapshotConfig_roundTrips], [theSnapshotConfigSurvivesAReopen], [snapshotWithEmptyState_isStillASnapshot] | **none** |
     * | `saveSnapshot` keeps the FIRST snapshot | [saveSnapshot_overwritesThePriorSnapshotWhole] — 5 arms, same-handle and restart | **none** |
     * | `saveSnapshot` stores nothing when `state` is empty | [snapshotWithEmptyState_isStillASnapshot] | **none** |
     * | `appendEntries` drops `needs` (#4572) | the same two log properties | **none** |
     * | `saveSnapshot` drops `meta.needs` (#4572) | [snapshotConfig_roundTrips], [theSnapshotConfigSurvivesAReopen] | **none** |
     * | `reopen` drops the entries' internal fields | [logEntryInternalFields_surviveAReopen] **only** | **none** |
     * | `reopen` drops `meta.config` | [theSnapshotConfigSurvivesAReopen] **only** | **none** |
     * | write-through cache whose restart-side read has no `ORDER BY … DESC` | [saveSnapshot_overwritesThePriorSnapshotWhole] — the **2 restart arms only** | **none** |
     * | **Fixture:** `internalFieldEntries()` reverts to the three defaults | both log properties, on the **precondition** | — |
     * | **Fixture:** [JOINT_CONFIG] becomes simple and voters-only | 4 properties, on the **precondition** | — |
     * | **Fixture:** the superseded snapshot's config becomes `null` | [saveSnapshot_overwritesThePriorSnapshotWhole], on the **precondition** | — |
     * | **Fixture:** the empty snapshot state gains a byte | [snapshotWithEmptyState_isStillASnapshot], on the **precondition** | — |
     *
     * **The last three rows of the first block are the pair-splitting evidence.** Each reds a
     * restart property and **not** its same-handle sibling, which is what makes the pairs two
     * properties rather than one counted twice. The `ORDER BY` row is the sharpest: the same
     * property reds on 5 arms under "keeps the first snapshot" and on exactly the 2 restart arms
     * here, so the *shape* of the red distinguishes the two adapter bugs — read the arms, not the
     * test count.
     *
     * **The fixture rows red the precondition and leave the round-trips green**, which is the point
     * of having them: under fixture drift the property does not fail, it stops asserting. Those four
     * arms are the only thing that turns a silent vacuity into a red.
     *
     * **The admission the table makes if you read it the other way: nothing reds either same-handle
     * property alone.** Every mutation that reaches this one or [snapshotConfig_roundTrips] also
     * reaches its restart sibling, and structurally that cannot be otherwise *over this reference* —
     * `InMemoryRaftStorageConformanceTest.reopen` rebuilds through `entries()` and `loadSnapshot()`,
     * the same reads the same-handle properties perform, so a loss on the near side is a loss on the
     * far side too. Over the reference alone the two same-handle properties are therefore subsumed.
     * They are not written for the reference. Their independent value for an adapter is that they do
     * not depend on [reopen] being implemented correctly at all: an adapter that fails the
     * `assertNotSame` precondition in [reopened] still gets a clean, named report of which field its
     * schema drops, instead of four properties failing on the fixture. Same shape as #2301's own
     * finding, inverted — and worth saying rather than leaving a reader to infer the pairs are
     * independent.
     *
     * **Almost every cell in the right column is "none", and that is the finding rather than a
     * suspiciously clean table** — it is the literal statement of #2302. The one row that is not
     * "none" is in the table because it disproves a claim this KDoc made before it was measured.
     *
     * **Unmeasured, and named rather than left to look covered:** two arms of
     * [assertOverwriteFixtureIsAttributable] — that the two snapshots' indices differ, and that their
     * terms differ — are reddened by nothing above. They guard a future fixture edit that collapses
     * the two records onto one baseline, which no mutation here models; they are assertions written
     * against a drift, not against a bug, and no measurement has moved them.
     */
    @Test
    public fun logEntryInternalFields_roundTripPerEntry(): TestResult = runTest {
        val storage = newStorage()
        val written = internalFieldEntries()
        storage.appendEntries(written)
        val read = storage.entries()
        assertAll(
            { assertInternalFieldsAreNonDefault(written) },
            { assertEquals(4, read.size, "all four entries must be readable") },
            { assertEquals(written, read, "every entry whole — all its fields, in order") },
            { assertEquals(listOf(true, false, false, false), read.map { it.isNoOp }, "isNoOp must be per-entry, not a constant") },
            { assertEquals(listOf(null, JOINT_CONFIG, null, null), read.map { it.config }, "config must be per-entry, not a constant") },
            { assertEquals(listOf(null, null, DEDUP_KEY, null), read.map { it.dedupKey }, "dedupKey must be per-entry, not a constant") },
            { assertEquals(listOf(0, 0, 0, NEEDS), read.map { it.needs }, "needs must be per-entry, not a constant") },
        )
    }

    /**
     * [logEntryInternalFields_roundTripPerEntry] on the far side of a restart — the boundary these
     * fields are actually lost at.
     *
     * The two are not one property counted twice: they fail for **different adapters**. A storage
     * whose schema has no column for `is_no_op` / `config` / `dedup_key` / `needs` fails both. A storage that
     * appends the `LogEntry` objects to a live list and serves `entries()` from it while persisting
     * only three columns — the write-through cache, an entirely ordinary shape — passes the
     * same-handle property and fails only here. And the restart is where the cost lands: the
     * fields matter to a node that is *rebuilding* its state, not to one that never lost it.
     */
    @Test
    public fun logEntryInternalFields_surviveAReopen(): TestResult = runTest {
        val storage = newStorage()
        val written = internalFieldEntries()
        storage.appendEntries(written)
        val restored = reopened(storage).entries()
        assertAll(
            { assertInternalFieldsAreNonDefault(written) },
            { assertEquals(4, restored.size, "every appended entry must survive the restart") },
            { assertEquals(written, restored, "whole and in order — the internal fields with the rest") },
            { assertEquals(listOf(true, false, false, false), restored.map { it.isNoOp }, "the §5.4.2 no-op flag must survive, and only on the no-op") },
            { assertEquals(listOf(null, JOINT_CONFIG, null, null), restored.map { it.config }, "the §6 membership payload must survive, and only on the config entry") },
            { assertEquals(listOf(null, null, DEDUP_KEY, null), restored.map { it.dedupKey }, "the §8 dedup identity must survive, and only on the stamped entry") },
            { assertEquals(listOf(0, 0, 0, NEEDS), restored.map { it.needs }, "what an entry needs must survive, and only on that entry") },
        )
    }

    /**
     * As [logEntryInternalFields_roundTripPerEntry], for the entries that *stay* when a part of the log is thrown away (#4572).
     *
     * A storage that keeps the whole log in one record writes the rest anew at [RaftStorage.truncateFrom] and [RaftStorage.discardLogPrefix].
     * One that leaves a field out there passes every property above, which read the log as `appendEntries` wrote it. So each entry here
     * stays through one such cut at least, and is then read from a new handle.
     *
     * Measured with a decorator over `InMemoryRaftStorage` that leaves out one of the four fields as it writes the rest anew: each of the eight,
     * four fields in two functions, reds this property and nothing else.
     */
    @Test
    public fun logEntryInternalFields_surviveACutOfTheLog(): TestResult = runTest {
        val written = internalFieldEntries()
        val tail = LogEntry(index = 5L, term = 2L, command = byteArrayOf(5))
        val kept = mapOf(
            "truncateFrom" to newStorage().apply { appendEntries(written + tail); truncateFrom(5L) },
            "discardLogPrefix" to newStorage().apply {
                appendEntries(listOf(tail.copy(index = 1L)) + written.map { it.copy(index = it.index + 1L) })
                saveSnapshot(SnapshotMeta(lastIncludedIndex = 1L, lastIncludedTerm = 2L), byteArrayOf(1))
                discardLogPrefix(1L)
            },
        ).mapValues { (_, storage) -> reopened(storage).entries() }
        assertAll(
            { assertInternalFieldsAreNonDefault(written) },
            { assertEquals(written, kept["truncateFrom"], "whole, all fields of each, after truncateFrom") },
            { assertEquals(written.map { it.copy(index = it.index + 1L) }, kept["discardLogPrefix"], "whole, all fields of each, after discardLogPrefix") },
        )
    }

    /**
     * [SnapshotMeta.config], and [SnapshotMeta.needs] beside it.
     *
     * The suite once asserted two fields of a snapshot's metadata, and the third is the one the
     * suite's own KDoc already named as the failure.
     * [snapshotAtZeroBaseline_roundTrips] argues that an adapter with nullable-with-default metadata
     * columns *"loses that config and comes back under the wrong cluster configuration"*, and then
     * does not assert it: every snapshot above is built `SnapshotMeta(index, term)`, leaving
     * [SnapshotMeta.config] at its `null` default, which is precisely what a dropped column decodes
     * to.
     *
     * The value is load-bearing and it is the **only** carrier of its fact. `RaftEngine` seeds
     * `state.snapshotConfig` from it on restore, and compaction discards the config log entries that
     * produced it — so a node that compacted past a membership change has nothing else to recover
     * the voter set from. A dropped config there is not a lost optimisation; it is a node rejoining
     * under a cluster membership that no longer exists.
     *
     * [SnapshotMeta.needs] is lost the same way. A node that restores a newer build's snapshot without
     * it hands its application a state that this kuilt is too old to read.
     *
     * **Joint (`old != null`), with a learner in the `new` half — both are knob settings that would
     * switch detection off if taken the comfortable way.** A *simple* payload leaves `old` at `null`,
     * so an adapter persisting only `new` would round-trip it perfectly; a `new` with no learners
     * leaves [ClusterConfig.learners] at its `emptySet()` default, so an adapter persisting only
     * `voters` would too. Both halves and both collections are non-default here, so neither shortcut
     * has anywhere to hide.
     *
     * **What this cannot detect:** a config that is stored but *fabricated* on the absent path — an
     * adapter decoding a missing config to a non-null empty `ClusterConfig`. [anUnwrittenMediumReopensEmpty]
     * is the only property that opens that door, and it opens it for the snapshot as a whole rather
     * than for this field.
     */
    @Test
    public fun snapshotConfig_roundTrips(): TestResult = runTest {
        val storage = newStorage()
        val meta = SnapshotMeta(lastIncludedIndex = 4L, lastIncludedTerm = 2L, config = JOINT_CONFIG, needs = NEEDS)
        storage.saveSnapshot(meta, byteArrayOf(7, 8, 9))
        val stored = storage.loadSnapshot()
        assertAll(
            { assertJointConfigFixture() },
            { assertNotNull(stored, "the snapshot must be present") },
            { assertEquals(meta, stored?.meta, "the metadata must round-trip whole") },
            { assertEquals(JOINT_CONFIG.old, stored?.meta?.config?.old, "the OLD half of a joint config must survive") },
            { assertEquals(JOINT_CONFIG.new, stored?.meta?.config?.new, "and the NEW half, learners included") },
            { assertEquals(NEEDS, stored?.meta?.needs, "and what the state needs of its reader") },
        )
    }

    /**
     * The snapshot config on the far side of a restart, which is the only side it is ever read on.
     *
     * `RaftEngine` reads `meta.config` in exactly one place on the load path — seeding
     * `state.snapshotConfig` during start-up restore — so an adapter that keeps the metadata in a
     * live field and persists only `lastIncludedIndex` / `lastIncludedTerm` is green on
     * [snapshotConfig_roundTrips] and loses the membership baseline on every restart, silently:
     * `null` is a legal value here (the covered prefix carried no config change), so the engine has
     * nothing to refuse. The node comes back under its bootstrap configuration.
     *
     * Same fixture as [snapshotConfig_roundTrips] for the reason its KDoc gives; the interesting
     * difference is only the boundary it crosses.
     */
    @Test
    public fun theSnapshotConfigSurvivesAReopen(): TestResult = runTest {
        val storage = newStorage()
        val meta = SnapshotMeta(lastIncludedIndex = 4L, lastIncludedTerm = 2L, config = JOINT_CONFIG, needs = NEEDS)
        storage.saveSnapshot(meta, byteArrayOf(7, 8, 9))
        val stored = reopened(storage).loadSnapshot()
        assertAll(
            { assertJointConfigFixture() },
            { assertNotNull(stored, "a saved snapshot must still be there after a restart") },
            { assertEquals(meta, stored?.meta, "and its metadata whole — the membership baseline included") },
            { assertEquals(JOINT_CONFIG, stored?.meta?.config, "the config a compacted node has no other way to recover") },
            { assertEquals(NEEDS, stored?.meta?.needs, "and what the state needs of its reader") },
        )
    }

    /**
     * An **empty** application state is a real snapshot, not an absent one.
     *
     * Every snapshot above carries one to three bytes, so the suite never distinguished "no
     * snapshot" from "a snapshot of nothing" — and the encoding that conflates them is the ordinary
     * one: a `BLOB` column whose empty value is written as `NULL`, a key-value store that treats a
     * zero-length value as a delete, a JSON field omitted when empty. `loadSnapshot()` then returns
     * `null`, which the engine reads as *no snapshot at all*: it restores `snapshotIndex = 0` and
     * looks for a log starting at index 1 that compaction already discarded, so start-up fails the
     * contiguity check (`CorruptDurableStateException`) if it is lucky and silently mis-resolves
     * membership if it is not.
     *
     * `byteArrayOf()` is reachable: the application's `snapshotProvider` returns whatever bytes the
     * state serialises to, and a state machine whose state is empty at the cut serialises to none.
     * The config is non-null here for the same reason — it is the field most likely to be lost
     * *along with* the state under a "the row is empty, drop it" encoding.
     *
     * **The rig is a single byte, and the setting that switches this property off is one keystroke
     * away.** Give the state one byte and this becomes a slightly wordier
     * [snapshotAtZeroBaseline_roundTrips] that goes green against the very adapter it exists to
     * catch — the drift shape that has recurred repeatedly in this tree. So the emptiness is
     * asserted rather than merely written: the arm below is near-tautological against the literal
     * on the line above it, and that is exactly its job.
     */
    @Test
    public fun snapshotWithEmptyState_isStillASnapshot(): TestResult = runTest {
        val storage = newStorage()
        val meta = SnapshotMeta(lastIncludedIndex = 3L, lastIncludedTerm = 1L, config = SIMPLE_CONFIG)
        val emptyState = byteArrayOf()
        storage.saveSnapshot(meta, emptyState)
        val stored = storage.loadSnapshot()
        assertAll(
            { assertTrue(emptyState.isEmpty(), "fixture: the state must be EMPTY, or this property is a second spelling of snapshotAtZeroBaseline_roundTrips") },
            { assertNotNull(stored, "an empty application state is a snapshot, not an absent one") },
            { assertContentEquals(byteArrayOf(), stored?.state, "the empty state must come back empty, not null and not fabricated") },
            { assertEquals(meta, stored?.meta, "and the metadata beside it, config included") },
        )
    }

    /**
     * [RaftStorage.saveSnapshot]'s contract says it *"overwrites any previously stored snapshot"*,
     * and until this property no test saved two.
     *
     * Overwriting is not an edge case — it is what compaction does every time it runs, so a storage
     * that gets it wrong gets it wrong on its **second** snapshot and every one after. The adapter
     * shape is the obvious one: a snapshots table with an `INSERT`, read back by a `SELECT … LIMIT 1`
     * with no `ORDER BY … DESC`, which restores the *oldest* baseline. That node comes back believing
     * its log was compacted to an earlier cut than it was, so `entries(snapshotIndex + 1)` selects
     * entries that were discarded and returns a log with a hole.
     *
     * **Every field of the second differs from the first, and the config differs in the direction
     * that matters.** The superseded snapshot carries a joint config; the surviving one carries
     * `null`. So a non-null config in the result is *attributable* — it can only have come from the
     * snapshot that was supposed to be gone. Written the other way round (`null` first, config
     * second) a storage that merged the two records field-by-field, keeping whichever half was
     * non-null, would pass. It cannot pass this.
     *
     * The restart arms are here rather than in a property of their own because the write-through
     * cache passes the same-handle half by construction: it serves the latest snapshot from a live
     * field and appends rows underneath, so only the reopen sees which row the `SELECT` picks.
     */
    @Test
    public fun saveSnapshot_overwritesThePriorSnapshotWhole(): TestResult = runTest {
        val storage = newStorage()
        storage.saveSnapshot(SUPERSEDED_META, byteArrayOf(1, 1, 1))
        storage.saveSnapshot(SURVIVING_META, byteArrayOf(2, 2))
        val stored = storage.loadSnapshot()
        val afterRestart = reopened(storage).loadSnapshot()
        assertAll(
            { assertOverwriteFixtureIsAttributable() },
            { assertNotNull(stored, "a snapshot must be present after two saves") },
            { assertEquals(SURVIVING_META, stored?.meta, "the LATER snapshot's metadata must win, whole") },
            { assertContentEquals(byteArrayOf(2, 2), stored?.state, "and its state bytes with it") },
            { assertNull(stored?.meta?.config, "NO field of the superseded snapshot may survive — its config least of all") },
            { assertNotNull(afterRestart, "and the surviving snapshot must still be there after a restart") },
            { assertEquals(SURVIVING_META, afterRestart?.meta, "a restart must restore the LATER snapshot, not the one it replaced") },
            { assertContentEquals(byteArrayOf(2, 2), afterRestart?.state, "with the later state bytes") },
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * [reopen], with its precondition checked **eagerly** — a handle that is not a second handle
     * must fail as a fixture, before any durability assertion is evaluated, rather than surfacing as
     * a green.
     *
     * Returning `this` is the way to make every property in the restart section hold vacuously while
     * looking implemented, and it is the *plausible* mistake rather than a contrived one: an adapter
     * whose writes really are synchronous has no work to do here and `return storage` reads like the
     * honest answer. It is not — it re-reads the object that took the writes, which is what the
     * other 24 properties already do.
     */
    private suspend fun reopened(storage: RaftStorage): RaftStorage {
        val restarted = reopen(storage)
        assertNotSame(
            storage,
            restarted,
            "reopen() handed back the SAME instance it was given, so every durability property below " +
                "would read the object that took the writes — which is what every other property in " +
                "this suite already does. Return a new handle onto the same medium; an in-memory " +
                "implementation " +
                "rebuilds one from its own public read surface.",
        )
        return restarted
    }

    /**
     * The entry shapes `RaftEngine` writes, one per internal field, each field non-default in
     * exactly one of them. [logEntryInternalFields_roundTripPerEntry] argues why that arrangement
     * rather than a single entry carrying them all.
     *
     * Fresh arrays on every call: a shared `ByteArray` in a companion constant would be a mutable
     * value handed to a storage under test, and an adapter that retains and mutates it would corrupt
     * the *next* test's expectation instead of failing its own.
     */
    private fun internalFieldEntries(): List<LogEntry> = listOf(
        LogEntry(index = 1L, term = 1L, command = byteArrayOf(), isNoOp = true),
        LogEntry(index = 2L, term = 1L, command = byteArrayOf(), config = JOINT_CONFIG),
        LogEntry(index = 3L, term = 2L, command = byteArrayOf(9), dedupKey = DEDUP_KEY),
        LogEntry(index = 4L, term = 2L, command = byteArrayOf(9), needs = NEEDS),
    )

    /**
     * Asserts the rig fired: the fixture really does carry non-default values in every internal
     * field.
     *
     * Without this the two log properties would still be *green* against a correct storage while
     * asserting nothing at all — `isNoOp = false`, `config = null`, `dedupKey = null` and `needs = 0` round-trip
     * through a storage that has never heard of any of them. This is the assertion that fails, loudly
     * and by name, if a later edit "simplifies" the fixture back toward the defaults; it is checked
     * inside each property rather than at construction so it appears in that property's failure.
     */
    private fun assertInternalFieldsAreNonDefault(entries: List<LogEntry>) {
        assertAll(
            { assertEquals(4, entries.size, "fixture: four entries, one per internal field") },
            { assertTrue(entries[0].isNoOp, "fixture: entry 1 must carry isNoOp = TRUE — false is what a dropped field decodes to") },
            { assertNotNull(entries[1].config?.old, "fixture: entry 2's config must be JOINT (old != null), or only its new half is probed") },
            { assertTrue(entries[1].config?.new?.learners?.isNotEmpty() == true, "fixture: the new half must carry a learner — emptySet() is ClusterConfig's default") },
            { assertNotNull(entries[2].dedupKey, "fixture: entry 3 must carry a dedupKey — null is what a dropped field decodes to") },
            { assertEquals(listOf(false, false, false), entries.drop(1).map { it.isNoOp }, "fixture: isNoOp must be non-default on exactly ONE entry, or a constant passes") },
            { assertEquals(listOf(null, null, null), (entries - entries[1]).map { it.config }, "fixture: config non-default on exactly ONE entry") },
            { assertEquals(listOf(null, null, null), (entries - entries[2]).map { it.dedupKey }, "fixture: dedupKey non-default on exactly ONE entry") },
            { assertEquals(listOf(false, false, false, true), entries.map { it.needs > 0 }, "fixture: needs non-default on exactly ONE entry — 0 is what a dropped field decodes to") },
        )
    }

    /** The [JOINT_CONFIG] half of [assertInternalFieldsAreNonDefault], for the snapshot properties. */
    private fun assertJointConfigFixture() {
        assertAll(
            { assertNotNull(JOINT_CONFIG.old, "fixture: the config must be JOINT (old != null), or only its new half is probed") },
            { assertTrue(JOINT_CONFIG.new.learners.isNotEmpty(), "fixture: the new half must carry a learner — emptySet() is ClusterConfig's default") },
        )
    }

    /**
     * Asserts the overwrite rig fired: the two snapshots differ in **every** field, and the config
     * differs in the direction that makes a survivor attributable.
     * [saveSnapshot_overwritesThePriorSnapshotWhole] carries the argument.
     */
    private fun assertOverwriteFixtureIsAttributable() {
        assertAll(
            { assertNotNull(SUPERSEDED_META.config, "fixture: the SUPERSEDED snapshot must carry a config, or 'no field of it survives' asserts nothing") },
            { assertNull(SURVIVING_META.config, "fixture: the SURVIVING one must not, so any config in the result is attributable to the superseded one") },
            { assertTrue(SUPERSEDED_META.lastIncludedIndex != SURVIVING_META.lastIncludedIndex, "fixture: the baselines must differ") },
            { assertTrue(SUPERSEDED_META.lastIncludedTerm != SURVIVING_META.lastIncludedTerm, "fixture: the terms must differ") },
        )
    }

    /** Asserts [entries] step by exactly one index at a time, in ascending order. */
    private fun assertContiguousAscending(entries: List<LogEntry>) {
        entries.zipWithNext { previous, next ->
            assertEquals(
                previous.index + 1L,
                next.index,
                "log must be contiguous and ascending: ${previous.index} is followed by ${next.index}",
            )
        }
    }

    private companion object {
        /**
         * Mirrors `RaftEngine.MAX_PLAUSIBLE_TERM` / `MAX_PLAUSIBLE_INDEX` (both `1L shl 60`, both
         * private to the engine, both **inclusive** bounds). Duplicated here for the same reason
         * `RestoredLogValidationTest` / `TermRestoreBoundTest` duplicate it: the engine's constants
         * are not public API, and this suite must pin the exact values those checks admit.
         */
        const val MAX_PLAUSIBLE = 1L shl 60

        /**
         * The term the restart properties write, one below [MAX_PLAUSIBLE].
         *
         * A named constant rather than a literal at each site because it is a **knob**, and the
         * setting that switches the detection off is the comfortable one: a small term round-trips
         * through a 32-bit column and through a `Double` alike, so a restart property written with
         * `7L` proves only that *something* crossed the boundary. `2^60 - 1` needs 60 mantissa bits
         * and survives neither. [termAndVoteSurviveAReopen] carries the argument.
         *
         * `+ 1` is applied at the one site that needs a second, higher term; the ceiling itself is
         * left free for that, which is why this is the ceiling minus one rather than the ceiling.
         */
        const val DURABLE_TERM = MAX_PLAUSIBLE - 1L

        /**
         * A **joint** §6 payload (`old != null`) whose `new` half also carries a learner.
         *
         * Both of those are knobs, and both defaults are the setting at which the property they
         * appear in cannot fail: a *simple* payload leaves `old` at `null`, so a storage persisting
         * only `new` round-trips it exactly; a voters-only `new` leaves [ClusterConfig.learners] at
         * its `emptySet()` default, so a storage persisting only `voters` does too. The voter sets
         * of the two halves also **differ** — a storage keying the whole payload off one set would
         * otherwise reconstruct the other for free.
         */
        val JOINT_CONFIG = ConfigPayload(
            old = ClusterConfig(voters = setOf(NodeId("node-a"), NodeId("node-b"), NodeId("node-c"))),
            new = ClusterConfig(
                voters = setOf(NodeId("node-b"), NodeId("node-c"), NodeId("node-d")),
                learners = setOf(NodeId("node-e")),
            ),
        )

        /**
         * A **simple** §6 payload — the shape a cluster that has finished a transition sits in, and
         * the one [snapshotWithEmptyState_isStillASnapshot] carries.
         *
         * `old == null` here is deliberate rather than lazy: that property is about the *state*
         * column swallowing the row, so its config exists to prove the metadata survived alongside
         * an empty state, and the joint-vs-simple discrimination is [JOINT_CONFIG]'s job elsewhere.
         * The learner is kept for the reason above.
         */
        val SIMPLE_CONFIG = ConfigPayload(
            old = null,
            new = ClusterConfig(voters = setOf(NodeId("node-a"), NodeId("node-b")), learners = setOf(NodeId("node-f"))),
        )

        /**
         * A §8 client-serial identity with a **non-auto** [ClientId] and a `requestId` that is
         * neither `0` nor `1`.
         *
         * Both are the same knob argument as [JOINT_CONFIG]'s: a `requestId` of `0` is what a
         * dropped numeric column reads back as, and an `auto:`-shaped id is the one a storage could
         * plausibly re-mint rather than persist.
         */
        val DEDUP_KEY = DedupKey(ClientId("client-durable-7"), requestId = 42L)

        /** What a newer build may ask of a reader. Not 1, which is what a flag kept in its place reads back as. */
        const val NEEDS = 2

        /** The snapshot [saveSnapshot_overwritesThePriorSnapshotWhole] expects to be gone. */
        val SUPERSEDED_META = SnapshotMeta(lastIncludedIndex = 4L, lastIncludedTerm = 2L, config = JOINT_CONFIG, needs = NEEDS)

        /**
         * The snapshot that replaces [SUPERSEDED_META] — every field different, and `config = null`
         * so a config in the result can only have come from the record that was supposed to be gone.
         */
        val SURVIVING_META = SnapshotMeta(lastIncludedIndex = 9L, lastIncludedTerm = 3L, config = null)
    }
}

