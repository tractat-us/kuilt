package us.tractat.kuilt.identity

import com.ionspin.kotlin.bignum.integer.BigInteger
import com.ionspin.kotlin.bignum.integer.Sign
import dev.whyoleg.cryptography.algorithms.EC
import dev.whyoleg.cryptography.algorithms.ECDH
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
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
import platform.Security.errSecDuplicateItem
import platform.Security.errSecInteractionNotAllowed
import platform.Security.errSecItemNotFound
import platform.Security.errSecSuccess
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64

/**
 * The persona keys the iOS store keeps: one Keychain item per [PersonaKeyHandle], in the device key's
 * service (`us.tractat.kuilt.identity.<appId>`), with the handle as its account. Each item is added
 * like the device key's, `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` and not synchronizable, so
 * no backup restores it to another phone and iCloud Keychain never carries it.
 *
 * **The item's data is the whole record:** a JSON object with `v` (1), `signing` (the signing key as a
 * JWK carrying `x`, `y` and `d`), `sealing` (the sealing key, the same way), and `head` once the key has
 * signed: the last statement's `seq`, the SHA-256 `hash` of its layout, and its `wire` form, both
 * base64url. It is the record the macOS and JVM file stores write. [PersonaDeviceKey.signNext] keeps a
 * new head with **one** `SecItemUpdate` of that data, which the Keychain commits as one transaction:
 * the item holds the key with the head before or the key with the head after, never a key without the
 * head that goes with it. That update is the commit point. A refusal from it throws and keeps the old
 * head; once it answers success nothing after it can throw, so the statement is returned.
 *
 * [personaKey] reads an item back with a self-test of both halves, as the file stores do: the signing
 * key signs for the name its own `x` and `y` give, and the sealing key agrees the same secret with a
 * fresh key through its `d` as through its `x` and `y`. An item that fails either is refused with
 * [IllegalStateException] and left as it is, still listed, until [forgetPersonaKey] deletes it. Unlike
 * the device key it is never replaced: a new key would not be the persona's.
 *
 * A Keychain that cannot answer (before the first unlock after a restart, or without the entitlement)
 * throws from every member, listing included, and is never read as one holding no keys: a caller that
 * took an empty listing at its word would mint a second persona over keys it could not see. A listing
 * that fails is [PersonaKeyStoreUnavailableException], since it says nothing about any one key. So is a call
 * for one item that answers `errSecInteractionNotAllowed`, the locked Keychain's answer: every item here
 * has the one accessibility class, so a Keychain that refuses one for being locked refuses them all.
 * [PersonaStore.open] reads its keys before it lists them, and a phone unlocked in between would
 * otherwise open with every persona hidden. Any other failure of one item is that item's
 * [IllegalStateException]. There is no lock file to fail.
 *
 * [PersonaDeviceKey.signNext] and [forgetPersonaKey] hold the handle's mutex, one per service and handle
 * for the life of the process, shared by every store over the service. So two stores in one process on
 * one key take turns, and each composes the seq after the other's. The head write is blocking, with no
 * suspension point between the signature and the update, so a cancellation cannot land inside it.
 *
 * **There is no lock across processes.** An app and an extension sharing the Keychain access group can
 * both read one head, both sign the next seq, and both update the item; the later update wins. The two
 * statements share a dot, so the persona sees a fork and raises an alert; it keeps the key and loses
 * nothing, but the losing statement's `prev` is a head the item no longer holds.
 */
