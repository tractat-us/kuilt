package us.tractat.kuilt.identity

import android.content.Context
import android.os.Build
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.store.FileChannelDurableStore
import us.tractat.kuilt.store.StoreKey
import java.io.File
import java.io.RandomAccessFile
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPoint
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.AndroidKeystoreDeviceKeyStore")

/**
 * This device's key store on Android: the key in the Android Keystore, which signs with it and never
 * hands its private half to the app, and the grants in a file under [Context.getNoBackupFilesDir], the
 * one app directory Android's backup never copies to another phone.
 *
 * The key is an EC P-256 Keystore key under the alias `kuilt-identity-<appId>`, made for signing
 * alone (`PURPOSE_SIGN`, SHA-256). Reopening the app is the same device; uninstalling it, or clearing
 * its data, deletes the key and makes the next launch a new device. Neither the key nor the grants
 * travel with a backup or a phone-to-phone transfer, so a restored phone is a new device too — which
 * is what keeps one key on one device.
 *
 * A Keystore key cannot be read as bytes, only asked to sign. The Keystore holds the private half and
 * a certificate carrying the public half, and the store names the key from that certificate. On every
 * launch it signs a fixed message with the key and checks the signature under that name, so a key that
 * does not sign for its name is never handed out.
 *
 * Opening it needs no permission and asks the person nothing. Safe to call from many coroutines at
 * once, on a multi-threaded dispatcher; Keystore calls run on the caller's dispatcher, as a file
 * store's I/O does.
 *
 * ## Damage is replaced; a Keystore failure that will pass is not
 *
 * The hard part is telling the two apart, because the Keystore's own API blurs them ([KeystoreBackend]
 * lists where). [judge] holds the rule, Decided 29:
 *
 * - **Replaced at once, with one warning:** a certificate whose public half is not P-256; a key whose
 *   signature does not verify under its certificate's name; a key the Keystore reports permanently
 *   invalidated; and, on Android 13 and later, a failure whose `KeyStoreException` blames the key
 *   (not found, permanently invalidated, corrupted) or an `UnrecoverableKeyException` with no Keystore
 *   cause.
 * - **Thrown, key kept:** on Android 13 and later, a failure the Keystore calls transient or a wait for
 *   the user, however long it lasts. And on every version, the software provider failing while it
 *   verifies the self-test, which is not the Keystore at all.
 * - **Thrown, key kept for an hour:** a failure of unknown cause — every other failure, a system error
 *   included, which below Android 13 is all of them. The store keeps one timestamp beside the grants,
 *   the start of the current run of failures; any successful read clears it. Which process failed, and how
 *   often, does not matter. A failure of unknown cause once that run is an hour old replaces the key **only
 *   when the Keystore works** (#4478): the store makes, uses and deletes a throwaway key, the same one that
 *   settles whose fault a persona key's failed read is. If that works, the store reads the device key once
 *   more, since the outage may just have ended: a key that reads is returned, and one that fails again is
 *   damaged and is replaced, unless the Keystore calls that failure temporary. If any step
 *   fails, the Keystore is unwell: the key is kept, the call throws as it does within the hour,
 *   and the next call tries again. A Keystore that never recovers therefore fails every launch until the
 *   app's data is cleared; a new key would not work in it either.
 *
 * Unlike the desktop file store, a replaced key cannot be kept aside: the Keystore will not copy a key.
 *
 * ## No key is a first launch
 *
 * `getKey` answers "no key" only when the Keystore holds none: from Android 12, kuilt's `minSdk`,
 * keystore2 answers `null` for `KEY_NOT_FOUND` and throws for every other failure ([KeystoreBackend]).
 * So "no key" is a first launch, or a key deleted by someone else, and a key is made at once.
 *
 * ## Several stores over one key
 *
 * Every call takes a lock keyed by the alias in this process, and a file lock in the grants directory
 * across processes, and reads the Keystore afresh inside them. So two `platform` calls, or two
 * processes of one app, are one device: the first to make a key makes the only key, and neither loses
 * the grants the other kept. A store remembers the key it read, so a key replaced by another store
 * afterwards is seen at the next launch.
 *
 * ## Persona keys
 *
 * Each persona key is two Keystore keys and one file. The signing key
 * is an EC P-256 key for signing alone, under `<alias>-persona-<handle>-signing`; the sealing key is an
 * EC P-256 key for key agreement alone (`PURPOSE_AGREE_KEY`, from Android 12, kuilt's `minSdk`), under
 * `<alias>-persona-<handle>-sealing`. Both are made when the key is, and never rewritten; neither ever
 * leaves the Keystore. Beside the grants, `persona-<handle>.head` holds the key's chain head, and its
 * presence is what makes the handle a key of this store. [PersonaDeviceKey.signNext] writes it whole to
 * a temporary file that is forced and renamed over the old one, so the head moves in one write. The
 * rename is the commit: a failure before it throws and keeps the old head, and a failure after it
 * (forcing the directory) is logged and the statement is returned, since its head is already kept.
 *
 * The head is not in the keys' write. It does not need to be, because the keys are never rewritten and
 * neither the Keystore nor the no-backup directory is copied by Auto Backup or a device-to-device
 * transfer, so Android's own restore never brings back an old head beside a surviving key. A backup
 * tool running as root that restores the app's files alone does: the head rewinds, the keys survive,
 * and the next `signNext` reuses a seq, which the persona sees as a fork and raises an alert.
 *
 * **A lost head file does not cost the key (#4461).** When the directory, or files in it, go missing, the
 * personas are not listed, and their Keystore keys are kept for the files to come back to. A crash while a
 * key is made or forgotten also leaves keys no head file names, and those must go. What tells them apart
 * is `persona-<handle>.unfinished`, an empty file written before a key is made or its head file deleted,
 * and removed when that work is done. The first [personaKeyHandles] of each store deletes a handle's
 * Keystore keys only when that file is there and the head file is not, and removes one it finds beside a
 * head file. So a key a crash left before kuilt wrote these files, or one whose files never come back,
 * stays in the Keystore until its handle or the whole device is forgotten: [forget] deletes every persona
 * key alias not kept, whatever the files say. Such a key names no persona and is never used.
 *
 * **A forget of the whole device does not trust a short list (#4479).** The Keystore answers a listing it
 * fails with an empty list and no error. So [forget] makes a throwaway key first, and throws
 * [IllegalStateException] when the list does not name it, with the device key still there: forget again to
 * finish.
 *
 * [personaKey] reads a key back with a self-test of both halves: the signing key signs for the name
 * its certificate gives, as the device key does, and the sealing key agrees the same secret with a
 * fresh key in the Keystore as its certificate's public half does in software. **On Android 12 and 12L
 * the sealing key is not tested (#4494)**: a broken one is not noticed until it is used, and each key
 * agreement made there later still costs one of the Keystore's few operation slots, which
 * [agreementMayKeepASlot] explains. A key that fails
 * either, a key missing from the Keystore, or a head file that is not one is refused with
 * [IllegalStateException] and left where it is. Unlike the device key it is never replaced, because a
 * new key would not be the persona's; there is no waiting out an hour either.
 *
 * **A Keystore that is unwell blames no key (#4462).** When the Keystore fails while a key is read, [blame]
 * says whose fault it is. The key's: [IllegalStateException], and its persona is hidden. The Keystore's own,
 * and passing: [PersonaKeyStoreUnavailableException]. Where it does not say, the store makes, uses and
 * deletes a throwaway persona key. If that works, the key that failed is at fault. If any step fails, the
 * Keystore is, and a new persona's key would have failed too. One [PersonaStore.open] asks at most once,
 * and a launch on which every key reads asks nothing. The throwaway key is not a persona's to any listing,
 * sweep or forget, and one a crash left is deleted by the next launch's first [personaKeyHandles].
 *
 * A failure of the store rather than of one key throws [PersonaKeyStoreUnavailableException], with the
 * `IOException` as its cause: a handle's lock file that cannot be opened or locked (storage remounted
 * read-only, a wrong owner), a new key's unfinished file that cannot be written, or a directory that cannot
 * be listed or searched. [personaKey] takes the lock, so it throws it too, and throws it for an unwell
 * Keystore. [PersonaDeviceKey.signNext] and [newPersonaKey] still throw [IllegalStateException] for that. So
 * does a forget whose unfinished file cannot be written (#4486): one key that cannot be forgotten must not
 * stop every persona opening.
 *
 * Every persona key call holds its handle's lock, as the device key's calls hold theirs: a mutex per
 * handle shared by every store in this process, then a file lock on `persona-<handle>.lock` across
 * processes. Two stores, or two processes of one app, signing for one key take turns, and each signs
 * the seq after the other's. [personaKey] holds the lock too, so it waits behind another process's
 * `signNext`, and a `compose` that calls [personaKey] or `signNext` on its own handle waits forever.
 *
 * @param alias the Keystore alias the key is kept under.
 * @param directory where the grants, the failing-since time and the lock file live.
 * @param backend the Keystore itself; a seam only so the store can be tested off a device.
 * @param sdkInt the Android version, which decides how much a Keystore failure can say ([judge]).
 * @param now the time in epoch milliseconds, read when a failure of unknown cause starts or continues,
 *   and when a grant is kept, to judge which held grants have run out ([DeviceKeyStore.keepGrant]).
 * @param selfTestVerifier the self-test's verify, which runs in the software provider, not the
 *   Keystore: the provider's own, or a test's that fails where the provider will not.
 * @param beforePersonaHeadRename called before each persona head file is renamed into place: the
 *   persona key suite's failed write.
 * @param beforePersonaDirectoryForce called after a persona head file is renamed into place, before
 *   the directory is forced: a test's failing force.
 * @param beforePersonaMarker called before a persona key's unfinished file is written: a test's storage
 *   that turns read-only there.
 * @param afterPersonaHeadRead called by [personaKey] between reading the head file and reading the
 *   Keystore, under the handle's lock: a test's place to park a read.
 * @param beforeKeyIsMade called each time this store is about to make a key, and at no other time:
 *   the conformance suite's gate.
 */
