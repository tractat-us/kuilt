package us.tractat.kuilt.identity

/** @suppress — sample only */
internal suspend fun samplePersonaKeyStore() {
    // Every DeviceKeyStore keeps one persona key per persona, under a random local handle. An app
    // uses a platform store; this one forgets with the process.
    val store: DeviceKeyStore = InMemoryDeviceKeyStore()
    val key = store.newPersonaKey()
    check(key.lastSigned() == null)

    // signNext hands compose the next seq and the hash of the last layout, signs what compose
    // returns, and keeps the wire form as the key's head before returning it.
    val first = key.signNext(
        compose = { seq, prev -> personaLayout(seq, prev) },
        wire = { layout, signature -> layout + signature.value },
    )
    check(first.signature.signer == key.id)
    check(key.lastSigned().contentEquals(first.layout + first.signature.value))

    // The same handle, read back, is the same key with the same head.
    val again = checkNotNull(store.personaKey(key.handle))
    check(again.id == key.id && again.lastSigned().contentEquals(key.lastSigned()))

    // Forgetting the handle erases the key and its head.
    store.forgetPersonaKey(key.handle)
    check(store.personaKey(key.handle) == null && store.personaKeyHandles().isEmpty())

    // Forgetting the device erases every persona key with the device key and its grants.
    store.newPersonaKey()
    store.forget()
    check(store.personaKeyHandles().isEmpty())
}

/**
 * A stand-in persona layout for the sample: the `kuilt/persona` header (a u16 tag length, the tag,
 * version 1), then the seq and `prev` as two length-prefixed fields. Real statements are composed by
 * the persona store.
 */
private fun personaLayout(seq: Long, prev: StatementHash?): ByteArray {
    val tag = "kuilt/persona-sample".encodeToByteArray()
    val seqBytes = ByteArray(Long.SIZE_BYTES) { (seq ushr (8 * (Long.SIZE_BYTES - 1 - it))).toByte() }
    val prevBytes = prev?.bytes ?: ByteArray(0)
    return byteArrayOf(0, tag.size.toByte()) + tag + 1 +
        byteArrayOf(0, seqBytes.size.toByte()) + seqBytes +
        byteArrayOf(0, prevBytes.size.toByte()) + prevBytes
}
