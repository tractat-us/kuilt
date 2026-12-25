package us.tractat.kuilt.identity

import kotlinx.coroutines.CompletableDeferred
// ALLOW-realDispatcher: realThreadsOnTwoStoresTakeEverySeqOnce races signNext on real threads, which no test dispatcher can do.
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.conformance.PersonaKeyStoreRepair
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * [AndroidKeystoreDeviceKeyStore]'s persona keys: what only this store has, beyond the persona half of
 * the conformance suite that [AndroidKeystoreDeviceKeyStoreConformanceTest] runs over [Rig.fixture]. Two
 * Keystore keys per handle, self-tested on read, a head file whose rename is the commit, and a sweep of
 * the Keystore keys a crash left unfinished ([AndroidKeystoreUnfinishedPersonaKeyTest] has every step).
 *
 * [Rig.fixture]'s hooks:
 * - **reopen:** a new store over the same fake Keystore, alias and directory, as a new launch;
 * - **backup:** every file in the directory but the lock file, and every entry the fake Keystore
 *   holds, put back together. A real Keystore key never travels with a backup; this is the suite's
 *   restore, which rewinds the medium as a whole;
 * - **failed write:** the store's own hook throws once, after the new head file is written and forced
 *   and before it is renamed into place, which is the write that carries the head;
 * - **damaged key:** the handle's signing key deleted from the Keystore while its head file stays, as
 *   a Keystore that lost a key leaves it.
 *
 * It runs the store's logic over a fake of the Keystore, which signs and agrees in the JVM's own
 * provider; `androidInstrumentedTest`'s `AndroidKeystoreDeviceKeyStoreDeviceConformanceTest` runs the
 * same properties over the real one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidKeystorePersonaKeyStoreTest {
    /**
     * The first listing on a store deletes the Keystore keys of a handle that has its marker and no head
     * file, as a crash between making the keys and committing the head leaves them, and keeps every key a head
     * file names. A second store's first listing finds nothing more to sweep.
     */
    @Test
    fun theFirstListingSweepsKeysACrashLeftHalfMade(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val kept = rig.open().newPersonaKey()
        val orphan = PersonaKeyHandle("ab".repeat(16))
        rig.keystore.generate(rig.signingAlias(orphan))
        rig.keystore.generateSealing(rig.sealingAlias(orphan))
        check(rig.markerFile(orphan).createNewFile()) { "rig: a marker was already there" }
        val plantedBefore = rig.keystore.holds(rig.signingAlias(orphan)) && rig.keystore.holds(rig.sealingAlias(orphan))
        val headlessBefore = !rig.headFile(orphan).exists()

        val listed = rig.open().personaKeyHandles()
        val listedAgain = rig.open().personaKeyHandles()
        val keptReadsBack = rig.open().personaKey(kept.handle)

        assertAll(
            { assertTrue(plantedBefore && headlessBefore, "precondition: both keys planted, no head file") },
            { assertEquals(listOf(kept.handle), listed, "the kept key is listed, the orphan is not") },
            { assertEquals(listed, listedAgain, "a second store lists the same") },
            { assertFalse(rig.keystore.holds(rig.signingAlias(orphan)), "the orphan's signing key is swept") },
            { assertFalse(rig.keystore.holds(rig.sealingAlias(orphan)), "the orphan's sealing key is swept") },
            { assertTrue(rig.keystore.holds(rig.signingAlias(kept.handle)), "the kept key's signing key stays") },
            { assertTrue(rig.keystore.holds(rig.sealingAlias(kept.handle)), "the kept key's sealing key stays") },
            { assertNotNull(keptReadsBack, "the kept key still reads back") },
        )
    }

    /**
     * A sweep that found a key while it was being made does not delete it once its maker commits the
     * head. One store makes a key and parks just before its head file is renamed into place, holding the
     * handle's lock, with both Keystore keys made and no head file. A second store's first listing then
     * finds that handle's marker and no head file, and waits on the handle's lock.
     * Released, the maker commits the head, and the sweep's re-check under the lock finds it.
     *
     * Real threads, because the maker parks a thread inside the lock. The rig's two witnesses: a marker and
     * no head file at all while the sweep waited, and its `runBlocking` parked with nothing left to run,
     * which only the handle's lock can cause there.
     */
    @Test
    fun aSweepNeverDeletesAKeyItFoundWhileItWasBeingMade() {
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        val rig = Rig(beforeHeadRename = {
            if (armed.getAndSet(false)) {
                parked.countDown()
                check(release.await(REAL_TIME_BOUND.inWholeSeconds, TimeUnit.SECONDS)) { "rig: never released" }
            }
        })
        val made = AtomicReference<PersonaDeviceKey?>(null)
        val sweptListing = AtomicReference<List<PersonaKeyHandle>?>(null)
        val failures = ConcurrentLinkedQueue<Throwable>()

        val maker = thread(name = "maker") {
            try {
                runBlocking { made.set(rig.open().newPersonaKey()) }
            } catch (e: Throwable) {
                failures += e
            }
        }
        check(parked.await(REAL_TIME_BOUND.inWholeSeconds, TimeUnit.SECONDS)) { "rig: the maker never reached the rename" }
        val sweeper = thread(name = "sweeper") {
            try {
                runBlocking { sweptListing.set(rig.open().personaKeyHandles()) }
            } catch (e: Throwable) {
                failures += e
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(REAL_TIME_BOUND.inWholeSeconds)
        while (sweeper.isAlive && !suspendedInRunBlocking(sweeper)) {
            check(System.nanoTime() < deadline) { "rig: the sweeper never waited" }
            Thread.sleep(1)
        }
        val sweeperWaited = sweeper.isAlive
        val whileWaiting = rig.directory.list().orEmpty().map { it.substringAfterLast('.') }.toSet()
        release.countDown()
        maker.join(TimeUnit.SECONDS.toMillis(REAL_TIME_BOUND.inWholeSeconds))
        sweeper.join(TimeUnit.SECONDS.toMillis(REAL_TIME_BOUND.inWholeSeconds))
        val key = assertNotNull(made.get(), "the maker made a key: $failures")

        assertAll(
            { assertTrue("unfinished" in whileWaiting && "head" !in whileWaiting, "precondition: a marker and no head file: $whileWaiting") },
            { assertTrue(sweeperWaited, "precondition: the sweep waited on the handle's lock") },
            { assertEquals(emptyList(), failures.toList(), "neither thread failed") },
            { assertEquals(listOf(key.handle), sweptListing.get(), "the sweeping store lists the new key") },
            { assertTrue(rig.keystore.holds(rig.signingAlias(key.handle)), "the signing key stays") },
            { assertTrue(rig.keystore.holds(rig.sealingAlias(key.handle)), "the sealing key stays") },
            { assertEquals(key.id, runBlocking { rig.open().personaKey(key.handle) }?.id, "the new key reads back") },
        )
    }

    /**
     * Forgetting the device deletes every persona Keystore key under the store's alias, a handle with no
     * head file included, and every head file; keys under another store's alias stay.
     */
    @Test
    fun forgetDeletesEveryPersonaKeystoreKey(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val store = rig.open()
        val kept = store.newPersonaKey()
        val orphan = PersonaKeyHandle("cd".repeat(16))
        rig.keystore.generate(rig.signingAlias(orphan))
        val otherAlias = AndroidKeystorePersonaKeys.signingAlias("${rig.alias}-other", kept.handle)
        rig.keystore.generate(otherAlias)
        val plantedBefore = rig.keystore.holds(rig.signingAlias(orphan)) && rig.headFile(kept.handle).exists()

        store.forget()

        assertAll(
            { assertTrue(plantedBefore, "precondition: an orphan key and a head file were there") },
            { assertFalse(rig.keystore.holds(rig.signingAlias(kept.handle)), "the kept key's signing key is gone") },
            { assertFalse(rig.keystore.holds(rig.sealingAlias(kept.handle)), "the kept key's sealing key is gone") },
            { assertFalse(rig.keystore.holds(rig.signingAlias(orphan)), "the orphan's key is gone") },
            { assertFalse(rig.headFile(kept.handle).exists(), "the head file is gone") },
            { assertTrue(rig.keystore.holds(otherAlias), "another store's key stays") },
        )
    }

    /**
     * A Keystore that fails while it lists its aliases answers the ones it had, or none, and throws nothing
     * (#4479). A forget of the whole device does not take that for the whole list: it throws, and the next
     * one, once the Keystore lists again, erases the key only the Keystore still names.
     */
    @Test
    fun aForgetThatCannotListTheKeystoreWholeThrows(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val outcomes = listOf<Pair<String, (List<String>) -> List<String>>>(
            "an empty list" to { _ -> emptyList() },
            "a list cut short" to { it.take(1) },
        ).map { (name, short) ->
            val rig = Rig()
            val store = rig.open()
            val orphans = List(2) { store.newPersonaKey().handle }
            orphans.forEach { check(rig.headFile(it).delete()) { "rig: no head file under $it" } }
            rig.keystore.shortList = short
            val failure = thrownBy { rig.open().forget() }
            val left = rig.keystore.heldCount()
            rig.keystore.shortList = { it }
            val again = thrownBy { rig.open().forget() }
            listOf(name, failure is IllegalStateException, left > 0, again, rig.keystore.heldCount())
        }

        assertAll(
            *outcomes.map { outcome ->
                { assertEquals(listOf(outcome.first(), true, true, null, 0), outcome, "what it was, threw, left some, threw again, left after") }
            }.toTypedArray(),
        )
    }

    /** A forget of the whole device leaves nothing in the Keystore, the throwaway key it checked the list with included. */
    @Test
    fun aForgetOfTheDeviceLeavesTheKeystoreEmpty(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val store = rig.open()
        store.newPersonaKey()
        store.deviceKey()
        store.forget()

        assertAll(
            { assertEquals(0, rig.keystore.heldCount(), "no key") },
            { assertFalse(File(rig.directory, AndroidKeystorePersonaKeys.PROBE_MARKER).exists(), "no marker") },
        )
    }

    /**
     * Every way a persona key's record can fail its read-back is refused on a reopened store, left as
     * it is, still listed, and removed by forgetting it; an intact key beside them reads back.
     */
    @Test
    fun personaKeyIsSelfTestedOnRead(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val store = rig.open()
        val intact = store.newPersonaKey()
        val noSigning = store.newPersonaKey()
        val noSealing = store.newPersonaKey()
        val mismatchedSealing = store.newPersonaKey()
        val badHead = store.newPersonaKey()
        badHead.signNext(composer(), ::wireOf)
        val damaged = listOf(noSigning, noSealing, mismatchedSealing, badHead)

        rig.keystore.delete(rig.signingAlias(noSigning.handle))
        rig.keystore.delete(rig.sealingAlias(noSealing.handle))
        // The sealing key's certificate beside another key's private half: it loads, and only the
        // agreement self-test can tell.
        val named = FakeKeystore.newPair()
        rig.keystore.plantSealing(rig.sealingAlias(mismatchedSealing.handle), named.public, FakeKeystore.newPair().private)
        rig.headFile(badHead.handle).let { it.writeBytes(it.readBytes().let { bytes -> bytes.copyOf(bytes.size / 2) }) }
        val heads = damaged.map { rig.headFile(it.handle).readBytes() }

        val reopened = rig.open()
        val intactBack = reopened.personaKey(intact.handle)
        val refusals = damaged.map { thrownBy { reopened.personaKey(it.handle) } }
        val headsAfter = damaged.map { rig.headFile(it.handle).readBytes() }
        val listed = reopened.personaKeyHandles().toSet()
        damaged.forEach { reopened.forgetPersonaKey(it.handle) }
        val keysLeft = damaged.flatMap { listOf(rig.signingAlias(it.handle), rig.sealingAlias(it.handle)) }.filter(rig.keystore::holds)
        val listedAfterForget = reopened.personaKeyHandles()

        assertAll(
            { assertEquals(intact.id, intactBack?.id, "precondition: an undamaged key reads back") },
            { assertEquals(intact.sealingKey, intactBack?.sealingKey, "with its sealing key") },
            { assertTrue(refusals.all { it is IllegalStateException }, "every damaged record is refused: $refusals") },
            { assertTrue(refusals[0]?.message.orEmpty().contains("signing key"), "a missing signing key, by name: ${refusals[0]?.message}") },
            { assertTrue(refusals[1]?.message.orEmpty().contains("sealing key"), "a missing sealing key, by name: ${refusals[1]?.message}") },
            { assertTrue(refusals[2]?.message.orEmpty().contains("sealing key"), "a mismatched sealing key, by name: ${refusals[2]?.message}") },
            { assertTrue(refusals[3]?.message.orEmpty().contains("head"), "a truncated head file, by name: ${refusals[3]?.message}") },
            { assertTrue(heads.indices.all { heads[it].contentEquals(headsAfter[it]) }, "every damaged head file is left as it was") },
            { assertEquals((damaged + intact).map { it.handle }.toSet(), listed, "and still listed") },
            { assertEquals(emptyList(), keysLeft, "forgetting a damaged record deletes both its Keystore keys") },
            { assertEquals(listOf(intact.handle), listedAfterForget, "and only the intact key is listed after") },
        )
    }

    /** Both halves are Keystore keys of their own purpose, and forgetting the handle deletes both. */
    @Test
    fun bothHalvesAreKeystoreKeysAndForgetDeletesThem(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val store = rig.open()
        val key = store.newPersonaKey()
        val signingName = rig.keystore.getCertificatePublicKey(rig.signingAlias(key.handle))?.let { independentNameOf(it) }
        val sealingName = rig.keystore.getCertificatePublicKey(rig.sealingAlias(key.handle))?.let { independentNameOf(it) }
        val generated = rig.keystore.generated

        val lockMode = Files.getPosixFilePermissions(rig.lockFile(key.handle).toPath())
        store.forgetPersonaKey(key.handle)
        val heldAfter = listOf(rig.signingAlias(key.handle), rig.sealingAlias(key.handle)).filter(rig.keystore::holds)

        assertAll(
            { assertEquals(2, generated, "precondition: one signing key and one sealing key were made") },
            { assertEquals(key.id, signingName, "the signing key is the Keystore key under the signing alias") },
            { assertContentEquals(key.sealingKey.compressedPoint(), sealingName?.compressedPoint(), "the sealing key is the one under the sealing alias") },
            { assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), lockMode, "the handle's lock file is 0600") },
            { assertFalse(rig.headFile(key.handle).exists(), "the head file is gone") },
            { assertEquals(emptyList(), heldAfter, "and so are both Keystore keys") },
            { assertTrue(rig.lockFile(key.handle).exists(), "the lock file stays, for any process waiting on it") },
        )
    }

    /**
     * A forget that arrives while `personaKey` is between reading the head file and reading the
     * Keystore waits for the read to finish, so the read answers the key, never a damaged-record
     * refusal, and the forget then erases it. A read that starts after the forget answers `null`.
     */
    @Test
    fun forgetDuringPersonaKeyWaitsInsteadOfLookingLikeDamage(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val parked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var parks = 0
        val rig = Rig(afterHeadRead = {
            if (parks++ == 0) {
                parked.complete(Unit)
                release.await()
            }
        })
        val made = rig.open().newPersonaKey()
        val store = rig.open()

        val read = async { thrownOrValue { store.personaKey(made.handle) } }
        parked.await()
        val forget = async { store.forgetPersonaKey(made.handle) }
        advanceUntilIdle()
        val forgotWhileParked = forget.isCompleted
        val keysWhileParked = listOf(rig.signingAlias(made.handle), rig.sealingAlias(made.handle)).filter(rig.keystore::holds)
        release.complete(Unit)
        val outcome = read.await()
        forget.await()
        val readAfter = store.personaKey(made.handle)

        assertAll(
            { assertEquals(1, parks, "rig: the read parked between the head file and the Keystore") },
            { assertFalse(forgotWhileParked, "the forget waited for the read") },
            { assertEquals(2, keysWhileParked.size, "and deleted no Keystore key while it was parked") },
            { assertNull(outcome.exceptionOrNull(), "the read is not refused as damaged: ${outcome.exceptionOrNull()}") },
            { assertEquals(made.id, outcome.getOrNull()?.id, "it answers the key as it was when it read") },
            { assertNull(readAfter, "a read after the forget answers null") },
        )
    }

    /**
     * Another process holding a handle's lock file keeps this process's `signNext` waiting in
     * `FileChannel.lock` until it lets go; only then does this one compose. The other process is a child
     * JVM running [PersonaLockFileHolder], which locks the file and nothing else: it stands for another
     * process of the app inside its own call on the key.
     */
    @Test
    fun anotherProcessHoldingTheLockFileKeepsSignNextWaiting(): Unit = runBlocking {
        val rig = Rig()
        val key = rig.open().newPersonaKey()
        key.signNext(composer(), ::wireOf)
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        // ALLOW-selfSkipGate: this test's own classpath, which the other process runs the holder from.
        val classpath = System.getProperty("java.class.path")
        val child = ProcessBuilder(java, "-cp", classpath, PersonaLockFileHolder::class.java.name, rig.lockFile(key.handle).path)
            .redirectError(File(rig.directory, "child.err"))
            .start()
        try {
            val lines = LinkedBlockingQueue<String>()
            thread(isDaemon = true) { child.inputStream.bufferedReader().forEachLine { lines.put(it) } }
            val locked = nextProtocolLine(lines)

            val composed = CompletableDeferred<Long>()
            val result = CompletableDeferred<Result<SignedNext>>()
            val signer = AtomicReference<Thread>()
            thread {
                signer.set(Thread.currentThread())
                val outcome = runBlocking {
                    try {
                        Result.success(key.signNext({ seq, prev -> layoutAt(seq, prev).also { composed.complete(seq) } }, ::wireOf))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                }
                result.complete(outcome)
            }
            val waitedOnTheFileLock = awaitParkedInFileLock(signer)
            val composedWhileHeld = composed.isCompleted
            child.outputStream.bufferedWriter().apply { write("go\n"); flush() }
            val released = nextProtocolLine(lines)
            val signed = withTimeout(REAL_TIME_BOUND) { result.await() }
            val seq = composed.await()

            assertAll(
                { assertEquals("LOCKED", locked, "rig: the other process holds the lock file; stderr: ${File(rig.directory, "child.err").readText()}") },
                { assertTrue(waitedOnTheFileLock, "this process's signNext waited in FileChannel.lock") },
                { assertFalse(composedWhileHeld, "and composed nothing while the other process held the lock") },
                { assertEquals("RELEASED", released, "rig: the other process let go") },
                { assertNull(signed.exceptionOrNull(), "then signNext ran: ${signed.exceptionOrNull()}") },
                { assertEquals(2L, seq, "and composed the next seq") },
            )
        } finally {
            child.destroyForcibly()
        }
    }

    /** A key that fails its read-back as it is made is not kept: no head file, no Keystore key, not listed. */
    @Test
    fun aKeyThatFailsAsItIsMadeLeavesNothing(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val store = rig.open()
        rig.keystore.signFault = { IllegalStateException("rig: the Keystore failed mid-operation") }
        val made = thrownBy { store.newPersonaKey() }
        rig.keystore.signFault = null
        val listed = store.personaKeyHandles()
        // The handle's lock file stays, empty, as it does after any forget.
        val files = rig.directory.listFiles().orEmpty().map { it.name }
            .filter { it.startsWith(AndroidKeystorePersonaKeys.PREFIX) && !it.endsWith(AndroidKeystorePersonaKeys.LOCK_SUFFIX) }

        assertAll(
            { assertEquals(2, rig.keystore.generated, "precondition: both keys were made before the read-back failed") },
            { assertIs<IllegalStateException>(made, "newPersonaKey throws") },
            { assertEquals(emptyList(), listed, "no handle is listed") },
            { assertEquals(emptyList(), files, "no head file is left") },
            { assertEquals(0, rig.keystore.heldCount(), "no Keystore key is left") },
        )
    }

    /**
     * The rename is the commit point. When forcing the directory fails after the new head file is
     * renamed into place, the head has already moved, so `signNext` returns the statement rather than
     * throwing, and the next one names it as `prev`.
     */
    @Test
    fun directoryForceFailingAfterTheRenameStillReturnsTheKeptStatement(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val rig = Rig()
        val key = rig.open().newPersonaKey()
        val calls = mutableListOf<Composed>()
        key.signNext(composer(calls), ::wireOf)

        rig.failNextForce.set(true)
        val outcome = try {
            Result.success(key.signNext(composer(calls), ::wireOf))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
        val head = key.lastSigned()
        val headAfterRestart = rig.open().personaKey(key.handle)?.lastSigned()
        key.signNext(composer(calls), ::wireOf)
        val returned = outcome.getOrNull()

        assertAll(
            { assertEquals(1, rig.forcesFailed.get(), "rig: the directory force failed once, after the rename") },
            { assertNull(outcome.exceptionOrNull(), "signNext returns the statement its head already holds") },
            { assertContentEquals(returned?.let(::wireOf), head, "lastSigned is what signNext returned") },
            { assertContentEquals(returned?.let(::wireOf), headAfterRestart, "and so after a restart") },
            { assertEquals(listOf(1L, 2L, 3L), calls.map { it.seq }, "the next statement takes the seq after it") },
            { assertEquals(returned?.layout?.let(StatementHash::of), calls.last().prev, "and names it as prev") },
        )
    }

    /**
     * Two stores over one directory in one process, racing `signNext` on one key from real threads,
     * take every seq once, in one chain: the handle's lock is the process's, not one store's.
     */
    @Test
    fun realThreadsOnTwoStoresTakeEverySeqOnce(): Unit = runBlocking {
        val rig = Rig()
        val first = rig.open()
        val made = first.newPersonaKey()
        val views = listOf(made, assertNotNull(rig.open().personaKey(made.handle)))
        val inCompose = AtomicInteger()
        val overlaps = AtomicInteger()
        val completed = AtomicInteger()
        val calls = ConcurrentLinkedQueue<Composed>()

        val results = withTimeout(REAL_TIME_BOUND) {
            withContext(Dispatchers.Default) {
                List(CALLERS) { index ->
                    async {
                        views[index % views.size].signNext(
                            { seq, prev ->
                                if (inCompose.incrementAndGet() > 1) overlaps.incrementAndGet()
                                delay(1)
                                inCompose.decrementAndGet()
                                layoutAt(seq, prev).also { calls += Composed(seq, prev, it) }
                            },
                            ::wireOf,
                        ).also { completed.incrementAndGet() }
                    }
                }.awaitAll()
            }
        }
        val bySeq = calls.sortedBy { it.seq }
        val head = rig.open().personaKey(made.handle)?.lastSigned()
        val highest = results.first { it.layout.contentEquals(bySeq.last().layout) }

        assertAll(
            { assertEquals(CALLERS, completed.get(), "every caller's signNext ran to the end") },
            { assertEquals(0, overlaps.get(), "no two composes ran at once") },
            { assertEquals((1L..CALLERS).toList(), bySeq.map { it.seq }, "every seq from 1 to $CALLERS once") },
            { assertTrue(bySeq.zipWithNext().all { (a, b) -> b.prev == StatementHash.of(a.layout) }, "one chain, each naming the one before") },
            { assertContentEquals(wireOf(highest), head, "the head on disk is the highest seq's") },
        )
    }

    /**
     * A lock file that cannot be opened is the store's failure, with its `IOException` as the cause, and
     * [PersonaStore.open] throws it unchanged: `personaKey` takes the lock, so a read-only remount fails
     * every handle's, and hiding a persona for each would hide them all (#4411).
     */
    @Test
    fun aLockFileThatCannotBeOpenedFailsThePersonaStoresOpen(): Unit = runBlocking {
        val rig = Rig()
        val durable = InMemoryDurableStore()
        val minted = PersonaStore.open(durable, rig.open()).mint(Random(4411))
        val repair = rig.blockLockFile(rig.lockFile(minted.key.handle))
        val read = thrownBy { rig.open().personaKey(minted.key.handle) }
        val opened = thrownBy { PersonaStore.open(durable, rig.open()) }
        repair.repair()
        val after = PersonaStore.open(durable, rig.open()).personas().map { it.id }

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(read, "personaKey: $read") },
            { assertIs<IOException>(read?.cause, "its cause: ${read?.cause}") },
            { assertIs<PersonaKeyStoreUnavailableException>(opened, "open: $opened") },
            { assertEquals(listOf(minted.id), after, "once the lock opens the persona does") },
        )
    }

    /**
     * A lock file something else in this process holds, as a second class loader's kuilt would, fails
     * [PersonaStore.open] too. It arrives as `OverlappingFileLockException`, an [IllegalStateException],
     * and `personaKey` takes the lock here, so left alone it would hide the persona.
     */
    @Test
    fun aLockHeldElsewhereInThisProcessFailsThePersonaStoresOpen(): Unit = runBlocking {
        val rig = Rig()
        val durable = InMemoryDurableStore()
        val minted = PersonaStore.open(durable, rig.open()).mint(Random(4411))
        var opened: PersonaStore? = null
        val refused = FileChannel.open(rig.lockFile(minted.key.handle).toPath(), StandardOpenOption.WRITE).use { held ->
            held.lock()
            thrownBy { opened = PersonaStore.open(durable, rig.open()) }
        }
        val after = PersonaStore.open(durable, rig.open()).personas().map { it.id }

        assertAll(
            { assertIs<PersonaKeyStoreUnavailableException>(refused, "open: $refused, or it opened with ${opened?.personas()?.size} of 1 personas") },
            { assertIs<OverlappingFileLockException>(refused?.cause, "its cause: ${refused?.cause}") },
            { assertEquals(listOf(minted.id), after, "once the lock is free the persona opens") },
        )
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** Whether [thread] is parked in `runBlocking` with its coroutine suspended. */
    private fun suspendedInRunBlocking(thread: Thread): Boolean =
        (thread.state == Thread.State.WAITING || thread.state == Thread.State.TIMED_WAITING) &&
            thread.stackTrace.any { it.className.endsWith("BlockingCoroutine") && it.methodName == "joinBlocking" }

    /**
     * On Android 12 and 12L, and on neither side of them, no key agreement is asked of the Keystore while a
     * persona key is made or opened, nor by the throwaway key that settles whose fault a failed read is: the
     * platform there can keep an agreement's operation slot for good (#4494). What it costs is a sealing key
     * whose halves do not match, which those two versions open. The signing key's self-test runs on all four.
     */
    @Test
    fun android12AsksForNoAgreementAndItsNeighboursStillSelfTestTheSealingKey(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val outcomes = listOf(30, 31, 32, 33).associateWith { sdk ->
            val rig = Rig(sdk = sdk)
            val store = rig.open()
            val (sound, badSealing, badSigning, unread) = List(4) { store.newPersonaKey() }
            val making = rig.keystore.agreementsAsked
            val opened = store.personaKey(sound.handle)
            val opening = rig.keystore.agreementsAsked - making

            val sealing = rig.sealingAlias(badSealing.handle)
            rig.keystore.plantSealing(sealing, rig.keystore.getCertificatePublicKey(sealing), FakeKeystore.newPair().private)
            val signing = rig.signingAlias(badSigning.handle)
            rig.keystore.plant(signing, rig.keystore.getCertificatePublicKey(signing), FakeKeystore.newPair().private)
            val mismatchedSealing = thrownBy { store.personaKey(badSealing.handle) }
            val mismatchedSigning = thrownBy { store.personaKey(badSigning.handle) }

            rig.keystore.damage(rig.signingAlias(unread.handle)) { NullPointerException() }
            val beforeThrowaway = rig.keystore.agreementsAsked to rig.keystore.generatedAliases.size
            val blamed = thrownBy { store.personaKey(unread.handle) }
            SealingSelfTest(
                making = making,
                opening = opening,
                throwaway = rig.keystore.agreementsAsked - beforeThrowaway.first,
                mismatchedSealingRefused = mismatchedSealing is IllegalStateException,
                soundKeyAndTheRestOfTheChecks = opened?.sealingKey == sound.sealingKey && mismatchedSigning is IllegalStateException &&
                    blamed is IllegalStateException && rig.keystore.generatedAliases.size == beforeThrowaway.second + 2,
            )
        }
        val tested = SealingSelfTest(making = 4, opening = 1, throwaway = 1, mismatchedSealingRefused = true)
        val skipped = SealingSelfTest(making = 0, opening = 0, throwaway = 0, mismatchedSealingRefused = false)

        assertEquals(mapOf(30 to tested, 31 to skipped, 32 to skipped, 33 to tested), outcomes)
    }

    /** What one Android version did, for [android12AsksForNoAgreementAndItsNeighboursStillSelfTestTheSealingKey]: agreements asked, and refusals. */
    private data class SealingSelfTest(
        val making: Int,
        val opening: Int,
        val throwaway: Int,
        val mismatchedSealingRefused: Boolean,
        val soundKeyAndTheRestOfTheChecks: Boolean = true,
    )

    /** One store's world: a fake Keystore, an alias, a directory, and the store's test hooks. */
    internal class Rig(
        private val afterHeadRead: suspend () -> Unit = {},
        private val beforeHeadRename: () -> Unit = {},
        private val beforeDirectoryForce: () -> Unit = {},
        private val beforeMarker: () -> Unit = {},
        private val sdk: Int = SDK,
    ) {
        val keystore = FakeKeystore()
        val alias = "kuilt-identity-test-${UUID.randomUUID()}"
        val directory: File = Files.createTempDirectory("kuilt-keystore-persona").toFile()
        val failWrite = AtomicBoolean(false)
        val failNextForce = AtomicBoolean(false)
        val forcesFailed = AtomicInteger()

        fun open() = AndroidKeystoreDeviceKeyStore(
            alias,
            directory,
            keystore,
            sdk,
            { NOW },
            beforeKeyIsMade = {},
            beforePersonaHeadRename = {
                if (failWrite.getAndSet(false)) throw IOException("rig: the disk is full")
                beforeHeadRename()
            },
            beforePersonaDirectoryForce = {
                if (failNextForce.getAndSet(false)) {
                    forcesFailed.incrementAndGet()
                    throw IOException("rig: EINVAL forcing the directory")
                }
                beforeDirectoryForce()
            },
            beforePersonaMarker = beforeMarker,
            afterPersonaHeadRead = afterHeadRead,
        )

        fun signingAlias(handle: PersonaKeyHandle): String = AndroidKeystorePersonaKeys.signingAlias(alias, handle)

        fun sealingAlias(handle: PersonaKeyHandle): String = AndroidKeystorePersonaKeys.sealingAlias(alias, handle)

        fun headFile(handle: PersonaKeyHandle): File = AndroidKeystorePersonaKeys.headFile(directory, handle)

        fun lockFile(handle: PersonaKeyHandle): File = AndroidKeystorePersonaKeys.lockFile(directory, handle)

        fun markerFile(handle: PersonaKeyHandle): File = AndroidKeystorePersonaKeys.markerFile(directory, handle)

        fun fixture(): PersonaKeyStoreFixture = object : PersonaKeyStoreFixture {
            override suspend fun newStore(): DeviceKeyStore = open()

            override suspend fun reopen(): DeviceKeyStore = open()

            override suspend fun snapshot(): PersonaKeyStoreBackup {
                val files = backedUp().associate { it.name to it.readBytes() }
                val keys = keystore.snapshot()
                return PersonaKeyStoreBackup {
                    backedUp().forEach { check(it.delete()) { "rig: could not delete $it" } }
                    files.forEach { (name, bytes) -> File(directory, name).writeBytes(bytes) }
                    keys()
                }
            }

            override fun failNextWrite() = failWrite.set(true)

            /** The signing key deleted from the Keystore while its head file stays. */
            override suspend fun damageKey(handle: PersonaKeyHandle) {
                val signing = signingAlias(handle)
                check(keystore.holds(signing) && headFile(handle).exists()) { "rig: no persona key under $handle to damage" }
                keystore.delete(signing)
            }

            /**
             * The head file made unreadable to the process, as a file with the wrong owner or mode is, and
             * checked: a superuser reads straight through, and a readable file would pass the property.
             */
            override suspend fun makeUnreadable(handle: PersonaKeyHandle) {
                val head = headFile(handle)
                check(head.exists()) { "rig: no head file under $handle to make unreadable" }
                check(head.setReadable(false, false)) { "rig: could not take read permission from $head" }
                val refused = try {
                    head.readBytes()
                    false
                } catch (_: IOException) {
                    true
                }
                check(refused) { "rig: $head is still readable without read permission, as it is to a superuser; this test cannot run as root" }
            }

            override suspend fun breakLock(handle: PersonaKeyHandle): PersonaKeyStoreRepair = blockLockFile(lockFile(handle))

            override suspend fun breakListing(): PersonaKeyStoreRepair = moveAway(directory)

            override suspend fun breakErase(handle: PersonaKeyHandle): PersonaKeyStoreRepair = blockErase(headFile(handle))

            override suspend fun refuseChanges(): PersonaKeyStoreRepair = refuseChangesTo(directory)

            /** Every call to the Keystore throws, as from a stopped keystore2. */
            override suspend fun refuseEveryKey(): PersonaKeyStoreRepair {
                keystore.down = { NullPointerException() }
                return PersonaKeyStoreRepair { keystore.down = null }
            }
        }

        /** A directory where the lock file was, so opening it is refused, to a superuser too. */
        fun blockLockFile(lock: File): PersonaKeyStoreRepair {
            lock.delete()
            check(lock.mkdir()) { "rig: could not put a directory at $lock" }
            return PersonaKeyStoreRepair { check(lock.delete()) { "rig: could not remove $lock" } }
        }

        /** The store's directory moved away, and moved back by the repair. */
        private fun moveAway(directory: File): PersonaKeyStoreRepair {
            val away = File(directory.parentFile, "${directory.name}-away")
            check(directory.renameTo(away)) { "rig: could not move $directory away" }
            return PersonaKeyStoreRepair { check(away.renameTo(directory)) { "rig: could not move $directory back" } }
        }

        /** Every regular file in the directory but the lock files: what a backup holds. */
        private fun backedUp(): List<File> =
            directory.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(AndroidKeystorePersonaKeys.LOCK_SUFFIX) }
    }

    private class Composed(val seq: Long, val prev: StatementHash?, val layout: ByteArray)

    private fun composer(calls: MutableList<Composed> = mutableListOf()): suspend (Long, StatementHash?) -> ByteArray =
        { seq, prev -> layoutAt(seq, prev).also { calls += Composed(seq, prev, it) } }

    private suspend fun thrownBy(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        e
    }

    /** What [block] returned or threw. Cancellation of this test is never a verdict. */
    private suspend fun <T> thrownOrValue(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    /**
     * The child's next line of [PROTOCOL], skipping anything else it prints, or `null` when none arrives
     * within [CHILD_WAIT_SECONDS].
     */
    private fun nextProtocolLine(lines: LinkedBlockingQueue<String>): String? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CHILD_WAIT_SECONDS)
        while (true) {
            val line = lines.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: return null
            if (line.startsWith("$PROTOCOL ")) return line.removePrefix("$PROTOCOL ")
        }
    }

    /** Polls [thread]'s stack until it is inside `FileChannelImpl.lock`, or [LOCK_POLLS] polls pass. */
    private suspend fun awaitParkedInFileLock(thread: AtomicReference<Thread>): Boolean {
        repeat(LOCK_POLLS) {
            val parked = thread.get()?.stackTrace.orEmpty().any { it.className.endsWith("FileChannelImpl") && it.methodName == "lock" }
            if (parked) return true
            delay(LOCK_POLL_INTERVAL)
        }
        return false
    }

    private companion object {
        const val SDK = 33
        const val NOW = 1_700_000_000_000L
        const val CALLERS = 24
        const val CHILD_WAIT_SECONDS = 60L
        const val LOCK_POLLS = 600
        const val LOCK_POLL_INTERVAL = 50L
        val REAL_TIME_BOUND = 60.seconds
    }
}

