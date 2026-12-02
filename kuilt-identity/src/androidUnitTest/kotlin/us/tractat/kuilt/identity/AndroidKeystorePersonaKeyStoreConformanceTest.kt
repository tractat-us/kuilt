package us.tractat.kuilt.identity

// ALLOW-realDispatcher: realThreadsOnTwoStoresTakeEverySeqOnce races signNext on real threads, which no test dispatcher can do.
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import us.tractat.kuilt.conformance.PersonaKeyStoreBackup
import us.tractat.kuilt.conformance.PersonaKeyStoreConformanceSuite
import us.tractat.kuilt.conformance.PersonaKeyStoreFixture
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
 * [AndroidKeystoreDeviceKeyStore]'s persona keys against the whole [PersonaKeyStoreConformanceSuite],
 * over a [FakeKeystore] and a fresh temp directory per fixture, plus what only this store has: two
 * Keystore keys per handle, self-tested on read, and a head file whose rename is the commit.
 *
 * The fixture's hooks:
 * - **reopen:** a new store over the same fake Keystore, alias and directory, as a new launch;
 * - **backup:** every file in the directory but the lock file, and every entry the fake Keystore
 *   holds, put back together. A real Keystore key never travels with a backup; this is the suite's
 *   restore, which rewinds the medium as a whole;
 * - **failed write:** the store's own hook throws once, after the new head file is written and forced
 *   and before it is renamed into place, which is the write that carries the head;
 * - **damaged key:** the handle's signing key deleted from the Keystore while its head file stays, as
 *   a Keystore that lost a key leaves it;
 * - **device key store:** a new store over the same alias and directory on every call.
 *
 * Like [AndroidKeystoreDeviceKeyStoreConformanceTest] it runs the store's logic over a fake of the
 * Keystore, which signs and agrees in the JVM's own provider; `androidInstrumentedTest`'s
 * `AndroidKeystorePersonaKeyStoreDeviceConformanceTest` runs the same suite over the real one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class AndroidKeystorePersonaKeyStoreConformanceTest : PersonaKeyStoreConformanceSuite() {
    override suspend fun newFixture(): PersonaKeyStoreFixture = Rig().fixture()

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

        store.forgetPersonaKey(key.handle)
        val heldAfter = listOf(rig.signingAlias(key.handle), rig.sealingAlias(key.handle)).filter(rig.keystore::holds)

        assertAll(
            { assertEquals(2, generated, "precondition: one signing key and one sealing key were made") },
            { assertEquals(key.id, signingName, "the signing key is the Keystore key under the signing alias") },
            { assertContentEquals(key.sealingKey.compressedPoint(), sealingName?.compressedPoint(), "the sealing key is the one under the sealing alias") },
            { assertFalse(rig.headFile(key.handle).exists(), "the head file is gone") },
            { assertEquals(emptyList(), heldAfter, "and so are both Keystore keys") },
        )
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
        val files = rig.directory.listFiles().orEmpty().map { it.name }.filter { it.startsWith(AndroidKeystorePersonaKeys.PREFIX) }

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

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** One store's world: a fake Keystore, an alias, a directory, and the store's two write hooks. */
    private class Rig {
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
            SDK,
            { NOW },
            beforeKeyIsMade = {},
            beforePersonaHeadRename = { if (failWrite.getAndSet(false)) throw IOException("rig: the disk is full") },
            beforePersonaDirectoryForce = {
                if (failNextForce.getAndSet(false)) {
                    forcesFailed.incrementAndGet()
                    throw IOException("rig: EINVAL forcing the directory")
                }
            },
        )

        fun signingAlias(handle: PersonaKeyHandle): String = AndroidKeystorePersonaKeys.signingAlias(alias, handle)

        fun sealingAlias(handle: PersonaKeyHandle): String = AndroidKeystorePersonaKeys.sealingAlias(alias, handle)

        fun headFile(handle: PersonaKeyHandle): File = AndroidKeystorePersonaKeys.headFile(directory, handle)

        fun fixture(): PersonaKeyStoreFixture = object : PersonaKeyStoreFixture {
            override suspend fun newStore(): PersonaKeyStore = open()

            override suspend fun reopen(): PersonaKeyStore = open()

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

            override suspend fun deviceKeyStore(): DeviceKeyStore = open()
        }

        /** Every regular file in the directory but the device store's lock file: what a backup holds. */
        private fun backedUp(): List<File> =
            directory.listFiles().orEmpty().filter { it.isFile && it.name != AndroidKeystoreDeviceKeyStore.LOCK_FILE }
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

    private companion object {
        const val SDK = 33
        const val NOW = 1_700_000_000_000L
        const val CALLERS = 24
        val REAL_TIME_BOUND = 60.seconds
    }
}

/**
 * A persona-tagged layout carrying [seq] and [prev], in the header every persona statement opens with:
 * `u16 tag length ‖ tag ‖ version ‖ (u16 length ‖ field)…`. Its tag is one no real statement uses.
 */
private fun layoutAt(seq: Long, prev: StatementHash?): ByteArray {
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
