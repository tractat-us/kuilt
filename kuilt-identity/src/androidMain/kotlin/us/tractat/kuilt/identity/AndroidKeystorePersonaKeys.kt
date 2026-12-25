package us.tractat.kuilt.identity

import android.os.Build
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyAgreement
import kotlin.coroutines.cancellation.CancellationException

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.AndroidKeystoreDeviceKeyStore")

/**
 * The persona keys an [AndroidKeystoreDeviceKeyStore] keeps. [AndroidKeystoreDeviceKeyStore] says what
 * a reader of the store needs to know; this class is how it is done.
 *
 * Each [PersonaKeyHandle] names two Keystore keys and one file, with a second file while work on it is
 * unfinished:
 *
 * - the signing key, an EC P-256 key for signing alone, under [signingAlias];
 * - the sealing key, an EC P-256 key for key agreement alone (`PURPOSE_AGREE_KEY`), under
 *   [sealingAlias];
 * - the head file, [headFile], in the store's no-backup directory: the key's chain head once it has
 *   signed, and nothing before. Its presence is what makes the handle a key of this store;
 * - the marker, [markerFile], empty: there from before the key is made, or its head file deleted,
 *   until that work is done.
 *
 * Both keys are made first, when the key is, and never rewritten; only the head file changes after.
 * The head file is written whole to a temporary file, forced, and renamed over the old one, so a
 * crash leaves the head before or the head after. It carries its own SHA-256, so a file that was cut
 * short or changed is refused rather than read as a different head.
 *
 * **The head is not in the keys' write, so the store relies on the keys never being rewritten.** Only
 * the head file moves, and neither the Keystore nor the no-backup directory is copied by Auto Backup or
 * a device-to-device transfer, so Android's own restore brings back neither half. One path is left
 * open: a backup tool running as root that restores the app's files alone rewinds the head while the
 * Keystore keys survive. The next [PersonaDeviceKey.signNext] then reuses a seq the persona has already
 * seen (plan scenario B6), which the persona's fork alert (Decided 28) surfaces; nothing here prevents
 * it.
 *
 * **A Keystore key with no head file is deleted only when its marker is there.** A crash while a key is
 * made or forgotten leaves such a key, and so does a head file that was lost. The files alone cannot
 * tell the two apart, and a persona key cannot be made again, so [writeMarker] writes the marker, durably,
 * before the first step that could leave a key headless, and [unmark] deletes it after the last. Losing
 * files can only lose the marker too, and then the key is kept, however many launches follow, for the
 * files to come back to. The first [personaKeyHandles] call on each store acts on the markers a crash
 * left ([sweepUnfinished]):
 *
 * - **no head file:** the keys go, and then the marker. A key half made named no persona yet, and a key
 *   half forgotten was meant to go;
 * - **a head file:** the marker goes. The key was finished, or its forget had deleted nothing yet and is
 *   the caller's to repeat. A marker left there would cost the key if its head file were lost later.
 *
 * Both are decided under the handle's lock, which a make or a forget holds from before its marker is
 * written until after it is gone, so neither is mistaken for a crash while it runs. A sweep that fails is
 * logged and tried again on the next listing. What is never swept: a key a crash left before kuilt wrote
 * markers, and one whose marker was lost with the other files. Only [forgetEveryPersonaKey] with nothing
 * kept, or a forget of its handle, deletes those.
 *
 * **A failed read is the key's fault or the Keystore's, and a throwaway key settles it** ([judged]). It is a
 * whole persona key, a signing half and a sealing half, made, read back as any is and deleted ([probe]), so
 * a Keystore that fails only one use of a key fails it too. [forgetEveryPersonaKey] makes its signing half as
 * well, to check the Keystore's list by ([handlesInKeystore]). Its aliases hold a `:`, which no persona key's
 * and no app id's does, so nothing here or in another app id's store takes them for a key of its own. It
 * has a lock file and a marker as a persona key has: probes in two stores or processes take turns, and one
 * a crash left is deleted by the next store's first listing.
 *
 * **On Android 12 and 12L the sealing key is not self-tested**, when it is made, opened or tried on a
 * throwaway key: [agreementMayKeepASlot] says why, and what that leaves unnoticed.
 *
 * **The rename is the commit point.** A failure up to and including it leaves the old head, and
 * [PersonaDeviceKey.signNext] throws with nothing kept. Once the new file is renamed into place the
 * head has moved, so a failure after it (forcing the directory) is logged and the statement is
 * returned: a throw there would tell the caller nothing was kept while the next statement named it
 * as `prev`.
 *
 * **Every call on a handle holds its lock**: a mutex per handle and directory shared by every store in
 * this process, then a [FileChannel.lock] on `persona-<handle>.lock` across processes, as the device
 * key's calls do on theirs. Two stores, or two processes of one app, on one key therefore take turns,
 * and each composes the seq after the other's. The lock files are created owner-only, hold nothing,
 * and stay after their key is forgotten: deleting a file another process may be waiting to lock would
 * let two processes hold two locks on one handle. The lock is not re-entrant, so a `compose` that
 * calls [personaKey] or [PersonaDeviceKey.signNext] on its own handle waits forever, and a
 * [personaKey] read waits behind another process's whole `signNext` on that handle.
 *
 * @param storeAlias the device key's alias, which every persona key alias starts with, so two apps'
 *   ids in one process never share a key.
 * @param directory the store's no-backup directory, which must exist.
 * @param sdkInt the Android version, which decides how much a Keystore failure can say ([blame]).
 * @param beforeRename called after a new head file is written and forced and before it is renamed
 *   into place: the conformance suite's failed write. A throw from it leaves the old head.
 * @param beforeDirectoryForce called after the rename, before the directory is forced: a test's
 *   failing force. A throw from it is logged like the force's own. Called as well before the force that
 *   follows a marker written or a head file deleted.
 * @param beforeMarker called before a marker is written, under the handle's lock: a test's storage that
 *   turns read-only there. An `IOException` from it is a marker that could not be written.
 * @param afterHeadRead called by [personaKey] after it reads the head file and before it reads the
 *   Keystore, under the handle's lock: a test's place to park a read while a forget is attempted.
 */