internal class KeychainPersonaKeys(
    private val service: String,
    private val keychain: KeychainBackend,
) : PersonaKeyRecords {

    override suspend fun newPersonaKey(): PersonaDeviceKey {
        val signing = SoftwareDeviceKey.generate()
        val sealing = newSealingKey()
        val signingJwk = signing.encodeJwk()
        val record = try {
            PersonaKeyRecord(parseObject(signingJwk), sealing.jwk, head = null)
        } finally {
            signingJwk.fill(0)
        }
        val bytes = record.encode()
        try {
            while (true) {
                val handle = PersonaKeyHandle.random()
                when (val status = keychain.add(service, handle.value, bytes)) {
                    errSecSuccess -> return KeychainPersonaKey(handle, signing, record.signing, sealing.publicKey)
                    // Sixteen random bytes that collide: draw again rather than touch the item that has them.
                    errSecDuplicateItem -> continue
                    else -> throw keychainFailed(handle, "could not be added", status)
                }
            }
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * The key kept under [handle], self-tested: its signing half signs for the name its own `x` and `y`
     * give, and its sealing half agrees a secret with its own public half.
     *
     * @throws IllegalStateException when the item is there and fails either test, is not a persona key
     *   record, or cannot be read for any reason but its absence or a locked Keychain. The item is left
     *   as it is.
     * @throws PersonaKeyStoreUnavailableException when the Keychain is locked.
     */
    override suspend fun personaKey(handle: PersonaKeyHandle): PersonaDeviceKey? {
        val bytes = readItem(handle) ?: return null
        try {
            val record = decodeOrRefuse(handle, bytes)
            val signingJwk = record.signing.toString().encodeToByteArray()
            val signing = try {
                SoftwareDeviceKey.readBack(signingJwk)
            } finally {
                signingJwk.fill(0)
            }
            val key = when (signing) {
                is StoredKey.Usable -> signing.key
                is StoredKey.Refused -> refuse(handle, "its signing key cannot be used: ${signing.reason}")
            }
            val sealing = readSealingKey(record.sealing) ?: refuse(handle, "its sealing key's private half does not belong to its public half")
            return KeychainPersonaKey(handle, key, record.signing, sealing)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Every handle with an item in the service. The device key's item (account `device-key`) is not a
     * handle and is not listed.
     *
     * @throws PersonaKeyStoreUnavailableException when the Keychain cannot list the service now.
     */
    override suspend fun personaKeyHandles(): List<PersonaKeyHandle> {
        val listed = keychain.accounts(service)
        return when (listed.status) {
            errSecSuccess -> listed.accounts.filter { HANDLE.matches(it) }.map(::PersonaKeyHandle)
            errSecItemNotFound -> emptyList()
            else -> throw PersonaKeyStoreUnavailableException(
                "kuilt-identity: the Keychain cannot list the persona keys for service \"$service\" now, so none " +
                    "are answered (OSStatus ${listed.status})",
            )
        }
    }

    /** Deletes, under the handle's mutex, the handle's item. Never reads it, so a damaged item goes too. */
    override suspend fun forgetPersonaKey(handle: PersonaKeyHandle): Unit = exclusivelyFor(handle) {
        when (val status = keychain.delete(service, handle.value)) {
            errSecSuccess, errSecItemNotFound -> Unit
            else -> throw keychainFailed(handle, "could not be deleted", status)
        }
    }

    /**
     * Deletes every handle's item but those under [keep], each under its handle's mutex. A Keychain that
     * cannot list the service throws, as [personaKeyHandles] does, rather than erase none and answer
     * success. An item is written whole by one add, so a crash leaves no partial item to sweep.
     */
    override suspend fun forgetEveryPersonaKey(keep: Set<PersonaKeyHandle>) {
        personaKeyHandles().filter { it !in keep }.forEach { forgetPersonaKey(it) }
    }

    override fun toString(): String = "KeychainPersonaKeys($service)"

    /**
     * One handle's key as this store hands it out. It holds the signing key it was read with; the head
     * is always read from the item, so every object for one handle, in any store over the service,
     * agrees.
     *
     * @property signingJwk the signing half as the item held it, which [signNext] checks the item still
     *   holds before writing a head beside it.
     */
    private inner class KeychainPersonaKey(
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
        ): SignedNext = exclusivelyFor(handle) {
            val stored = readRecord(handle) ?: throw forgotten(handle)
            check(stored.signing["x"] == signingJwk["x"] && stored.signing["y"] == signingJwk["y"]) {
                "kuilt-identity: persona key $handle was replaced in the Keychain by another key while this one was held"
            }
            val head = stored.head
            val seq = (head?.seq ?: 0L) + 1
            check(seq > 0) { "kuilt-identity: persona key $handle has signed its last seq" }
            val layout = compose(seq, head?.hash).copyOf()
            val signature = key.asStatementSigner().sign(layout)
            val next = PersonaKeyRecord.Head(seq, StatementHash.of(layout), wire(layout.copyOf(), signature))
            // Blocking from here to the return: no suspension point a cancellation could land on between
            // the update that keeps the head and the statement this call hands back. A refused update
            // throws and keeps the old head; once it has answered success, nothing after it throws.
            commit(handle, stored.withHead(next))
            SignedNext(layout, signature)
        }

        override fun toString(): String = "KeychainPersonaKeys.Key(${handle.value}, ${key.id.value})"
    }

    /** The item's data under [handle], or `null` when there is none. Throws when the Keychain cannot answer. */
    private fun readItem(handle: PersonaKeyHandle): ByteArray? {
        val found = keychain.copy(service, handle.value)
        return when (found.status) {
            // Success with no data says nothing about the item, so it is not read as a damaged record.
            errSecSuccess -> checkNotNull(found.data) {
                "kuilt-identity: SecItemCopyMatching succeeded with no data for persona key $handle in service \"$service\""
            }
            errSecItemNotFound -> null
            else -> throw keychainFailed(handle, "cannot be read now", found.status)
        }
    }

    /** The record under [handle] without its self-test, or `null` when there is none. */
    private fun readRecord(handle: PersonaKeyHandle): PersonaKeyRecord? {
        val bytes = readItem(handle) ?: return null
        return try {
            decodeOrRefuse(handle, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    /**
     * Replaces [handle]'s item data with [record] in one `SecItemUpdate`. Under [handle]'s mutex. Throws
     * only when the update did not happen.
     */
    private fun commit(handle: PersonaKeyHandle, record: PersonaKeyRecord) {
        val bytes = record.encode()
        val status = try {
            keychain.update(service, handle.value, bytes)
        } finally {
            bytes.fill(0)
        }
        when (status) {
            errSecSuccess -> Unit
            errSecItemNotFound -> throw forgotten(handle)
            else -> throw keychainFailed(handle, "could not keep the new head, so no statement is returned", status)
        }
    }

    /** [handle]'s record in [bytes], or a throw that names the handle and leaves the item alone. */
    private fun decodeOrRefuse(handle: PersonaKeyHandle, bytes: ByteArray): PersonaKeyRecord = try {
        PersonaKeyRecord.decode(bytes)
    } catch (e: IllegalArgumentException) {
        // The class only: a parser's message can quote the item, and the item holds private keys.
        refuse(handle, "it is not a persona key record (${e::class.simpleName})")
    }

    private fun refuse(handle: PersonaKeyHandle, reason: String): Nothing = throw IllegalStateException(
        "kuilt-identity: the persona key $handle in service \"$service\" cannot be used: $reason. It is left as " +
            "it is, and nothing replaces it: a new key would not be this persona's.",
    )

    private fun forgotten(handle: PersonaKeyHandle) = IllegalStateException("kuilt-identity: persona key $handle has been forgotten")

    /** What a call for [handle]'s item that answered [status] throws: the store's failure when the Keychain is locked, else the item's. */
    private fun keychainFailed(handle: PersonaKeyHandle, what: String, status: Int): RuntimeException {
        val message = "kuilt-identity: the Keychain item for persona key $handle in service \"$service\" $what (OSStatus $status)"
        return if (status == errSecInteractionNotAllowed) PersonaKeyStoreUnavailableException(message) else IllegalStateException(message)
    }

    private suspend fun <T> exclusivelyFor(handle: PersonaKeyHandle, block: suspend () -> T): T =
        mutexFor(service, handle).withLock { block() }

    private companion object {
        val HANDLE = Regex("[0-9a-f]{32}")

        private val registryLock = reentrantLock()

        /**
         * One mutex per service and handle for the life of the process, so every store over a service
         * shares it: a handful of entries per app.
         */
        private val mutexes = HashMap<String, Mutex>()

        fun mutexFor(service: String, handle: PersonaKeyHandle): Mutex =
            registryLock.withLock { mutexes.getOrPut("$service\u0000${handle.value}") { Mutex() } }
    }
}

/** One persona key item's data. The private halves are JWK objects, kept as the item held them. */
internal class PersonaKeyRecord(val signing: JsonObject, val sealing: JsonObject, val head: Head?) {
    fun withHead(head: Head): PersonaKeyRecord = PersonaKeyRecord(signing, sealing, head)

    /** The record as the item holds it. */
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
 * with a fresh key through `d` must equal the one agreed through `x` and `y`. The point is read from
 * the item and imported on its own, since CryptoKit's private decoder derives the public half from `d`
 * and so would agree with any `x` and `y`.
 *
 * @throws IllegalStateException when the provider fails while making the fresh key or agreeing a
 *   secret: that says nothing about the item.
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
        // My own cancellation propagates; one the provider minted is the provider failing, not the item.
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