/**
 * The other process in [AndroidKeystorePersonaKeyStoreTest.anotherProcessHoldingTheLockFileKeepsSignNextWaiting]:
 * locks the file at `args[0]`, prints `LOCKED` (after [PROTOCOL]), waits for a line on stdin, lets go,
 * and prints `RELEASED`. Plain `java.nio`, so it runs outside Robolectric.
 */
object PersonaLockFileHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val lock = channel.lock()
            println("$PROTOCOL LOCKED")
            System.out.flush()
            readlnOrNull()
            lock.release()
        }
        println("$PROTOCOL RELEASED")
        System.out.flush()
    }
}

/** What starts each line [PersonaLockFileHolder] prints for the test, so other stdout is ignored. */
internal const val PROTOCOL = "kuilt-persona-lock-holder:"

/**
 * A persona-tagged layout carrying [seq] and [prev], in the header every persona statement opens with:
 * `u16 tag length ‖ tag ‖ version ‖ (u16 length ‖ field)…`. Its tag is one no real statement uses.
 */
internal fun layoutAt(seq: Long, prev: StatementHash?): ByteArray {
    val tag = "kuilt/persona-android-test"
    val fields = listOf(ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (Long.SIZE_BYTES - 1 - it))).toByte() }, prev?.bytes ?: ByteArray(0))
    val out = mutableListOf<Byte>()
    fun u16(value: Int) {
        out += (value ushr 8).toByte()
        out += value.toByte()
    }
    u16(tag.length)
    tag.forEach { out += it.code.toByte() }
    out += 1
    fields.forEach { field ->
        u16(field.size)
        field.forEach { out += it }
    }
    return out.toByteArray()
}

