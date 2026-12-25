package us.tractat.kuilt.identity

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.ionspin.kotlin.bignum.integer.Sign
import io.github.oshai.kotlinlogging.KotlinLogging
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.FileAttribute
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64

/**
 * The persona keys a [FileDeviceKeyStore] keeps: one file per [PersonaKeyHandle] in the store's
 * directory, `persona-<handle>.jwk`, holding the signing half, the sealing half and the key's chain
 * head together. [FileDeviceKeyStore] says what a reader of the store needs to know; this class is
 * how it is done.
 *
 * The file is a JSON object: `v` (1), `signing` (the signing key as a JWK carrying `x`, `y` and
 * `d`), `sealing` (the sealing key, the same way), and `head` once the key has signed: the last
 * statement's `seq`, the SHA-256 `hash` of its layout, and its `wire` form, both base64url. Every
 * change is one whole file written to a temporary file, forced, and renamed over the old one, so the
 * file holds the key and the head that go with it, or the file before.
 *
 * **The rename is the commit point.** A failure up to and including it leaves the old file, and the
 * write throws. Once the new file is renamed into place the write has happened, whatever follows: a
 * directory force that fails afterwards (`EINVAL` on some FUSE, SMB and network mounts), or a lock
 * that fails to release, is logged and does not throw, since a throw there would tell the caller
 * nothing was kept while the head on disk had already moved, and the next statement would name a
 * `prev` the caller never received.
 *
 * @param directory the store's directory, which must exist.
 * @param ownerOnly the attributes a new file is created with: owner-only where the file system has
 *   POSIX modes.
 * @param beforeRename called after a new file is written and forced and before it is renamed into
 *   place: the conformance suite's failed write. A throw from it leaves the old file as it was.
 * @param beforeDirectoryForce called after the rename, before the directory is forced: a test's
 *   failing directory force. A throw from it is logged like the force's own.
 */