internal class AndroidKeystorePersonaKeys(
    private val storeAlias: String,
    directory: File,
    private val backend: KeystoreBackend,
    private val sdkInt: Int,
    private val selfTestVerifier: SelfTestVerifier,
    private val beforeRename: () -> Unit,
    private val beforeDirectoryForce: () -> Unit,
    private val beforeMarker: () -> Unit = {},
    private val afterHeadRead: suspend () -> Unit = {},
) : PersonaKeyRecords {
    private val directory: File = directory.absoluteFile

    /** Tells a failure of the directory from a failure of one file in it. */
    private val keyDirectory = KeyDirectory(this.directory.toPath())

    /** Keys [LOCK_MUTEXES], so two stores over one directory by two spellings share a mutex. */
    private val realDirectory: String = this.directory.canonicalPath

    /** Whether this store has acted on every marker a crash left; set once a sweep has. */
    private val swept = AtomicBoolean(false)

    /**
     * @throws IllegalStateException when the Keystore makes no key that reads back, or the head file cannot be
     *   written, with no key kept.
     * @throws PersonaKeyStoreUnavailableException when the lock file or the marker cannot be written, with
     *   no key made.
     */
    override suspend fun newPersonaKey(): PersonaDeviceKey {
        while (true) {
            val handle = PersonaKeyHandle.random()
            val made = exclusively(handle) { if (headFile(directory, handle).exists()) null else make(handle) }
            if (made != null) return made
        }
    }

    /**
     * The key kept under [handle], read back from the Keystore: the signing key signs for the name its
     * certificate gives, and the sealing key agrees the same secret with a fresh key as its
     * certificate's public half does. The sealing half is not tested on Android 12 and 12L
     * ([agreementMayKeepASlot]).
     *
     * @throws IllegalStateException when the head file is there and the record fails its read-back:
     *   a head file that is not one or cannot be read, a key missing from the Keystore, a key that fails its
     *   self-test, or one the Keystore will not use while it is otherwise well ([judged]). Nothing is
     *   replaced or deleted, since a new key would not be the persona's.
     * @throws PersonaKeyStoreUnavailableException when the handle's lock file cannot be opened or locked, as
     *   on storage remounted read-only, the directory cannot be searched, or the Keystore is unwell.
     *
     * Under the handle's lock, so a forget in this process or another lands wholly before the read,
     * which then answers `null`, or wholly after it, never between the head file and the Keystore,
     * where it would look like a damaged record.
     */
    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? = personaKey(handle, pass = null)

    /** [personaKey], asking at most once in [pass] whether the Keystore works. */
    suspend fun personaKey(handle: PersonaKeyHandle, pass: ReadPass?): PersonaDeviceKey? = try {
        exclusively(handle) {
            if (readHead(handle) == null) {
                null
            } else {
                afterHeadRead()
                read(handle)
            }
        }
    } catch (fault: KeyReadFault) {
        // With the handle's lock let go: the throwaway key takes a lock of its own.
        currentCoroutineContext().ensureActive()
        throw judged(handle, fault, pass)
    }

    /**
     * What [personaKey] throws for [fault]: [fault] itself, an [IllegalStateException], when the key is to
     * blame, and [PersonaKeyStoreUnavailableException] when the Keystore is.
     *
     * A Keystore seen to work is not asked again in the same [pass]. One seen not to is not remembered: the
     * throw ends the open.
     */
    private suspend fun judged(handle: PersonaKeyHandle, fault: KeyReadFault, pass: ReadPass?): RuntimeException {
        val keyIsToBlame = when (blame(fault.failure, sdkInt)) {
            Blame.KEY -> true
            Blame.KEYSTORE -> false
            Blame.UNSAID -> pass?.keyStoreWorks == true || probe().also { works -> if (works) pass?.keyStoreWorks = true }
        }
        if (keyIsToBlame) return fault
        return PersonaKeyStoreUnavailableException(
            "kuilt-identity: the Android Keystore is not working, so persona key $handle could not be read (${fault.failure.description})",
            fault.failure.cause,
        )
    }

    /**
     * Whether the Keystore can make, use and delete a persona key, tried on a throwaway one under
     * [PROBE_LOCK]. A delete that fails is a Keystore that does not work, like any other step: the marker
     * then stays, and the next listing deletes the key.
     *
     * The device key asks the same before it is replaced (#4478).
     *
     * @throws PersonaKeyStoreUnavailableException when the lock file or the marker cannot be written.
     */
    suspend fun probe(): Boolean = locked(PROBE, File(directory, PROBE_LOCK)) {
        mark(PROBE, File(directory, PROBE_MARKER))
        var used = false
        var deleted = false
        try {
            backend.generate(probeAlias("signing"))
            backend.generateSealing(probeAlias("sealing"))
            readHalves(PROBE, probeAlias("signing"), probeAlias("sealing"))
            used = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "kuilt-identity: the Android Keystore could not make and use $PROBE; no key is blamed for it" }
        } finally {
            deleted = deleteProbe()
        }
        used && deleted
    }

    /** Deletes the throwaway key and then its marker, under [PROBE_LOCK]; says whether the Keystore did. */
    private fun deleteProbe(): Boolean {
        try {
            backend.delete(probeAlias("signing"))
            backend.delete(probeAlias("sealing"))
        } catch (e: Exception) {
            logger.warn { "kuilt-identity: could not delete $PROBE (${e::class.simpleName}); the next listing tries again" }
            return false
        }
        unmark(PROBE, File(directory, PROBE_MARKER))
        return true
    }

    /** Deletes a throwaway key a crash left, unless a probe is running; says whether none is left. */
    private suspend fun sweepProbe(): Boolean {
        val marker = File(directory, PROBE_MARKER)
        if (!marker.exists()) return true
        var gone = false
        lockedIfFree(PROBE, File(directory, PROBE_LOCK)) { gone = !marker.exists() || deleteProbe() }
        return gone
    }

    private fun probeAlias(half: String): String = "$storeAlias:probe-$half"

    /**
     * Every handle with a head file; the first call on each store also sweeps what a crash left
     * unfinished. A sweep that fails, on a lock file included, is logged: it hides no persona.
     *
     * @throws PersonaKeyStoreUnavailableException when the directory cannot be listed.
     */
    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> {
        if (!swept.get()) {
            try {
                if (sweepUnfinished()) swept.set(true)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                logger.warn { "kuilt-identity: could not finish what a crash left of some persona keys (${e::class.simpleName}); the next listing tries again" }
            }
        }
        return keyDirectory.names("$PREFIX*$SUFFIX")
            .mapNotNull { HANDLE_FILE.matchEntire(it)?.groupValues?.get(1) }
            .sorted().map(::PersonaKeyHandle)
    }

    /**
     * Acts on every marker: deletes the Keystore keys of a handle whose head file is certainly absent, and
     * then the marker, or the marker alone when the head file is certainly there. A head file that cannot
     * be checked leaves both. The Keystore is not listed: a key with no marker is not this sweep's.
     *
     * With no head file it waits for the handle's lock, since a make may be about to commit one, and looks
     * again. With one it does not wait: a `compose` that lists the handles would wait forever on the lock
     * its own `signNext` holds. A lock in use leaves that marker for the next listing.
     *
     * @return whether every marker was acted on.
     */
    private suspend fun sweepUnfinished(): Boolean {
        val noProbeLeft = sweepProbe()
        val marked = keyDirectory.names("$PREFIX*$MARKER_SUFFIX").mapNotNull { MARKER_FILE.matchEntire(it)?.groupValues?.get(1) }
        return marked.sorted().map(::PersonaKeyHandle).map { handle ->
            if (Files.notExists(headFile(directory, handle).toPath())) {
                exclusively(handle) { finish(handle) }
                true
            } else {
                ifFree(handle) { finish(handle) }
            }
        }.all { it } && noProbeLeft
    }

    /** What [sweepUnfinished] does to one marker, under [handle]'s lock, so no make or forget is running. */
    private suspend fun finish(handle: PersonaKeyHandle) {
        val head = headFile(directory, handle).toPath()
        when {
            // Its make or forget ended while this waited for the lock.
            Files.notExists(markerFile(directory, handle).toPath()) -> Unit
            Files.exists(head) -> unmark(handle)
            Files.notExists(head) -> {
                deleteLeftovers(handle)
                keystore("delete the keys of persona key $handle, which a crash left unfinished") { deleteKeys(handle) }
                unmark(handle)
                logger.warn { "kuilt-identity: deleted the keys of persona key $handle, which a crash left half made or half forgotten" }
            }
        }
    }

    /**
     * Forgets, as [forgetPersonaKey] does, every handle not under [keep] that has a head file, a temporary
     * file a crash left for one, a marker, or a Keystore key under this store's alias: what a forget of the
     * whole device erases. It reads no record, and it reaches the keys nothing in the directory names.
     *
     * The handles the directory names go first, so a Keystore that cannot be listed keeps no more than the
     * keys only it names.
     *
     * @throws IllegalStateException when a key cannot be forgotten, or the Keystore cannot be listed whole.
     *   Some keys may be gone already; forget again to finish.
     * @throws PersonaKeyStoreUnavailableException when a lock file cannot be opened or locked, the throwaway
     *   key's marker cannot be written, or the directory cannot be listed or searched.
     */
    override suspend fun forgetEveryPersonaKey(keep: Set<PersonaKeyHandle>) {
        val named = keyDirectory.names("$PREFIX*").mapNotNull { (ANY_HEAD_FILE.matchEntire(it) ?: MARKER_FILE.matchEntire(it))?.groupValues?.get(1) }
        forgetEach(named, keep)
        forgetEach(handlesInKeystore(), keep)
        sweepProbe()
    }

    private suspend fun forgetEach(handles: List<String>, keep: Set<PersonaKeyHandle>) =
        handles.toSortedSet().map(::PersonaKeyHandle).filter { it !in keep }.forEach { forgetPersonaKey(it) }

    /**
     * Every handle the Keystore holds a persona key alias for under this store's alias.
     *
     * A listing the Keystore fails answers the aliases it had, or none, and throws nothing ([KeystoreBackend]).
     * So a throwaway key is made first, and a list that does not name it is not the whole list. Asking after
     * the listing whether the Keystore works would miss a failure that has passed. The throwaway key's alias
     * sorts after every persona key's, so a list cut short in alias order leaves it out too.
     *
     * @throws IllegalStateException when the Keystore cannot make that key or list its aliases, or the list
     *   leaves the key out.
     */
    private suspend fun handlesInKeystore(): List<String> = locked(PROBE, File(directory, PROBE_LOCK)) {
        mark(PROBE, File(directory, PROBE_MARKER))
        val aliases = try {
            keystore("make $PROBE, to check the Keystore's list of aliases by") { backend.generate(probeAlias("signing")) }
            keystore("list the Keystore's aliases") { backend.aliases() }
        } finally {
            deleteProbe()
        }
        check(probeAlias("signing") in aliases) {
            "kuilt-identity: the Android Keystore's list of aliases leaves out $PROBE, made just before it, so it may leave out a " +
                "persona key; forget again to finish"
        }
        val pattern = Regex("${Regex.escape(storeAlias)}-persona-([0-9a-f]{32})-(?:signing|sealing)")
        aliases.mapNotNull { pattern.matchEntire(it)?.groupValues?.get(1) }
    }

    private fun deleteKeys(handle: PersonaKeyHandle) {
        backend.delete(signingAlias(storeAlias, handle))
        backend.delete(sealingAlias(storeAlias, handle))
    }

    /**
     * Writes the marker, then deletes, under the handle's lock, any temporary file a crash left, then the
     * head file, which is the commit: from then on the handle names nothing. Then deletes both Keystore
     * keys, whether or not there was a head file, and last the marker. A forget that stops after the commit
     * keeps its marker, so the next store's first listing finishes it, as forgetting the handle again does.
     *
     * @throws IllegalStateException when the marker cannot be written, or the head file or a temporary file
     *   cannot be deleted, with the [IOException] as its cause, no marker left, and the key as it was; or when
     *   the Keystore refuses to delete a key, and the handle already names nothing.
     * @throws PersonaKeyStoreUnavailableException when the lock file cannot be opened or locked, or the
     *   directory cannot be listed or searched, with nothing deleted.
     */
    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle): Unit = exclusively(handle) {
        markForForget(handle)
        var committed = false
        try {
            deleteLeftovers(handle)
            keyDirectory.deleteIfThere(headFile(directory, handle).toPath(), "the head file of persona key $handle")
            committed = true
        } finally {
            // This forget is over and the key is whole, so nothing is unfinished.
            if (!committed) unmark(handle)
        }
        settle()
        keystore("delete persona key $handle") { deleteKeys(handle) }
        unmark(handle)
    }

    /**
     * Makes both keys under [handle], reads them back, and writes a head file with no head, which is
     * the commit, between writing the marker and deleting it. Anything that fails before the commit
     * deletes both keys again and throws.
     */
    private suspend fun make(handle: PersonaKeyHandle): PersonaDeviceKey {
        mark("persona key $handle", markerFile(directory, handle))
        var kept = false
        try {
            keystore("make persona key $handle") {
                backend.generate(signingAlias(storeAlias, handle))
                backend.generateSealing(sealingAlias(storeAlias, handle))
            }
            val key = read(handle)
            commitOrThrow(handle, HeadRecord(head = null))
            kept = true
            settle()
            unmark(handle)
            return key
        } finally {
            if (!kept) discard(handle)
        }
    }

    /** Both of [handle]'s keys as a [PersonaDeviceKey], self-tested. */
    private suspend fun read(handle: PersonaKeyHandle): PersonaDeviceKey {
        val halves = readHalves("persona key $handle", signingAlias(storeAlias, handle), sealingAlias(storeAlias, handle))
        return KeystorePersonaKey(handle, halves.signing, halves.sealing)
    }

    private class Halves(val signing: DeviceKey, val sealing: PersonaSealingKey)

    /**
     * The keys under [signing] and [sealing], self-tested, for [who]; the sealing key only where
     * [agreementMayKeepASlot] is false, and elsewhere named from its certificate alone.
     *
     * @throws KeyReadFault when the Keystore or the provider failed, which [judged] weighs. A certificate
     *   that did not come back is one: the Keystore answers so when it fails as well as when there is none.
     * @throws IllegalStateException when what the Keystore holds is not a usable key: a verdict on the key.
     */
    private suspend fun readHalves(who: String, signing: String, sealing: String): Halves {
        val signer = reading("load $who's signing key") { backend.getKey(signing) }
            ?: refuse(who, "its signing key is not in the Keystore")
        val signingPublic = reading("read $who's signing certificate") { backend.getCertificatePublicKey(signing) }
            ?: throw KeyReadFault(KeystoreFailure.NoCertificate, "$who cannot be read: its signing key has no certificate in the Keystore")
        val key = when (val read = reading("self-test $who's signing key") { readBack(signingPublic, signer, selfTestVerifier) }) {
            is KeystoreRead.Usable -> read.key
            is KeystoreRead.Refused -> refuse(who, "its signing key cannot be used: ${read.reason}")
            is KeystoreRead.Failed -> {
                (read.failure.cause as? CancellationException)?.let { throw it }
                throw KeyReadFault(read.failure, "the Android Keystore could not read $who's signing key: ${read.failure.description}")
            }
        }
        val sealingPublic = reading("read $who's sealing certificate") { backend.getCertificatePublicKey(sealing) }
            ?: throw KeyReadFault(KeystoreFailure.NoCertificate, "$who cannot be read: its sealing key has no certificate in the Keystore")
        val sealingName = nameOf(sealingPublic) ?: refuse(who, "its sealing key is not a P-256 key (${sealingPublic.algorithm})")
        if (agreementMayKeepASlot(sdkInt)) return Halves(key, PersonaSealingKey(sealingName.compressedPoint()))
        val peer = reading("make a software key for $who's sealing self-test") { newProbe() }
        val throughCertificate = reading("agree a secret with $who's sealing certificate") {
            agreeInSoftware(peer.private, sealingPublic)
        }
        val agrees = try {
            reading("agree a secret with $who's sealing key") { backend.agreesWith(sealing, peer.public, throughCertificate) }
        } finally {
            throughCertificate.fill(0)
        } ?: refuse(who, "its sealing key is not in the Keystore")
        if (!agrees) refuse(who, "its sealing key's private half does not belong to its certificate")
        return Halves(key, PersonaSealingKey(sealingName.compressedPoint()))
    }

    /**
     * One handle's key as this store hands it out. It holds the signing key it was read with; the head
     * is always read from the file, so every object for one handle, in any store over the directory,
     * agrees.
     */
    private inner class KeystorePersonaKey(
        override val handle: PersonaKeyHandle,
        private val key: DeviceKey,
        override val sealingKey: PersonaSealingKey,
    ) : PersonaDeviceKey {
        override val id: DidKey get() = key.id

        @IdentityInternalApi
        override suspend fun sign(message: ByteArray): ByteArray = key.sign(message)

        override suspend fun lastSigned(): ByteArray? = readHead(handle)?.head?.wire()

        override suspend fun signNext(
            compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
            wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
        ): SignedNext = exclusively(handle) {
            val stored = readHead(handle) ?: throw IllegalStateException("kuilt-identity: persona key $handle has been forgotten")
            val held = keystore("read persona key $handle's signing certificate") {
                backend.getCertificatePublicKey(signingAlias(storeAlias, handle))
            }?.let(::nameOf)
            check(held == key.id) { "kuilt-identity: persona key $handle is no longer the key under its alias in the Android Keystore" }
            val head = stored.head
            val seq = (head?.seq ?: 0L) + 1
            check(seq > 0) { "kuilt-identity: persona key $handle has signed its last seq" }
            val layout = compose(seq, head?.hash).copyOf()
            val signature = key.asStatementSigner().sign(layout)
            val next = Head(seq, StatementHash.of(layout), wire(layout.copyOf(), signature))
            // Blocking, with no suspension point, so a cancellation cannot land inside the write.
            commitOrThrow(handle, HeadRecord(next))
            // The head is kept from here on, so a failure after the rename must not throw.
            settle()
            SignedNext(layout, signature)
        }

        override fun toString(): String = "AndroidKeystoreDeviceKeyStore.PersonaKey(${handle.value}, ${key.id.value})"
    }

    /**
     * The head record under [handle], or `null` when there is no head file.
     *
     * @throws IllegalStateException when the file is not a head record, or is there and cannot be read
     *   (its owner or mode, a bad block), with the [IOException] as its cause: `IOException` is not
     *   what [personaKey] promises, and a persona store that catches the promised type to hide one
     *   persona would let it stop every persona opening instead.
     * @throws PersonaKeyStoreUnavailableException when the directory is what cannot be read
     *   ([KeyDirectory.readIfThere]).
     */
    private fun readHead(handle: PersonaKeyHandle): HeadRecord? {
        val bytes = keyDirectory.readIfThere(headFile(directory, handle).toPath(), "persona key $handle") ?: return null
        return HeadRecord.decode(bytes) ?: refuse("persona key $handle", "its head file is not a persona key head record")
    }

    /**
     * Runs [block] holding [handle]'s lock: a mutex shared by every store over this directory in this
     * process, then a [FileChannel.lock] on [lockFile] across processes. The mutex comes first because
     * a JVM holds file locks for the whole process: a second channel locking the same file in one
     * process throws rather than waits.
     *
     * Releasing the lock and closing its channel never throw: by then [block] has done its work or
     * thrown its own failure, and either is what the caller must see. A failure there is logged.
     *
     * @throws PersonaKeyStoreUnavailableException when the lock file cannot be opened or locked, with
     *   [block] not run.
     */
    private suspend fun <T> exclusively(handle: PersonaKeyHandle, block: suspend () -> T): T =
        locked("persona key $handle", lockFile(directory, handle), block)

    /** [exclusively], for the lock file [lock] of [what]. */
    private suspend fun <T> locked(what: String, lock: File, block: suspend () -> T): T {
        val path = lock.toPath()
        return mutexOf(lock).withLock {
            val channel = takingLock(what) { FileChannel.open(path, setOf(CREATE, WRITE), OWNER_ONLY) }
            try {
                val lock = takingLock(what) { channel.lock() }
                try {
                    block()
                } finally {
                    quietly("release the lock on $path") { lock.release() }
                }
            } finally {
                quietly("close $path") { channel.close() }
            }
        }
    }

    /**
     * Runs [block] holding [handle]'s lock if no store in this process and no other process holds it, and
     * says whether it did. Never waits.
     *
     * @throws PersonaKeyStoreUnavailableException when the lock file cannot be opened or locked.
     */
    private suspend fun ifFree(handle: PersonaKeyHandle, block: suspend () -> Unit): Boolean =
        lockedIfFree("persona key $handle", lockFile(directory, handle), block)

    /** [ifFree], for the lock file [lock] of [what]. */
    private suspend fun lockedIfFree(what: String, lock: File, block: suspend () -> Unit): Boolean {
        val path = lock.toPath()
        val mutex = mutexOf(lock)
        if (!mutex.tryLock()) return false
        try {
            val channel = takingLock(what) { FileChannel.open(path, setOf(CREATE, WRITE), OWNER_ONLY) }
            try {
                val lock = takingLock(what) { channel.tryLock() } ?: return false
                try {
                    block()
                } finally {
                    quietly("release the lock on $path") { lock.release() }
                }
            } finally {
                quietly("close $path") { channel.close() }
            }
        } finally {
            mutex.unlock()
        }
        return true
    }

    private fun mutexOf(lock: File): Mutex = LOCK_MUTEXES.computeIfAbsent("$realDirectory/${lock.name}") { Mutex() }

    /**
     * Writes [marker], the marker of a key about to be made, [what], under its lock.
     *
     * @throws PersonaKeyStoreUnavailableException when it cannot be written: storage that takes no new file
     *   makes no key at all.
     */
    private suspend fun mark(what: String, marker: File) = writeMarker(marker) { e ->
        PersonaKeyStoreUnavailableException("kuilt-identity: the marker of $what cannot be written (${e::class.simpleName}); nothing was made", e)
    }

    /**
     * Writes the marker of [handle], about to be forgotten, under its lock.
     *
     * @throws IllegalStateException when it cannot be written, as for any other step of a forget that fails:
     *   the other keys still read, and [PersonaStore.open], which finishes unfinished forgets, must open them.
     * @throws PersonaKeyStoreUnavailableException when the directory cannot be searched or is not there.
     */
    private suspend fun markForForget(handle: PersonaKeyHandle) = writeMarker(markerFile(directory, handle)) { e ->
        keyDirectory.requireSearchable(e)
        IllegalStateException("kuilt-identity: the marker of persona key $handle cannot be written (${e::class.simpleName}); nothing was deleted", e)
    }

    /**
     * Writes [marker] and forces it and the directory, before a step that could leave Keystore keys with no
     * head file; throws what [failure] makes of the [IOException] when it cannot. A directory force that fails
     * is logged, as [settle]'s are: a power cut could then lose the marker, which keeps a key rather than
     * costing one.
     */
    private suspend fun writeMarker(marker: File, failure: (IOException) -> RuntimeException) {
        try {
            beforeMarker()
            FileChannel.open(marker.toPath(), setOf(CREATE, WRITE), OWNER_ONLY).use { it.force(true) }
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw failure(e)
        }
        settle()
    }

    /** Deletes [handle]'s marker, under its lock. One that stays is logged, and the next sweep acts on it. */
    private fun unmark(handle: PersonaKeyHandle) = unmark("persona key $handle", markerFile(directory, handle))

    /** [unmark], for the marker [marker] of [what]. */
    private fun unmark(what: String, marker: File) = quietly("delete the marker of $what") { Files.deleteIfExists(marker.toPath()) }

    /** Runs [action], logging a failure as a warning instead of throwing it. */
    private inline fun quietly(what: String, action: () -> Unit) {
        try {
            action()
        } catch (e: IOException) {
            logger.warn { "kuilt-identity: could not $what (${e::class.simpleName}); the persona key call it follows stands" }
        }
    }

    /** [commit], with a failure before the rename reported as the interface's word for it. */
    private fun commitOrThrow(handle: PersonaKeyHandle, record: HeadRecord) {
        try {
            commit(handle, record)
        } catch (e: IOException) {
            // `commit` throws only up to and including the rename, so the file still holds the old head
            // and nothing was kept.
            throw IllegalStateException("kuilt-identity: persona key $handle could not keep its head; nothing was kept", e)
        }
    }

    /**
     * Clears [handle]'s crash leftovers, writes [record] to a fresh temporary file, forces it, and
     * renames it over the head file: the commit. Under [handle]'s lock, so no other writer's temporary
     * file for it is live in this process.
     *
     * @throws IOException only when the rename has not happened, so the old file is what is kept.
     * @throws IllegalStateException when a crash leftover cannot be deleted, before anything is written.
     */
    private fun commit(handle: PersonaKeyHandle, record: HeadRecord) {
        deleteLeftovers(handle)
        val target = headFile(directory, handle).toPath()
        val temp = Files.createTempFile(directory.toPath(), "${target.fileName}.", TEMP_SUFFIX)
        var renamed = false
        try {
            FileChannel.open(temp, WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(record.encode())
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            beforeRename()
            Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            renamed = true
        } finally {
            if (!renamed) Files.deleteIfExists(temp)
        }
    }

    /**
     * Forces the directory after a rename or a delete, so the change survives a power cut. Never throws:
     * the change has already happened, and a file system that cannot force a directory still holds it.
     */
    private fun settle() {
        try {
            beforeDirectoryForce()
            FileChannel.open(directory.toPath(), READ).use { it.force(true) }
        } catch (e: Exception) {
            logger.warn { "kuilt-identity: could not force $directory after a persona key change (${e::class.simpleName}); the change stands" }
        }
    }

    private fun deleteLeftovers(handle: PersonaKeyHandle) {
        keyDirectory.names("${headFile(directory, handle).name}.*$TEMP_SUFFIX")
            .forEach { keyDirectory.deleteIfThere(File(directory, it).toPath(), "a temporary file of persona key $handle") }
    }

    /**
     * Deletes both of [handle]'s keys after a make that failed, and then its marker. A failure here is
     * logged, not thrown, and leaves the marker, so the next store's first listing deletes them.
     */
    private fun discard(handle: PersonaKeyHandle) {
        try {
            deleteKeys(handle)
        } catch (e: Exception) {
            logger.warn {
                "kuilt-identity: could not delete the keys of persona key $handle, which failed as it was made " +
                    "(${e::class.simpleName}); the next launch tries again"
            }
            return
        }
        unmark(handle)
    }

    /** A key's chain head: its last seq, that statement's layout hash, and its wire form. */
    internal class Head(val seq: Long, val hash: StatementHash, wire: ByteArray) {
        private val wireBytes: ByteArray = wire.copyOf()

        fun wire(): ByteArray = wireBytes.copyOf()
    }

    /**
     * One head file's contents: `version (1) ‖ has head (0 or 1) ‖ [seq (8, big-endian) ‖ layout hash
     * (32) ‖ wire length (4, big-endian) ‖ wire]`, then the SHA-256 of everything before it.
     */
    internal class HeadRecord(val head: Head?) {
        fun encode(): ByteArray {
            val body = ByteBuffer.allocate(bodySize(head?.wire()?.size)).apply {
                put(VERSION)
                if (head == null) {
                    put(0.toByte())
                } else {
                    val wire = head.wire()
                    put(1.toByte())
                    putLong(head.seq)
                    put(head.hash.bytesUnsafe())
                    putInt(wire.size)
                    put(wire)
                }
            }.array()
            return body + Sha256.digest(body)
        }

        companion object {
            private const val VERSION: Byte = 1
            private const val DIGEST_SIZE = 32
            private const val HASH_SIZE = 32
            private const val HEADER = 2
            private const val HEAD_FIXED = Long.SIZE_BYTES + HASH_SIZE + Int.SIZE_BYTES

            private fun bodySize(wireSize: Int?): Int = HEADER + if (wireSize == null) 0 else HEAD_FIXED + wireSize

            /** The record in [bytes], or `null` when they are not exactly one head record. */
            fun decode(bytes: ByteArray): HeadRecord? {
                if (bytes.size < HEADER + DIGEST_SIZE) return null
                val body = bytes.copyOfRange(0, bytes.size - DIGEST_SIZE)
                if (!MessageDigest.isEqual(Sha256.digest(body), bytes.copyOfRange(body.size, bytes.size))) return null
                val buffer = ByteBuffer.wrap(body)
                if (buffer.get() != VERSION) return null
                return when (buffer.get().toInt()) {
                    0 -> if (body.size == HEADER) HeadRecord(head = null) else null
                    1 -> {
                        if (body.size < HEADER + HEAD_FIXED) return null
                        val seq = buffer.long
                        val hash = ByteArray(HASH_SIZE).also(buffer::get)
                        val wireSize = buffer.int
                        if (seq <= 0 || wireSize < 0 || body.size != bodySize(wireSize)) return null
                        HeadRecord(Head(seq, StatementHash(hash), ByteArray(wireSize).also(buffer::get)))
                    }
                    else -> null
                }
            }
        }
    }

    internal companion object {
        /** A head file's name is this, the handle, and [SUFFIX]. */
        const val PREFIX: String = "persona-"

        /** The end of a head file's name. */
        const val SUFFIX: String = ".head"

        /** What a message calls the throwaway key [probe] makes. */
        private const val PROBE = "the throwaway key"

        /** The file a probe locks, in the store's directory; it stays, empty. */
        const val PROBE_LOCK: String = "keystore-probe.lock"

        /** There while the throwaway key may be in the Keystore. */
        const val PROBE_MARKER: String = "keystore-probe.unfinished"

        private const val TEMP_SUFFIX = ".tmp"

        private val HANDLE_FILE = Regex("${Regex.escape(PREFIX)}([0-9a-f]{32})${Regex.escape(SUFFIX)}")

        /** A head file or a temporary file left for one, never a lock file. */
        private val ANY_HEAD_FILE = Regex("${Regex.escape(PREFIX)}([0-9a-f]{32})${Regex.escape(SUFFIX)}(?:\\..*${Regex.escape(TEMP_SUFFIX)})?")

        /** The end of a marker's name, after [PREFIX] and the handle. */
        const val MARKER_SUFFIX: String = ".unfinished"

        private val MARKER_FILE = Regex("${Regex.escape(PREFIX)}([0-9a-f]{32})${Regex.escape(MARKER_SUFFIX)}")

        /** [handle]'s marker in [directory]: empty, owner-only, there while a make or a forget is unfinished. */
        fun markerFile(directory: File, handle: PersonaKeyHandle): File = File(directory, "$PREFIX${handle.value}$MARKER_SUFFIX")

        /** The Keystore alias of [handle]'s signing key, under the store whose device key is [storeAlias]. */
        fun signingAlias(storeAlias: String, handle: PersonaKeyHandle): String = "$storeAlias-persona-${handle.value}-signing"

        /** The Keystore alias of [handle]'s sealing key, under the store whose device key is [storeAlias]. */
        fun sealingAlias(storeAlias: String, handle: PersonaKeyHandle): String = "$storeAlias-persona-${handle.value}-sealing"

        /** [handle]'s head file in [directory]. */
        fun headFile(directory: File, handle: PersonaKeyHandle): File = File(directory, "$PREFIX${handle.value}$SUFFIX")

        /** The end of a persona key's lock file's name, after [PREFIX] and the handle. */
        const val LOCK_SUFFIX: String = ".lock"

        /** [handle]'s lock file in [directory]: empty, owner-only, kept after the key is forgotten. */
        fun lockFile(directory: File, handle: PersonaKeyHandle): File = File(directory, "$PREFIX${handle.value}$LOCK_SUFFIX")

        /** A new lock file's or marker's mode: `0600`. */
        private val OWNER_ONLY = PosixFilePermissions.asFileAttribute(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))

        /**
         * One mutex per lock file for the life of the process: one entry per persona key this process has
         * touched, a handful, and one for the throwaway key.
         */
        private val LOCK_MUTEXES = ConcurrentHashMap<String, Mutex>()
    }
}

