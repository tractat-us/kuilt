@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlinx.coroutines.DelicateCoroutinesApi::class,
)

package us.tractat.kuilt.store

import kotlinx.cinterop.convert
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSFileManager
import platform.posix.X_OK
import platform.posix.access
import platform.posix.chmod
import us.tractat.kuilt.conformance.DurableStoreConformanceSuite
import us.tractat.kuilt.conformance.DurableStoreFilenameConformanceSuite
import us.tractat.kuilt.conformance.MediumFault
import us.tractat.kuilt.conformance.RestartFixture
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * Verifies [NSFileManagerDurableStore] satisfies the whole [DurableStoreConformanceSuite], and keeps
 * the tests the suite cannot reach.
 *
 * The round-trip, overwrite, delete, defensive-copy, large-payload, independent-key and
 * second-instance-over-the-same-directory tests this class used to hold by hand are now properties of
 * the shared contract, and the six **filename-level** ones (#2506) followed them into
 * [DurableStoreFilenameConformanceSuite], which [NSFileManagerDurableStoreFilenameTest] binds — they
 * had been duplicated verbatim in the JVM/Android backend's test file, which is the shape that
 * produced #2506 in the first place (#2515).
 *
 * What stays is the **failure-path** pair: a write failure that has to name its cause (#1860) and a
 * rename that cannot commit having to leave the destination alone (#2120). Neither is expressible
 * against [DurableStore] — the contract has no failure injection and no view of the medium — and
 * neither is shared with any other backend, since both are about `NSFileManager` and POSIX
 * `rename(2)` specifically. So they stay here, where the medium is reachable.
 */
class NSFileManagerDurableStoreTest : DurableStoreConformanceSuite() {

    private val directories = mutableMapOf<DurableStore, String>()

    override suspend fun newStore(): DurableStore {
        val dir = freshTempDir()
        return NSFileManagerDurableStore(dir).also { directories[it] = dir }
    }

    /**
     * A restart, modelled the way this store's own contract defines one: a **brand-new instance over
     * the same directory**, holding no state from the original, so everything it answers came off the
     * file system the original wrote to.
     */
    override suspend fun restart(store: DurableStore): RestartFixture =
        RestartFixture.Durable(
            NSFileManagerDurableStore(
                requireNotNull(directories[store]) { "restart() was handed a store this fixture did not create" },
            ),
        )

    /**
     * Take every permission off the store's directory, so nothing in it can be found, opened, created
     * or unlinked. Reading through it fails with `EACCES` — what an app with the Data Protection
     * entitlement meets on a file it touches while the phone is locked (#3327).
     *
     * The rig checks that it took. Run as root, a mode of `000` is not enforced and the directory stays
     * searchable, so this throws rather than handing the suite a medium that still works.
     */
    override suspend fun faultMedium(store: DurableStore): MediumFault {
        val dir = requireNotNull(directories[store]) { "faultMedium() was handed a store this fixture did not create" }
        check(chmod(dir, NO_PERMISSIONS.convert()) == 0) { "rig: could not chmod $dir" }
        check(access(dir, X_OK) != 0) {
            "rig: $dir is still searchable after chmod 000 — running as root? The fault did not take"
        }
        return MediumFault.Broken {
            check(chmod(dir, OWNER_ALL.convert()) == 0) { "rig: could not restore $dir" }
            store
        }
    }

    /**
     * Run a [DurableStore.write] and hand back the failure it reported, or `null`
     * if it reported none.
     *
     * Deliberately not `assertFailsWith`: "did it throw?" and "did the destination
     * survive?" are two independent facts about the same call, and an
     * `assertFailsWith` that trips first would hide the second — which is the one
     * that actually names the data loss.
     *
     * Catching [IllegalStateException] rather than [Throwable] does **not**, on its own, keep
     * cancellation propagating — which is what this KDoc used to claim (#2535).
     * `CancellationException` extends [IllegalStateException], so [write] being a `suspend` call makes
     * this arm a cancellation swallow: a cancelled test would come back holding the cancellation as if
     * it were a reported write failure, and the assertions below would run on it. Narrowing the type is
     * not the guard; `ensureActive()` is — it rethrows only a cancellation of THIS job and lets an
     * ordinary `check()`/`error()` failure fall through to be returned.
     */
    private suspend fun DurableStore.writeFailure(key: StoreKey, bytes: ByteArray): IllegalStateException? =
        try {
            write(key, bytes)
            null
        } catch (failure: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            failure
        }

    /**
     * Run a [DurableStore.read] and hand back what it returned, or the [IllegalStateException] it
     * threw — the same shape, and the same `ensureActive()` guard, as [writeFailure].
     */
    private suspend fun DurableStore.readOutcome(key: StoreKey): Any? =
        try {
            read(key)
        } catch (failure: IllegalStateException) {
            currentCoroutineContext().ensureActive()
            failure
        }

    /**
     * A failing write must name its cause (#1860).
     *
     * Pointing the store at a subdirectory of a *regular file* makes the
     * directory creation and then the temp write both fail — the same class of
     * failure a device hits when its storage rejects a write. Before the
     * cause was captured, this threw `"write to temp file failed"` and
     * nothing else, which is exactly why a field occurrence could not be
     * diagnosed from the device's own logs.
     */
    @Test
    fun writeFailureNamesItsCause() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val blocker = freshTempPath("kuilt-store-blocker")
        NSFileManager.defaultManager.createFileAtPath(blocker, contents = null, attributes = null)
        // `blocker` is a regular file, so nothing can live underneath it.
        val store = NSFileManagerDurableStore("$blocker/nested/")

        val failure = assertFailsWith<IllegalStateException> {
            store.write(StoreKey("otel.logs"), byteArrayOf(1, 2, 3))
        }

        val message = failure.message.orEmpty()
        assertAll(
            { assertContains(message, "otel.logs", message = "names the key") },
            { assertContains(message, "bytes=3", message = "names the payload size") },
            // Anchored to `cause=` deliberately: the directory= field carries its own
            // error, so an unanchored match could be satisfied by that field alone
            // with the write's own cause discarded — the exact defect under repair.
            // Since #2141 the temp write is POSIX, so its cause is an errno and the
            // call that set it.
            { assertContains(message, "cause=errno=", message = "carries the WRITE's own errno") },
            { assertContains(message, "step=open", message = "names the call that failed") },
            { assertFalse(message.contains("(unknown)"), "the errno resolved to readable text") },
            { assertContains(message, "directoryExists=false", message = "names the missing directory") },
        )
    }

    /**
     * A rename that cannot commit must leave the destination untouched (#2120).
     *
     * The destination path is occupied by a non-empty directory, so the rename in
     * step 2 cannot possibly succeed: POSIX `rename(2)` refuses to replace a
     * directory with a regular file (`EISDIR`). What the test pins is what happens
     * to the *destination* while the write is failing.
     *
     * The removed implementation unlinked the destination unconditionally, before
     * anything knew whether the rename would commit — `removeItemAtPath` deletes a
     * directory tree recursively, so `marker` was destroyed and the subsequent move
     * then succeeded against the now-vacant path. [DurableStore.write] returned
     * normally having eaten the destination. That is the same shape as the field
     * failure: every previously committed record gone rather than merely stale.
     *
     * A round-trip test cannot see this — it passes identically either way. This
     * test is the one that distinguishes, which is why the assertions are on the
     * *destination*, not on the bytes just written.
     */
    @Test
    fun destinationSurvivesARenameThatCannotCommit() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dir = freshTempDir()
        val fm = NSFileManager.defaultManager
        val key = StoreKey("otel.spans")
        // The path write() will target. Derived rather than spelled out, so an
        // encoding change moves the rig with it; `assertNotNull(failure)` below is
        // what catches a rig that stopped blocking the destination.
        val dest = dir + encodeStoreKeyName(key.name)
        val marker = "$dest/marker"
        fm.createDirectoryAtPath(dest, withIntermediateDirectories = true, attributes = null, error = null)
        fm.createFileAtPath(marker, contents = null, attributes = null)

        val store = NSFileManagerDurableStore(dir)
        val failure = store.writeFailure(key, byteArrayOf(1, 2, 3))
        // `dest` is still the directory it was, so a read of it FAILS — `read(2)` on a directory is
        // `EISDIR` — and since #3327 that failure throws rather than reading as absent. Captured
        // rather than asserted with `assertFailsWith`, for the reason [writeFailure] gives.
        val readBack = store.readOutcome(key)

        assertAll(
            { assertTrue(fm.fileExistsAtPath(marker), "the destination's contents survived the failed write") },
            // The removed implementation left the never-committed payload sitting at
            // `dest` as a regular file, so this read returned it.
            {
                assertTrue(
                    readBack is IllegalStateException,
                    "the payload that could not commit never became readable: the read of the directory still " +
                        "at its path must fail, and got $readBack",
                )
            },
            { assertNotNull(failure, "write reported the rename it could not commit instead of returning") },
            // The cause must survive the move off NSFileManager: errno is a better
            // cause than the NSError it replaces, not a worse one (#1860). Both
            // halves matter — a bare "errno=21" would pass the first assertion with
            // strerror_r silently failing, and an unreadable cause is the thing
            // #1860 is about.
            { assertContains(failure?.message.orEmpty(), "errno=", message = "the failure names its errno") },
            { assertFalse(failure?.message.orEmpty().contains("(unknown)"), "the errno resolved to readable text") },
            // #2141: the temp file is written, flushed and closed BEFORE the rename is attempted, so
            // by the time the rename fails a fully-written `.tmp` exists. That this assertion can be
            // false is what `assertNotNull(failure)` above guarantees — the rename really was reached.
            { assertFalse(fm.fileExistsAtPath("$dest.tmp"), "a failed rename unlinks its temp file") },
        )
    }

    /**
     * A delete arriving between a write's flush and its rename waits for the write, so it never takes
     * the temp file the rename is about to move (#3873). The delete starts inside that window, on a
     * thread of its own, and through a second store over the directory, as an app that opens two would.
     *
     * Kotlin/Native cannot say that a thread is blocked, so the window stays open for up to
     * [DELETE_WINDOW] or until the delete returns. A delete that does not wait returns in far less, so
     * a missing lock fails here. A machine too loaded to run the delete in time could pass wrongly, and
     * never fail wrongly.
     */
    @Test
    fun aDeleteOfAKeyBeingWrittenWaitsForTheWrite() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dir = freshTempDir()
        val key = StoreKey("grants")
        val second = NSFileManagerDurableStore(dir)
        newSingleThreadContext("deleter").use { thread ->
            RealThreadTestScope(thread).use { scope ->
                val started = CompletableDeferred<Unit>()
                var deleter: Job? = null
                var returnedInTheWindow: Boolean? = null
                val store = NSFileManagerDurableStore(dir, beforeRename = {
                    val job = scope.launch {
                        started.complete(Unit)
                        second.delete(key)
                    }
                    deleter = job
                    returnedInTheWindow = runBlocking {
                        started.await()
                        withTimeoutOrNull(DELETE_WINDOW) { job.join() } != null
                    }
                })

                val failure = store.writeFailure(key, byteArrayOf(1))
                deleter?.join()

                val after = store.read(key)
                assertAll(
                    { assertEquals(false, returnedInTheWindow, "the delete waits while the write is under way") },
                    { assertNull(failure, "the write commits") },
                    { assertNull(after, "and the delete then removes what it wrote") },
                    { scope.assertNoneEscaped() },
                )
            }
        }
    }

    /**
     * A write that cannot even create its temp file leaves nothing behind and still throws the same
     * [IllegalStateException] (#2141).
     *
     * The directory is made read-only, so `open(2)` on the temp path is refused with `EACCES`. The
     * assertions are on what is left in the directory, because a half-created temp file is the
     * residue a careless error path in the POSIX write would leave.
     */
    @Test
    fun unwritableDirectoryLeavesNoTempFile() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val dir = freshTempDir()
        val fm = NSFileManager.defaultManager
        val key = StoreKey("otel.metrics")
        val tmp = dir + encodeStoreKeyName(key.name) + ".tmp"
        check(chmod(dir, READ_AND_TRAVERSE_ONLY.convert()) == 0) { "rig: could not make $dir read-only" }
        try {
            val failure = NSFileManagerDurableStore(dir).writeFailure(key, byteArrayOf(1, 2, 3))
            assertAll(
                { assertNotNull(failure, "a write into a read-only directory reported its failure") },
                { assertContains(failure?.message.orEmpty(), "bytes=3", message = "the failure names the payload size") },
                { assertFalse(fm.fileExistsAtPath(tmp), "the failed write left no temp file behind") },
            )
        } finally {
            chmod(dir, OWNER_ALL.convert())
        }
    }
}

/** How long a write is held open for a delete that should be waiting for it. */
private val DELETE_WINDOW = 200.milliseconds

/** `r-x------`: the owner may list and traverse the directory but not create entries in it. */
private const val READ_AND_TRAVERSE_ONLY = 0x140

/** `---------`: nothing may be listed, traversed, created or removed — [faultMedium]'s rig. */
private const val NO_PERMISSIONS = 0

/** `rwx------`: restores the directory so the next run's [freshTempPath] can remove it. */
private const val OWNER_ALL = 0x1C0