internal class AndroidKeystoreDeviceKeyStore(
    private val alias: String,
    directory: File,
    private val backend: KeystoreBackend,
    private val sdkInt: Int,
    private val now: () -> Long,
    private val selfTestVerifier: SelfTestVerifier = SelfTestVerifier.Provider,
    beforePersonaHeadRename: () -> Unit = {},
    beforePersonaDirectoryForce: () -> Unit = {},
    beforePersonaMarker: () -> Unit = {},
    afterPersonaHeadRead: suspend () -> Unit = {},
    private val beforeKeyIsMade: suspend () -> Unit,
) : DeviceKeyStore, ReadsInAPass {
    private val directory: File = directory.absoluteFile

    // Constructed first: it creates the directory.
    private val store = FileChannelDurableStore(this.directory)
    private val lockFile = File(this.directory, LOCK_FILE)

    private val personaKeys = AndroidKeystorePersonaKeys(
        alias,
        this.directory,
        backend,
        sdkInt,
        selfTestVerifier,
        beforePersonaHeadRename,
        beforePersonaDirectoryForce,
        beforePersonaMarker,
        afterPersonaHeadRead,
    )

    /** Shared by every store over this alias in this process; the file lock orders processes. */
    private val inProcess: Mutex = ALIAS_MUTEXES.computeIfAbsent(alias) { Mutex() }

    @Volatile
    private var key: DeviceKey? = null

    /** Guarded by [inProcess]: one warning per store for an unreadable grants record. */
    private var warnedAboutGrants = false

    override suspend fun deviceKey(): DeviceKey = key ?: exclusively { key ?: readOrMake().also { key = it } }

    override suspend fun grants(): List<Grant> = exclusively { readGrants().grants }

    /**
     * Under both locks: rewrites the grants record to the passes [keep] keeps, or deletes it when none is
     * kept, and deletes the temporary copy a crash in its write can leave; then erases every persona key
     * not kept ([AndroidKeystorePersonaKeys.forgetEveryPersonaKey]: every head file, marker and Keystore
     * alias a persona key was made under), then the failing-since time and the marker an earlier kuilt
     * wrote ([LEGACY_KEY_MADE]), then the Keystore entry; then drops the key this store read.
     * `deleteEntry` on an alias the Keystore does not hold is not a failure there, so a second forget
     * passes.
     *
     * Which passes name the device key is read from the Keystore afresh: a key that fails its read-back,
     * or that the Keystore cannot load, keeps no pass.
     */
    override suspend fun forget(keep: Set<KeptPersona>): Unit = forgettingDevice {
        exclusively {
            val kept = if (keep.isEmpty()) StoredGrants.EMPTY else readGrants().keptThrough(keep, erasedKey())
            if (kept.isEmpty) store.delete(GRANTS) else store.write(GRANTS, kept.encode())
            File(directory, GRANTS_TEMP_FILE).let { temp -> check(!temp.exists() || temp.delete()) { "kuilt-identity: could not delete $temp" } }
            personaKeys.forgetEveryPersonaKey(keep.flatMap { it.handles }.toSet())
            store.delete(FAILING_SINCE)
            store.delete(LEGACY_KEY_MADE)
            backend.delete(alias)
            key = null
        }
    }

    override suspend fun keepGrant(grant: Grant): Unit = keep(grant, fresh = false)

    override suspend fun newPersonaKey(): PersonaDeviceKey = personaKeys.newPersonaKey()

    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? = personaKeys.personaKey(handle)

    override suspend fun personaKey(handle: PersonaKeyHandle, pass: ReadPass?): PersonaDeviceKey? = personaKeys.personaKey(handle, pass)

    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> = personaKeys.personaKeyHandles()

    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle): Unit = personaKeys.forgetPersonaKey(handle)

    @IdentityInternalApi
    override suspend fun keepFreshGrant(grant: Grant): Unit = keep(grant, fresh = true)

    private suspend fun keep(grant: Grant, fresh: Boolean): Unit = exclusively {
        val current = readGrants()
        val next = current.keeping(grant, now(), fresh)
        if (next !== current) store.write(GRANTS, next.encode())
    }

    override suspend fun forgetGrants(persona: PersonaId, keys: Set<DidKey>): Unit = exclusively {
        val current = readGrants()
        val next = current.forgetting(persona, keys)
        if (next !== current) store.write(GRANTS, next.encode())
    }

    private suspend fun <T> exclusively(block: suspend () -> T): T = inProcess.withLock {
        RandomAccessFile(lockFile, "rw").use { file ->
            file.channel.lock().use { block() }
        }
    }

    /**
     * The key the Keystore holds, as a forget keeping personas judges its passes by. Under both locks.
     * A key it cannot load, or whose certificate is gone, is [ErasedDeviceKey.Unreadable]: the forget is
     * erasing it anyway, so Decided 29's patience does not apply.
     */
    private suspend fun erasedKey(): ErasedDeviceKey {
        val signer = try {
            backend.getKey(alias)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            logger.debug { "kuilt-identity: the device key being forgotten under \"$alias\" could not be loaded: $e" }
            return ErasedDeviceKey.Unreadable
        } ?: return ErasedDeviceKey.None
        val publicKey = backend.getCertificatePublicKey(alias) ?: return ErasedDeviceKey.Unreadable
        return when (val read = readBack(publicKey, signer, selfTestVerifier)) {
            is KeystoreRead.Usable -> ErasedDeviceKey.Known(read.key.id)
            is KeystoreRead.Refused, is KeystoreRead.Failed -> ErasedDeviceKey.Unreadable
        }
    }

    private suspend fun readOrMake(): DeviceKey = when (val read = readKey()) {
        null -> make()
        is KeystoreRead.Usable -> read.also { forgetFailingSince() }.key
        is KeystoreRead.Refused -> replace(read.reason, cause = null)
        is KeystoreRead.Failed -> afterFailure(read.failure)
    }

    /** The key read from the Keystore and self-tested, or `null` when it holds none. */
    private suspend fun readKey(): KeystoreRead? {
        var doing = "loading the key"
        val (signer, publicKey) = try {
            val signer = backend.getKey(alias) ?: return null
            doing = "reading its certificate"
            signer to backend.getCertificatePublicKey(alias)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            return KeystoreRead.Failed(KeystoreFailure.Thrown(doing, e))
        }
        return if (publicKey == null) KeystoreRead.Failed(KeystoreFailure.NoCertificate) else readBack(publicKey, signer, selfTestVerifier)
    }

    /** Decided 29: replace, keep, or wait — see [judge]. Returns a key only when it was replaced or read after all; otherwise throws. */
    private suspend fun afterFailure(failure: KeystoreFailure): DeviceKey {
        when (val verdict = judge(failure, sdkInt)) {
            is FailureVerdict.Replace -> return replace("${verdict.why} (${failure.description})", failure.cause)
            FailureVerdict.Keep -> Unit
            FailureVerdict.Unknown -> {
                val failingFor = (now() - failingSince()).milliseconds
                if (failingFor >= UNKNOWN_CAUSE_PATIENCE && keystoreWorks()) return readAgain(failingFor)
            }
        }
        throw kept(failure)
    }

    /**
     * The second read, [failingFor] into a run of failures, once a throwaway key has worked: the outage may have
     * ended after the first read failed, or by it, as when a call on a dead keystore2 connection fails and the
     * next one reconnects. A key that reads is returned. One that fails again is replaced, unless the platform
     * calls that failure temporary ([Blame.KEYSTORE]): then it is kept, and this throws.
     */
    private suspend fun readAgain(failingFor: Duration): DeviceKey = when (val read = readKey()) {
        null -> make()
        is KeystoreRead.Usable -> read.also { forgetFailingSince() }.key
        is KeystoreRead.Refused -> replace(read.reason, cause = null)
        is KeystoreRead.Failed -> when (blame(read.failure, sdkInt)) {
            Blame.KEYSTORE -> throw kept(read.failure)
            Blame.KEY, Blame.UNSAID -> replace(
                "it has failed for $failingFor with no good read, and again after a throwaway key worked; the last: ${read.failure.description}",
                read.failure.cause,
            )
        }
    }

    /** Logs that the key is kept through [failure], and answers what the call throws. */
    private fun kept(failure: KeystoreFailure): IllegalStateException {
        logger.warn(failure.cause) {
            "kuilt-identity: the device key under Android Keystore alias \"$alias\" could not be read " +
                "(${failure.description}); it is kept, and this call fails."
        }
        return keystoreFailed(failure)
    }

    /**
     * Whether a throwaway key can be made, used and deleted ([AndroidKeystorePersonaKeys.probe]). Not when it
     * cannot be noted on disk first: then nothing is known, and a key is never replaced on that. Called under
     * this store's locks; the throwaway key's own are only ever taken after them.
     */
    private suspend fun keystoreWorks(): Boolean = try {
        personaKeys.probe()
    } catch (e: PersonaKeyStoreUnavailableException) {
        logger.warn(e) { "kuilt-identity: could not try a throwaway key, so the device key under \"$alias\" is not blamed" }
        false
    }

    /** Replacing a key is the most destructive thing the store does, so its warning carries the [cause]. */
    private suspend fun replace(reason: String, cause: Throwable?): DeviceKey {
        logger.warn(cause) {
            "kuilt-identity: the device key under Android Keystore alias \"$alias\" cannot be used: $reason. " +
                "It is deleted and replaced with a new key, so this device is a new device to every room it " +
                "returns to."
        }
        try {
            backend.delete(alias)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw IllegalStateException("kuilt-identity: the Android Keystore would not delete the unusable device key under \"$alias\"; it is kept", e)
        }
        forgetFailingSince()
        return make()
    }

    private suspend fun make(): DeviceKey {
        beforeKeyIsMade()
        backend.generate(alias)
        val signer = backend.getKey(alias)
        val publicKey = backend.getCertificatePublicKey(alias)
        val read = if (signer != null && publicKey != null) readBack(publicKey, signer, selfTestVerifier) else null
        if (read is KeystoreRead.Usable) return read.key
        throw IllegalStateException(
            "kuilt-identity: the Android Keystore made a key under \"$alias\" and could not read it back: " +
                when (read) {
                    null -> "the key or its certificate did not come back"
                    is KeystoreRead.Refused -> read.reason
                    is KeystoreRead.Failed -> read.failure.description
                    is KeystoreRead.Usable -> "unreachable"
                },
            (read as? KeystoreRead.Failed)?.failure?.let { (it as? KeystoreFailure.Thrown)?.error },
        )
    }

    /**
     * When the current run of failures began, starting one now if none is running. A start in the future
     * — the clock moved back — is read as now.
     */
    private suspend fun failingSince(): Long {
        val at = now()
        val held = store.read(FAILING_SINCE)?.takeIf { it.size == Long.SIZE_BYTES }?.let { ByteBuffer.wrap(it).long }
        if (held != null && held <= at) return held
        store.write(FAILING_SINCE, ByteBuffer.allocate(Long.SIZE_BYTES).putLong(at).array())
        return at
    }

    private suspend fun forgetFailingSince() {
        if (store.read(FAILING_SINCE) != null) store.delete(FAILING_SINCE)
    }

    private suspend fun readGrants(): StoredGrants.Record {
        val record = store.read(GRANTS) ?: return StoredGrants.EMPTY
        return StoredGrants.decode(record) ?: StoredGrants.EMPTY.also {
            if (!warnedAboutGrants) {
                warnedAboutGrants = true
                logger.warn {
                    "kuilt-identity: the grants kept in $directory cannot be read and are dropped; this device " +
                        "returns to each room as an ordinary admission until it is granted again."
                }
            }
        }
    }

    internal companion object {
        /** The file every call locks, so stores over one key take turns across processes. */
        const val LOCK_FILE: String = "device-key.lock"

        /** The [StoreKey] the grants record is kept under. */
        val GRANTS: StoreKey = StoreKey("grants")

        /**
         * Where [FileChannelDurableStore] writes the grants record before renaming it into place: a crash
         * between the two leaves grants here, so a forget deletes it too.
         */
        const val GRANTS_TEMP_FILE: String = "grants.tmp"

        /** The [StoreKey] of the start of the current run of failures, 8 bytes of epoch milliseconds. */
        val FAILING_SINCE: StoreKey = StoreKey("keystore-failing-since")

        /**
         * The [StoreKey] of the "a key was made here" marker kuilt wrote while it ran on Android 11 and
         * earlier, where `getKey` answers "no key" when the Keystore fails (#3985). Nothing reads it now;
         * [forget] deletes it, so a store an earlier kuilt wrote leaves nothing behind.
         */
        val LEGACY_KEY_MADE: StoreKey = StoreKey("device-key-made")

        /** One mutex per alias for the life of the process; a handful of entries. */
        private val ALIAS_MUTEXES = ConcurrentHashMap<String, Mutex>()
    }
}