/** Runs the Keystore or provider [call], reporting any failure as [IllegalStateException]: the store cannot read. */
private suspend inline fun <T> keystore(what: String, call: () -> T): T = try {
    call()
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    throw IllegalStateException("kuilt-identity: could not $what (${e::class.simpleName})", e)
}

/**
 * [failure] stopped a key being read. An [IllegalStateException], as [PersonaKeyStore.personaKey] promises
 * for one key; [AndroidKeystorePersonaKeys.personaKey] throws it only where the key is to blame.
 */
private class KeyReadFault(val failure: KeystoreFailure, message: String) : IllegalStateException("kuilt-identity: $message", failure.cause)

/** Runs [call], one step of reading a key, reporting any failure but a cancellation as a [KeyReadFault]. */
private suspend inline fun <T> reading(what: String, call: () -> T): T = try {
    call()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw KeyReadFault(KeystoreFailure.Thrown("trying to $what", e), "could not $what (${e::class.simpleName})")
}

private fun refuse(who: String, reason: String): Nothing = throw IllegalStateException(
    "kuilt-identity: $who cannot be used: $reason. It is left as it is, and nothing replaces it: " +
        "a new key would not be this persona's.",
)

/**
 * Whether a key agreement can keep a Keystore operation slot for good on Android version [sdkInt]: Android 12
 * and 12L, API 31 and 32 (#4494).
 *
 * There, over a Keymaster 4 HAL, the platform takes one of the Keystore's 15 slots for each agreement and never
 * gives it back, finished or not. With none left, every Keystore call that needs the hardware waits for ever,
 * in every app, until keystore2 restarts. Measured on the Android 12 emulator; Android 13 takes no slot for an
 * agreement. No public API tells which HAL a phone has, so the whole of both versions is answered.
 *
 * So a persona key's sealing half is not self-tested on those versions, which has two consequences:
 *
 * - **A broken sealing key is not noticed until it is used.** One the Keystore will not use, or whose private
 *   half does not belong to its certificate, is made or opened as if it were sound.
 * - **Each later agreement still costs a slot.** Whatever comes to use a sealing key on those versions must
 *   count its agreements, and this function does nothing for it.
 */
internal fun agreementMayKeepASlot(sdkInt: Int): Boolean = sdkInt in Build.VERSION_CODES.S..Build.VERSION_CODES.S_V2

/** A software P-256 key pair for the sealing self-test, from the platform's default provider. */
private fun newProbe() = KeyPairGenerator.getInstance(EC_ALGORITHM).run {
    initialize(ECGenParameterSpec(P256_CURVE))
    generateKeyPair()
}

private fun agreeInSoftware(privateKey: java.security.PrivateKey, peer: PublicKey): ByteArray =
    KeyAgreement.getInstance(AGREEMENT_ALGORITHM).run {
        init(privateKey)
        doPhase(peer, true)
        generateSecret()
    }

private const val EC_ALGORITHM = "EC"
private const val P256_CURVE = "secp256r1"