private fun wireOf(layout: ByteArray, signature: StatementSignature): ByteArray =
    layout + signature.signer.compressedPoint() + signature.value

private fun wireOf(signed: SignedNext): ByteArray = wireOf(signed.layout, signed.signature)

/** Takes the write permission from [directory], which still lists and reads, and checks that it took. */
internal fun refuseChangesTo(directory: File): PersonaKeyStoreRepair {
    check(directory.setWritable(false)) { "rig: could not take write permission from $directory" }
    val refused = try {
        !File(directory, "rig").createNewFile()
    } catch (_: IOException) {
        true
    }
    check(refused) { "rig: $directory still takes a new file, as it does from a superuser; this test cannot run as root" }
    return PersonaKeyStoreRepair { check(directory.setWritable(true)) { "rig: could not give $directory its write permission back" } }
}

/** A directory with a file in it where the head file [head] was, which cannot be deleted as a file. */
internal fun blockErase(head: File): PersonaKeyStoreRepair {
    val away = File(head.parentFile.parentFile, "${head.parentFile.name}-${head.name}")
    val inTheWay = File(head, "in-the-way")
    check(head.renameTo(away) && head.mkdir() && inTheWay.createNewFile()) { "rig: could not block $head" }
    return PersonaKeyStoreRepair {
        check(inTheWay.delete() && head.delete() && away.renameTo(head)) { "rig: could not put $head back" }
    }
}