/**
 * The key [signer] holds, checked against the name [publicKey] gives — the half the Keystore stored,
 * never one derived from the private key: sign [SELF_TEST], convert DER to raw `r ‖ s`, and verify under
 * the name through [selfTestVerifies], so through the on-curve check every other device applies to it.
 *
 * [KeystoreRead.Refused] is a verdict on what the Keystore holds: a public half that is not P-256, or a
 * signature the provider, having run, says does not verify. A signature that fails to *happen* is
 * [KeystoreRead.Failed], for [judge] to weigh. A DER signature that does not parse is the Keystore
 * misbehaving and throws. A verify that fails to happen throws too: it runs in the software provider,
 * not the Keystore, so it says nothing about the key and is not [judge]'s to weigh. [DidKey.verify]
 * would answer `false` for it, and the key would be deleted at once (#3596).
 */
internal suspend fun readBack(publicKey: PublicKey, signer: KeystoreSigner, verifier: SelfTestVerifier): KeystoreRead {
    val name = nameOf(publicKey)
        ?: return KeystoreRead.Refused("its certificate's public half is not a P-256 point (${publicKey.algorithm})")
    val der = try {
        signer.signDer(SELF_TEST)
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        return KeystoreRead.Failed(KeystoreFailure.Thrown("signing its self-test", e))
    }
    val signature = derSignatureToRaw(der) ?: throw notDer()
    if (!name.selfTestVerifies(SELF_TEST, signature, verifier)) {
        return KeystoreRead.Refused("its private key does not sign for the name its certificate gives, ${name.value}")
    }
    return KeystoreRead.Usable(KeystoreDeviceKey(name, signer))
}