internal class FilePersonaKeys(
    directory: Path,
    private val ownerOnly: () -> Array<FileAttribute<*>>,
    private val beforeRename: () -> Unit,
    private val beforeDirectoryForce: () -> Unit,
) : PersonaKeyRecords {
    private val directory: Path = directory.toAbsolutePath()

    /** Tells a failure of the directory from a failure of one file in it. */
    private val keyDirectory = KeyDirectory(this.directory)

    /** Keys [HANDLE_MUTEXES], so two stores over one directory by two spellings share a mutex. */
    private val realDirectory: Path = this.directory.toRealPath()

    /**
     * @throws IllegalStateException when the key file cannot be written, with the [IOException] as its cause
     *   and no key kept.
     * @throws PersonaKeyStoreUnavailableException when the lock file cannot be locked or the directory cannot
     *   be listed.
     */
    override suspend fun newPersonaKey(): PersonaDeviceKey {
        val signing = SoftwareDeviceKey.generate()
        val sealing = newSealingKey()
        val signingJwk = signing.encodeJwk()
        val record = try {
            PersonaKeyRecord(parseObject(signingJwk), sealing.jwk, head = null)
        } finally {
            signingJwk.fill(0)
        }
        while (true) {
            val handle = PersonaKeyHandle.random()
            val made = exclusively(handle) {
                if (Files.exists(keyFile(handle), NOFOLLOW_LINKS)) {
                    false
                } else {
                    commitOrThrow(handle, record, "could not be written; no key was kept")
                    settle()
                    true
                }
            }
            if (made) return FilePersonaKey(handle, signing, record.signing, sealing.publicKey)
        }
    }

    /**
     * The key kept under [handle], self-tested: its signing half signs for the name its own `x` and `y`
     * give, and its sealing half agrees a secret with its own public half.
     *
     * @throws IllegalStateException when the file is there and fails either test or is not a persona key
     *   record, or when it cannot be read for any reason but its absence, with the [IOException] as its
     *   cause. The file is left as it is: a persona key cannot be replaced the way a device key can,
     *   since a new key is not the persona's.
     * @throws PersonaKeyStoreUnavailableException when the directory is what cannot be read
     *   ([KeyDirectory.readIfThere]).
     */
    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? {
        val file = keyFile(handle)
        val bytes = readIfThere(handle) ?: return null
        try {
            val record = decodeOrRefuse(file, bytes)
            val signingJwk = record.signing.toString().encodeToByteArray()
            val signing = try {
                SoftwareDeviceKey.readBack(signingJwk)
            } finally {
                signingJwk.fill(0)
            }
            val key = when (signing) {
                is StoredKey.Usable -> signing.key
                is StoredKey.Refused -> refuse(file, "its signing key cannot be used: ${signing.reason}")
            }
            val sealing = readSealingKey(record.sealing) ?: refuse(file, "its sealing key's private half does not belong to its public half")
            return FilePersonaKey(handle, key, record.signing, sealing)
        } finally {
            bytes.fill(0)
        }
    }

    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> =
        keyDirectory.names("$PREFIX*$SUFFIX")
            .mapNotNull { HANDLE_FILE.matchEntire(it)?.groupValues?.get(1) }
            .sorted().map(::PersonaKeyHandle)

    /**
     * Deletes, under the handle's lock, any temporary file a crash left for it and then its key file,
     * and forces the directory. The lock file stays: it holds nothing, and deleting a file another
     * process may be waiting to lock would let two processes hold two locks on one handle.
     *
     * @throws IllegalStateException when a file cannot be deleted, with the [IOException] as its cause.
     * @throws PersonaKeyStoreUnavailableException when the lock file cannot be locked or the directory
     *   cannot be listed or searched.
     */
    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle): Unit = exclusively(handle) {
        deleteLeftovers(handle)
        keyDirectory.deleteIfThere(keyFile(handle), "the record of persona key $handle")
        settle()
    }

    /**
     * Deletes, each under its handle's lock, every persona key file not under [keep] and every
     * temporary file a crash left for one, whether or not its key file is there, and forces the
     * directory once. A listing that fails throws. The lock files stay, as [forgetPersonaKey] leaves them.
     */
    override suspend fun forgetEveryPersonaKey(keep: Set<PersonaKeyHandle>) {
        val handles = keyDirectory.names("$PREFIX*")
            .mapNotNull { ANY_HANDLE_FILE.matchEntire(it)?.groupValues?.get(1) }
            .toSortedSet().map(::PersonaKeyHandle).filter { it !in keep }
        handles.forEach { handle ->
            exclusively(handle) {
                deleteLeftovers(handle)
                keyDirectory.deleteIfThere(keyFile(handle), "the record of persona key $handle")
            }
        }
        settle()
    }

    /**
     * One handle's key as this store hands it out. It holds the signing key it was read with; the head
     * is always read from the file, so every object for one handle, in any store over the directory,
     * agrees.
     *
     * @property signingJwk the signing half as the file held it, which [signNext] checks the file still
     *   holds before writing a head beside it.
     */
    private inner class FilePersonaKey(
        override val handle: PersonaKeyHandle,
        private val key: SoftwareDeviceKey,
        private val signingJwk: JsonObject,
        override val sealingKey: PersonaSealingKey,
    ) : PersonaDeviceKey {
        override val id: DidKey get() = key.id

        @IdentityInternalApi
        override suspend fun sign(message: ByteArray): ByteArray = key.sign(message)

        override suspend fun lastSigned(): ByteArray? = readRecord(handle)?.head?.wire()

        override suspend fun signNext(
            compose: suspend (seq: Long, prev: StatementHash?) -> ByteArray,
            wire: (layout: ByteArray, signature: StatementSignature) -> ByteArray,
        ): SignedNext = exclusively(handle) {
            val stored = readRecord(handle) ?: throw IllegalStateException("kuilt-identity: persona key $handle has been forgotten")
            check(stored.signing["x"] == signingJwk["x"] && stored.signing["y"] == signingJwk["y"]) {
                "kuilt-identity: persona key $handle was replaced on disk by another key while this one was held"
            }
            val head = stored.head
            val seq = (head?.seq ?: 0L) + 1
            check(seq > 0) { "kuilt-identity: persona key $handle has signed its last seq" }
            val layout = compose(seq, head?.hash).copyOf()
            val signature = key.asStatementSigner().sign(layout)
            val next = PersonaKeyRecord.Head(seq, StatementHash.of(layout), wire(layout.copyOf(), signature))
            commitOrThrow(handle, stored.withHead(next), "could not keep its head; nothing was signed")
            // The head is kept from here on, so a failure after the rename must not throw.
            settle()
            SignedNext(layout, signature)
        }

        override fun toString(): String = "FileDeviceKeyStore.PersonaKey(${handle.value}, ${key.id.value})"
    }

    /**
     * The record under [handle] without its self-test, or `null` when there is none.
     *
     * @throws IllegalStateException as [personaKey] does for a file that is not a record or cannot be read.
     */
    private fun readRecord(handle: PersonaKeyHandle): PersonaKeyRecord? {
        val file = keyFile(handle)
        val bytes = readIfThere(handle) ?: return null
        return try {
            decodeOrRefuse(file, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Runs [block] holding [handle]'s lock: a mutex shared by every store over this directory in this
     * process, then a [FileChannel.lock] on `persona-<handle>.lock` across processes. The mutex comes
     * first because a JVM holds file locks for the whole process: a second channel locking the same
     * file in one JVM throws rather than waits.
     *
     * Releasing the lock and closing its channel never throw: by then [block] has done its work or
     * thrown its own failure, and either is what the caller must see. A failure there is logged.
     *
     * @throws PersonaKeyStoreUnavailableException when the lock file cannot be opened or locked, with
     *   [block] not run.
     */
    private suspend fun <T> exclusively(handle: PersonaKeyHandle, block: suspend () -> T): T {
        val lockFile = realDirectory.resolve("$PREFIX${handle.value}$LOCK_SUFFIX")
        return HANDLE_MUTEXES.computeIfAbsent(lockFile) { Mutex() }.withLock {
            val channel = takingLock(handle) { FileChannel.open(lockFile, setOf(CREATE, WRITE), *ownerOnly()) }
            try {
                val lock = takingLock(handle) { channel.lock() }
                try {
                    block()
                } finally {
                    quietly("release the lock on $lockFile") { lock.release() }
                }
            } finally {
                quietly("close $lockFile") { channel.close() }
            }
        }
    }

    /**
     * [commit], with a failure before the rename reported as the interface's word for a store that cannot
     * write. The file then still holds what it did, or is still not there.
     */
    private fun commitOrThrow(handle: PersonaKeyHandle, record: PersonaKeyRecord, failure: String) {
        try {
            commit(handle, record)
        } catch (e: IOException) {
            throw IllegalStateException("kuilt-identity: persona key $handle $failure", e)
        }
    }

    /**
     * Clears [handle]'s crash leftovers, writes [record] to a fresh owner-only temporary file, forces it,
     * and renames it over the key file: the commit. Under [handle]'s lock, so no other writer's
     * temporary file for it is live.
     *
     * @throws IOException only when the rename has not happened, so the old file is what is kept.
     * @throws IllegalStateException when a crash leftover cannot be deleted, before anything is written.
     * @throws PersonaKeyStoreUnavailableException when the directory cannot be listed, before anything is written.
     */
    private fun commit(handle: PersonaKeyHandle, record: PersonaKeyRecord) {
        deleteLeftovers(handle)
        val target = keyFile(handle)
        val temp = Files.createTempFile(directory, "${target.fileName}.", TEMP_SUFFIX, *ownerOnly())
        val bytes = record.encode()
        var renamed = false
        try {
            FileChannel.open(temp, setOf(WRITE)).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            beforeRename()
            Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            renamed = true
        } finally {
            bytes.fill(0)
            if (!renamed) Files.deleteIfExists(temp)
        }
    }

    /**
     * Forces the directory after a rename or a delete, so the change survives a power cut. Never throws:
     * the change has already happened, and a file system that cannot force a directory still holds it.
     */
    private fun settle() {
        quietly("force the directory $directory after a persona key change") {
            beforeDirectoryForce()
            forceDirectory()
        }
    }

    private fun deleteLeftovers(handle: PersonaKeyHandle) {
        keyDirectory.names("${keyFile(handle).fileName}.*$TEMP_SUFFIX")
            .forEach { keyDirectory.deleteIfThere(directory.resolve(it), "a temporary file of persona key $handle") }
    }

    private fun forceDirectory() {
        if (!ON_WINDOWS) FileChannel.open(directory, READ).use { it.force(true) }
    }

    /** Runs [action], logging an [IOException] as a warning instead of throwing it. */
    private inline fun quietly(what: String, action: () -> Unit) {
        try {
            action()
        } catch (e: IOException) {
            logger.warn { "kuilt-identity: could not $what (${e::class.simpleName}); the persona key change it follows stands" }
        }
    }

    private fun readIfThere(handle: PersonaKeyHandle): ByteArray? = keyDirectory.readIfThere(keyFile(handle), "persona key $handle")

    private fun keyFile(handle: PersonaKeyHandle): Path = directory.resolve("$PREFIX${handle.value}$SUFFIX")

    internal companion object {
        /** A persona key file's name is this, the handle, and [SUFFIX]. */
        const val PREFIX: String = "persona-"

        /** The end of a persona key file's name. */
        const val SUFFIX: String = ".jwk"

        /** The end of a persona key's lock file's name, after [PREFIX] and the handle. */
        const val LOCK_SUFFIX: String = ".lock"

        private const val TEMP_SUFFIX = ".tmp"

        private val HANDLE_FILE = Regex("${Regex.escape(PREFIX)}([0-9a-f]{32})${Regex.escape(SUFFIX)}")

        /** A key file or a temporary file left for one, never a lock file: what a forget of every key deletes. */
        private val ANY_HANDLE_FILE = Regex("${Regex.escape(PREFIX)}([0-9a-f]{32})${Regex.escape(SUFFIX)}(?:\\..*${Regex.escape(TEMP_SUFFIX)})?")

        private val ON_WINDOWS = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

        /**
         * One mutex per lock file (under the directory's real path) for the life of the process: one
         * entry per persona key this process has touched, a handful.
         */
        private val HANDLE_MUTEXES = ConcurrentHashMap<Path, Mutex>()
    }
}

private val logger = KotlinLogging.logger("us.tractat.kuilt.identity.FileDeviceKeyStore")

/** One persona key file's contents. The private halves are JWK objects, kept as the file held them. */
internal class PersonaKeyRecord(val signing: JsonObject, val sealing: JsonObject, val head: Head?) {
    fun withHead(head: Head): PersonaKeyRecord = PersonaKeyRecord(signing, sealing, head)

    /** The record as the file holds it. */
    fun encode(): ByteArray = buildJsonObject {
        put("v", VERSION)
        put("signing", signing)
        put("sealing", sealing)
        head?.let { head ->
            put(
                "head",
                buildJsonObject {
                    put("seq", head.seq)
                    put("hash", BASE64.encode(head.hash.bytesUnsafe()))
                    put("wire", BASE64.encode(head.wire()))
                },
            )
        }
    }.toString().encodeToByteArray()

    /** A key's chain head: its last seq, that statement's layout hash, and its wire form. */
    class Head(val seq: Long, val hash: StatementHash, wire: ByteArray) {
        private val wireBytes: ByteArray = wire.copyOf()

        fun wire(): ByteArray = wireBytes.copyOf()
    }

    companion object {
        private const val VERSION = 1

        /**
         * The record in [bytes].
         *
         * @throws IllegalArgumentException when [bytes] are not a version-1 persona key record.
         */
        fun decode(bytes: ByteArray): PersonaKeyRecord {
            val root = parseObject(bytes)
            require(root.field("v").jsonPrimitive.int == VERSION) { "not a version-$VERSION persona key record" }
            val head = root["head"]?.jsonObject?.let { head ->
                Head(
                    seq = head.field("seq").jsonPrimitive.long.also { require(it > 0) { "a head's seq is positive" } },
                    hash = StatementHash(BASE64.decode(head.field("hash").jsonPrimitive.content)),
                    wire = BASE64.decode(head.field("wire").jsonPrimitive.content),
                )
            }
            return PersonaKeyRecord(root.field("signing").jsonObject, root.field("sealing").jsonObject, head)
        }
    }
}

/** A new sealing key: the JWK that keeps both halves, and the public half a statement names. */
private class NewSealingKey(val jwk: JsonObject, val publicKey: PersonaSealingKey)

private suspend fun newSealingKey(): NewSealingKey {
    val pair = providerCall(::sealingFailed) { platformProvider().get(ECDH).keyPairGenerator(EC.Curve.P256).generateKey() }
    val point = providerCall(::sealingFailed) { pair.publicKey.encodeToByteArray(EC.PublicKey.Format.RAW.Compressed) }
    val jwk = providerCall(::sealingFailed) { pair.privateKey.encodeToByteArray(EC.PrivateKey.Format.JWK) }
    return try {
        NewSealingKey(parseObject(jwk), PersonaSealingKey(point))
    } finally {
        jwk.fill(0)
    }
}

/**
 * The public half of the sealing key in [jwk], or `null` when its halves do not belong together:
 * `x` and `y` must be a point on P-256, `d` a P-256 scalar the provider decodes, and a secret agreed
 * with a fresh key through `d` must equal the one agreed through `x` and `y`.
 *
 * @throws IllegalStateException when the provider fails while making the fresh key or agreeing a
 *   secret: that says nothing about the file.
 */
private suspend fun readSealingKey(jwk: JsonObject): PersonaSealingKey? {
    val x: ByteArray
    val y: ByteArray
    try {
        x = coordinate(jwk, "x")
        y = coordinate(jwk, "y")
        val d = BigInteger.fromByteArray(coordinate(jwk, "d"), Sign.POSITIVE)
        if (d <= BigInteger.ZERO || d >= P256.N) return null
    } catch (_: IllegalArgumentException) {
        return null
    }
    val point = byteArrayOf(if (y.last().toInt() and 1 == 1) 0x03 else 0x02) + x
    val uncompressed = decompress(point) ?: return null
    if (!uncompressed.copyOfRange(COMPRESSED_POINT_SIZE, uncompressed.size).contentEquals(y)) return null
    val ecdh = platformProvider().get(ECDH)
    val jwkBytes = jwk.toString().encodeToByteArray()
    val privateKey = try {
        ecdh.privateKeyDecoder(EC.Curve.P256).decodeFromByteArray(EC.PrivateKey.Format.JWK, jwkBytes)
    } catch (e: CancellationException) {
        // My own cancellation propagates; one the provider minted is the provider failing, not the file.
        currentCoroutineContext().ensureActive()
        throw sealingFailed(e::class.simpleName ?: "CancellationException")
    } catch (e: Error) {
        throw e
    } catch (_: Throwable) {
        return null
    } finally {
        jwkBytes.fill(0)
    }
    val publicKey = providerCall(::sealingFailed) {
        ecdh.publicKeyDecoder(EC.Curve.P256).decodeFromByteArray(EC.PublicKey.Format.RAW, uncompressed)
    }
    val probe = providerCall(::sealingFailed) { ecdh.keyPairGenerator(EC.Curve.P256).generateKey() }
    val throughD = providerCall(::sealingFailed) { privateKey.sharedSecretGenerator().generateSharedSecretToByteArray(probe.publicKey) }
    val throughPoint = providerCall(::sealingFailed) { probe.privateKey.sharedSecretGenerator().generateSharedSecretToByteArray(publicKey) }
    return if (throughD.contentEquals(throughPoint)) PersonaSealingKey(point) else null
}

/** [record] read from [file], or a throw that names the file and leaves it alone. */
private fun decodeOrRefuse(file: Path, bytes: ByteArray): PersonaKeyRecord = try {
    PersonaKeyRecord.decode(bytes)
} catch (e: IllegalArgumentException) {
    // The class only: a parser's message can quote the file, and the file holds private keys.
    refuse(file, "it is not a persona key record (${e::class.simpleName})")
}

private fun refuse(file: Path, reason: String): Nothing = throw IllegalStateException(
    "kuilt-identity: the persona key in $file cannot be used: $reason. It is left as it is, and nothing " +
        "replaces it: a new key would not be this persona's.",
)

private fun coordinate(jwk: JsonObject, field: String): ByteArray =
    BASE64.decode(jwk.field(field).jsonPrimitive.content).also {
        require(it.size == COORDINATE_BYTES) { "'$field' is not $COORDINATE_BYTES bytes" }
    }

/** [this]'s [name], or [IllegalArgumentException] when it has none. */
private fun JsonObject.field(name: String) = requireNotNull(this[name]) { "no '$name'" }

/** [bytes] as a JSON object, or [IllegalArgumentException]. */
private fun parseObject(bytes: ByteArray): JsonObject = Json.parseToJsonElement(bytes.decodeToString()).jsonObject

private fun sealingFailed(failureClass: String) =
    IllegalStateException("kuilt-identity: the platform provider failed while handling a P-256 sealing key ($failureClass)")

private const val COORDINATE_BYTES = 32
private val BASE64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)