/** What [readBack] found. */
internal sealed interface KeystoreRead {
    class Usable(val key: DeviceKey) : KeystoreRead

    /** Not a usable key, and [reason] says why in words that carry no key material. */
    class Refused(val reason: String) : KeystoreRead {
        override fun toString(): String = "Refused($reason)"
    }

    /** The self-test signature could not be made. */
    class Failed(val failure: KeystoreFailure) : KeystoreRead
}

/**
 * The `did:key` [publicKey] names: its `x`, behind the lead byte its `y`'s parity picks. `null` when
 * it is not an EC key on P-256 (by field size and group order), or is the point at infinity. Whether
 * `x` is on the curve is [selfTestVerifies]' question.
 */
internal fun nameOf(publicKey: PublicKey): DidKey? {
    val ec = publicKey as? ECPublicKey ?: return null
    val params = ec.params ?: return null
    if (params.curve.field.fieldSize != COORDINATE_BITS || params.order != P256_ORDER) return null
    val point = ec.w
    if (point == ECPoint.POINT_INFINITY) return null
    val x = point.affineX.toFixedWidth() ?: return null
    val lead: Byte = if (point.affineY.testBit(0)) 0x03 else 0x02
    return DidKey.ofCompressedPoint(byteArrayOf(lead) + x)
}

private fun BigInteger.toFixedWidth(): ByteArray? {
    if (signum() < 0) return null
    val bytes = toByteArray().let { if (it.size > COORDINATE_BYTES && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
    if (bytes.size > COORDINATE_BYTES) return null
    return ByteArray(COORDINATE_BYTES - bytes.size) + bytes
}

/**
 * A key the Keystore holds: it signs through [signer] and converts the DER signature JCA returns to the
 * raw `r ‖ s` [DeviceKey.sign] promises. Holds no key bytes, since the Keystore never hands them over.
 */
internal class KeystoreDeviceKey(override val id: DidKey, private val signer: KeystoreSigner) : DeviceKey {
    @IdentityInternalApi
    override suspend fun sign(message: ByteArray): ByteArray {
        val der = try {
            signer.signDer(message)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            logger.warn(e) { "kuilt-identity: the Android Keystore failed to sign with the device key ${id.value}" }
            throw signingFailed(e)
        }
        return derSignatureToRaw(der) ?: throw notDer()
    }

    override fun toString(): String = "KeystoreDeviceKey(${id.value})"
}

/**
 * This device's key store on Android: the key in the Android Keystore under the alias
 * `kuilt-identity-<appId>`, and the grants under `context.noBackupFilesDir/kuilt-identity-<appId>`.
 * Opening it again with the same [appId] after a restart is the same device; calling it twice gives
 * two stores that are one device.
 *
 * Nothing is chosen for the app here that could leave the phone: Keystore keys are never backed up,
 * and the grants sit in the one directory Android's backup and device-to-device transfer skip. A
 * restored or replacement phone is therefore a new device, which is the point — a key on two phones
 * would make them one device.
 *
 * A damaged key is replaced with a warning and the app carries on as a new device. A failure the
 * Keystore says will pass — transient, or a wait for the user — makes [DeviceKeyStore.deviceKey] throw
 * and keeps the key. Any other failure, a system error included and every failure below Android 13,
 * throws and keeps it until the Keystore has been failing for an hour with no good read in between. Then
 * the store tries a throwaway key: if that works and the device key fails once more, it is damaged and is
 * replaced; if the throwaway key does not work, the Keystore is what is unwell, and the call goes
 * on throwing and keeping the key.
 *
 * **On Android 12 and 12L a persona's sealing key is not checked** when it is made or opened, because each key
 * agreement there can cost the phone one of its few Keystore operation slots until it restarts. A sealing key
 * that is broken is not noticed until it is used, and each later agreement with it still costs a slot. The
 * device key and each persona's signing key are checked on every version.
 *
 * No Keystore call is made until the first [DeviceKeyStore.deviceKey]; that call, and every grant
 * call, does disk and Keystore work on the caller's dispatcher.
 *
 * @param appId one segment naming the app: letters, digits, `.`, `_` and `-`, and neither `.` nor `..`.
 * @param context any context of the app; only its no-backup directory is read.
 * @throws IllegalArgumentException when [appId] is not one such segment.
 */
public fun DeviceKeyStore.Companion.platform(appId: String, context: Context): DeviceKeyStore =
    platformStore(appId, context.noBackupFilesDir, AndroidKeystoreBackend, Build.VERSION.SDK_INT, System::currentTimeMillis)

/** [platform] over [noBackupDir], [backend], [sdkInt] and [now]: the test's way in, with a fake Keystore. */
internal fun platformStore(appId: String, noBackupDir: File, backend: KeystoreBackend, sdkInt: Int, now: () -> Long): DeviceKeyStore {
    require(APP_ID.matches(appId) && appId != "." && appId != "..") {
        "appId must be one segment of letters, digits, '.', '_' and '-', and not '.' or '..': \"$appId\""
    }
    val name = "kuilt-identity-$appId"
    return AndroidKeystoreDeviceKeyStore(name, File(noBackupDir, name), backend, sdkInt, now, beforeKeyIsMade = {})
}

private val APP_ID = Regex("[A-Za-z0-9._-]+")

/** What the self-test signs: fixed, since it proves only that the key signs for its name. */
private val SELF_TEST = "kuilt-identity device-key self-test".encodeToByteArray()

private const val COORDINATE_BITS = 256
private const val COORDINATE_BYTES = 32
private val P256_ORDER = BigInteger(P256.N.toString(16), 16)

private fun signingFailed(cause: Exception) =
    IllegalStateException("kuilt-identity: the Android Keystore failed to sign (${cause::class.simpleName})", cause)

private fun keystoreFailed(failure: KeystoreFailure) =
    IllegalStateException("kuilt-identity: the Android Keystore could not read the device key: ${failure.description}", failure.cause)

private fun notDer() =
    IllegalStateException("kuilt-identity: the Android Keystore returned a signature that is not a P-256 ECDSA-Sig-Value")
