package us.tractat.kuilt.identity

import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore

/** @suppress — sample only */
internal suspend fun sampleParseDidKey() {
    // A device's name, as it arrives from somewhere you do not control: a peer, a QR code, a saved file.
    val received = "did:key:zDnaerDaTF5BXEavCrfRZEk316dpbLsfPDZ3WJ5hRTPFU2169"
    val device = DidKey.parse(received) // syntax, and that the key really is a point on P-256
    check(device.value == received)
    check(device.compressedPoint().size == 33)

    // Well-formed but naming no key at all: refused the same way on every platform.
    val noSuchKey = "did:key:zDnaeQRy3dcKsKa1zmKtVKsTy3m2HYoQnFnfKuxD6HfSTQgYg"
    val refused = try {
        DidKey.parse(noSuchKey)
        false
    } catch (_: IllegalArgumentException) {
        true
    }
    check(refused)
}

/** @suppress — sample only */
internal suspend fun sampleDeviceKeySigns() {
    // This device's key. A real app gets it from a key store, so it is the same key tomorrow.
    val key = DeviceKey.generate()

    // The app signs its own bytes under a context naming what they are for; anyone holding only the
    // device's public name can check the signature.
    val move = "move 12: e4".encodeToByteArray()
    val signature = key.signApp("chess/move", move)
    check(key.id.verifyApp("chess/move", move, signature))

    // A signature proves this key, this context and this message, nothing else.
    val someoneElse = DeviceKey.generate()
    check(!someoneElse.id.verifyApp("chess/move", move, signature))
    check(!key.id.verifyApp("chess/resign", move, signature))
    check(!key.id.verifyApp("chess/move", "move 12: d4".encodeToByteArray(), signature))

    // "kuilt" is kuilt's own context, so no app signature can pass for one of its statements.
    val refused = try {
        key.signApp("kuilt/admit-proof", move)
        false
    } catch (_: IllegalArgumentException) {
        true
    }
    check(refused)
}

/** @suppress — sample only */
internal suspend fun sampleIssueGrant() {
    val host = DeviceKey.generate() // the host's own key
    val phone = DeviceKey.generate() // the device being let in
    val now = 1_700_000_000_000L // epoch ms, from your clock: a grant never reads one

    // On admitting the phone, the host signs it a pass back into this room for the next hour.
    val grant = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = now, notAfter = now + 3_600_000)
    val kept: ByteArray = grant.wire // what the phone stores, and presents when it returns

    // When the phone comes back, the host reads the pass and checks it signed exactly these terms.
    val presented = checkNotNull(Grant.decode(kept))
    check(presented.isSignedByIssuer() && presented.issuer == GrantAuthority.Key(host.id))
    check(presented.subject == GrantSubject.Key(phone.id) && presented.scope == GrantScope.Room("table-7"))
    check(now + 60_000 < presented.notAfter) // a minute later, still good

    // Damage it — here the last byte of the signature — and it is no longer the host's pass.
    val edited = kept.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
    check(Grant.decode(edited)?.isSignedByIssuer() == false)
}

/** @suppress — sample only */
internal suspend fun sampleIssuePersonaGrant() {
    // The host hosts as its persona, from one of that persona's devices.
    val hostDevice = DeviceKey.generate()
    val sealing = PersonaSealingKey(DeviceKey.generate().id.compressedPoint())
    val hostPersona = Inception.create(hostDevice.asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
    // The person being let in, named by persona rather than by the device they came in on.
    val guest = Inception.create(DeviceKey.generate().asStatementSigner(), sealing, recoveryKeys = emptyList()).persona
    val now = 1_700_000_000_000L

    // A pass from the host's persona, signed by this device, to every device of the guest's persona.
    val pass = Grant.issue(
        hostDevice,
        GrantAuthority.Persona(hostPersona, signer = hostDevice.id),
        GrantSubject.Persona(guest),
        GrantScope.AnyRoomOfIssuer,
        issuedAt = now,
        notAfter = Grant.NO_EXPIRY, // cut off through a revocation rather than run out
    )
    val presented = checkNotNull(Grant.decode(pass.wire))
    check(presented.issuer == GrantAuthority.Persona(hostPersona, hostDevice.id) && presented.isSignedByIssuer())
    check(presented.subject == GrantSubject.Persona(guest))
}

/** @suppress — sample only */
internal suspend fun sampleDeviceKeyStore() {
    // One store per device. This one forgets with the process; a platform store keeps the key on disk.
    val store: DeviceKeyStore = InMemoryDeviceKeyStore()

    // The key is made on first use, and every call after returns the same one.
    val me = store.deviceKey()
    check(store.deviceKey().id == me.id)

    // A host lets this device back in; the device keeps the newest pass per host and scope.
    val host = DeviceKey.generate()
    val now = 1_700_000_000_000L
    val first = Grant.issue(host, me.id, GrantScope.AnyRoomOfIssuer, issuedAt = now, notAfter = now + 3_600_000)
    val renewed = Grant.issue(host, me.id, GrantScope.AnyRoomOfIssuer, issuedAt = now + 1_800_000, notAfter = now + 5_400_000)
    store.keepGrant(renewed)
    store.keepGrant(first) // older than the one held from this host: ignored
    check(store.grants() == listOf(renewed))
}

/** @suppress — sample only */
internal suspend fun sampleGrantTrust() {
    val host = DeviceKey.generate() // the host's own key: the only issuer it trusts
    val phone = DeviceKey.generate() // a device the host let in once
    val revocations = RevocationList.inMemory()
    val trust = GrantTrust(host.id, revocations)
    val now = 1_700_000_000_000L // epoch ms, from your clock: the check never reads one

    // The phone comes back with the pass the host gave it, having proved it holds `phone`'s key.
    val pass = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = now, notAfter = now + 3_600_000)
    check(trust.verify(pass, phone.id, "table-7", now + 60_000) == GrantVerdict.Valid)

    // The first thing wrong is the answer: another room, another device, too late.
    check(trust.verify(pass, phone.id, "table-8", now + 60_000) == GrantVerdict.WrongScope)
    check(trust.verify(pass, host.id, "table-7", now + 60_000) == GrantVerdict.WrongSubject)
    check(trust.verify(pass, phone.id, "table-7", now + 3_600_000) == GrantVerdict.Expired)

    // Too early: a pass dated more than five minutes past the clock, issued while it ran ahead.
    val postDated = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = now + 600_000, notAfter = now + 3_600_000)
    check(trust.verify(postDated, phone.id, "table-7", now) == GrantVerdict.NotYetValid)

    // The phone is lost: revoke it. A pass issued exactly at the cutoff stays good, so the cutoff is
    // one past the clock, or one issued in this same millisecond would slip through.
    val lostAt = now + 120_000
    val sameMillisecond = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = lostAt, notAfter = lostAt + 3_600_000)
    revocations.revoke(phone.id, notBefore = lostAt + 1)
    check(trust.verify(pass, phone.id, "table-7", lostAt + 60_000) == GrantVerdict.Revoked)
    check(trust.verify(sameMillisecond, phone.id, "table-7", lostAt + 60_000) == GrantVerdict.Revoked)

    // A fresh pass, issued after the cutoff, works again.
    val fresh = Grant.issue(host, phone.id, GrantScope.Room("table-7"), issuedAt = lostAt + 120_000, notAfter = lostAt + 3_720_000)
    check(trust.verify(fresh, phone.id, "table-7", lostAt + 180_000) == GrantVerdict.Valid)
}

/** @suppress — sample only */
internal suspend fun samplePersonaGrantTrust() {
    // The host hosts as its persona from this device; the guest comes back from a device of hers.
    val sealing = PersonaSealingKey(DeviceKey.generate().id.compressedPoint())
    val hostDevice = DeviceKey.generate()
    val host = Inception.create(hostDevice.asStatementSigner(), sealing, recoveryKeys = emptyList())
    val guestDevice = DeviceKey.generate()
    val guest = Inception.create(guestDevice.asStatementSigner(), sealing, recoveryKeys = emptyList())
    val now = 1_700_000_000_000L

    // The host's cache holds its own persona and every guest it admitted, and answers who speaks for each.
    val cache = PersonaCache.inMemory(bound = 500)
    cache.merge(host.persona, listOf(host), presenterAdmitted = true, now = now)
    cache.merge(guest.persona, listOf(guest), presenterAdmitted = true, now = now)
    val trust = GrantTrust(GrantHost.Persona(host.persona), RevocationList.inMemory(), cache)

    // A pass in the host's persona's name, to every device of the guest's persona.
    val pass = Grant.issue(
        hostDevice,
        GrantAuthority.Persona(host.persona, hostDevice.id),
        GrantSubject.Persona(guest.persona),
        GrantScope.Room("table-7"),
        issuedAt = now,
        notAfter = Grant.NO_EXPIRY,
    )
    // The guest's device presents as her persona; the cache, read at the check, says whether it speaks for her.
    val asGuest = GrantPresenter.PersonaKey(guestDevice.id, guest.persona)
    check(trust.verify(pass, asGuest, "table-7", now) == GrantVerdict.Valid)

    // The same device presenting as its key alone is not the persona the pass names.
    check(trust.verify(pass, GrantPresenter.Key(guestDevice.id), "table-7", now) == GrantVerdict.WrongSubject)

    // Revoking the persona voids every pass to it issued before the cutoff, on every device of hers.
    trust.revocations.revoke(GrantSubject.Persona(guest.persona), notBefore = now + 1)
    check(trust.verify(pass, asGuest, "table-7", now) == GrantVerdict.Revoked)
}

/** @suppress — sample only */
internal suspend fun sampleDurableRevocations() {
    // The host app's store: a file, a directory, IndexedDB. In memory here.
    val store: DurableStore = InMemoryDurableStore()
    val lostPhone = DeviceKey.generate().id
    val now = 1_700_000_000_000L

    // Revoke through a list opened on the store: `revoke` returns once the list is written.
    val revocations = RevocationList.open(store)
    revocations.revoke(lostPhone, notBefore = now + 1) // one past the clock, as for any revocation

    // The host restarts. The list it opens holds the revocation, so the lost phone's old pass stays void.
    val afterRestart = RevocationList.open(store)
    check(afterRestart.notBefore(lostPhone) == now + 1)
}

/** @suppress — sample only */
internal suspend fun sampleDeviceKeyStoreRemembers(openAtLaunch: suspend () -> DeviceKeyStore) {
    // At launch the app opens its platform store, e.g. DeviceKeyStore.platform("my-app", dir) on the desktop.
    val today = openAtLaunch()
    val me = today.deviceKey()
    val host = DeviceKey.generate()
    val now = 1_700_000_000_000L
    val pass = Grant.issue(host, me.id, GrantScope.Room("table-7"), issuedAt = now, notAfter = now + 3_600_000)
    today.keepGrant(pass)

    // The app is closed, and opened again tomorrow: the same device, still holding its pass.
    val tomorrow = openAtLaunch()
    check(tomorrow.deviceKey().id == me.id)
    check(tomorrow.grants() == listOf(pass))
}

/** @suppress — sample only */
internal suspend fun sampleForgetDevice(openAtLaunch: suspend () -> DeviceKeyStore) {
    val store = openAtLaunch()
    val before = store.deviceKey()
    val host = DeviceKey.generate()
    val now = 1_700_000_000_000L
    store.keepGrant(Grant.issue(host, before.id, GrantScope.AnyRoomOfIssuer, issuedAt = now, notAfter = now + 3_600_000))

    // The person deletes their account. End every room built on this store first, then forget.
    store.forget()
    store.forget() // safe to run again: a wipe cut short by a kill simply runs it once more

    // From here on this device is a stranger: a new key, and no pass from any host, now and after a restart.
    check(store.deviceKey().id != before.id)
    val nextLaunch = openAtLaunch()
    check(nextLaunch.deviceKey().id != before.id)
    check(nextLaunch.grants().isEmpty())
}

/** @suppress — sample only */
internal suspend fun samplePassesPerPersona(store: DeviceKeyStore, persona: PersonaId, personasKey: DidKey) {
    val host = DeviceKey.generate()
    val now = 1_700_000_000_000L
    val room = GrantScope.Room("table-7")

    // One host lets the device back in, the persona, and the persona's key on this device, which is
    // what a room acting as the persona keeps. One pass per issuer, scope and subject: none replaces another.
    // None of them expires, so keeping one never drops another for having run out.
    val devicesPass = Grant.issue(host, store.deviceKey().id, room, issuedAt = now, notAfter = Grant.NO_EXPIRY)
    val personasPass = Grant.issue(host, GrantAuthority.Key(host.id), GrantSubject.Persona(persona), room, now, Grant.NO_EXPIRY)
    val personaKeysPass = Grant.issue(host, personasKey, room, issuedAt = now, notAfter = Grant.NO_EXPIRY)
    listOf(devicesPass, personasPass, personaKeysPass).forEach { store.keepGrant(it) }
    check(store.grants().size == 3)

    // The persona is retired, which voids its passes. PersonaStore.merge drops them for you when it
    // takes in the retirement, naming the persona's keys but none this device uses for another
    // persona, whose passes stay; this is the call it makes.
    store.forgetGrants(persona, keys = setOf(personasKey))
    check(store.grants() == listOf(devicesPass))
}

/** @suppress — sample only */
internal suspend fun sampleDeviceProof() {
    // The device, about to dial wss://boards.example/board. It fetched a fresh nonce from the server first.
    val device = DeviceKey.generate()
    val nonce = "a nonce the server served".encodeToByteArray()

    // The audience comes from the URL being dialled, wss mapped to https, never from the server's answer.
    val proof = DeviceProof.sign(device, audience = "https://boards.example", resource = "/board", nonce = nonce)
    val sent: ByteArray = proof.wire // base64url, in the query

    // The server reads it back, and checks the origin and path it answers on, and its own nonce.
    val received = checkNotNull(DeviceProof.decode(sent))
    check(received.audience == "https://boards.example" && received.resource == "/board")
    check(received.nonce.contentEquals(nonce))

    // It proves the device holds the key it names, and nothing more: whether the server knows that
    // key is a pass's question.
    check(received.subject == device.id && received.isSignedBySubject())

    // Change one byte of the signature, and it no longer proves the key.
    val edited = sent.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
    check(DeviceProof.decode(edited)?.isSignedBySubject() == false)
}

/** @suppress — sample only */
internal suspend fun sampleProofNonces() {
    // One per server process, made at start-up. Its secret never leaves it, and it keeps its own time.
    val nonces = ProofNonces.create() // 60 s each, at most 65 536 spent ones kept

    // A device asks for a nonce, and the server keeps no record of handing it out.
    val served = nonces.issue()

    // The device dials with a proof over it. The server checks the nonce is its own and fresh…
    val fresh = nonces.check(served)
    check(fresh is NonceCheck.Fresh)
    // …checks the proof's signature (not shown), and only then spends the nonce.
    check(nonces.spend(fresh) == NonceSpend.Spent)

    // The same proof again is a replay, whoever sends it. A minute on, it is Expired instead,
    // and if the wall clock and the server's own time come to disagree by more than the ttl, the
    // server draws a new secret, so it is Unknown: either way the device fetches another.
    val again = nonces.check(served)
    check(again is NonceCheck.Fresh && nonces.spend(again) == NonceSpend.Replayed)
}

/** @suppress — sample only */
internal suspend fun sampleDeviceProofGate() {
    // The server, made once at start-up: its own key store, its rooms' revocations and persona
    // graphs, the origins it answers on, the nonces its nonce route serves, and the room a pass must
    // cover here.
    val server = InMemoryDeviceKeyStore() // a real server keeps its key with DeviceKeyStore.platform
    val personas = PersonaCache.inMemory(bound = 500) // PersonaCache.open on a real server
    val nonces = ProofNonces.create()
    val gate = DeviceProofGate(server, RevocationList.inMemory(), personas, setOf("https://boards.example"), nonces, roomId = "board-1")
    val now = 1_700_000_000_000L // epoch ms, from your clock: read only to check a pass

    // A device the server let in once, holding the pass it was given.
    val device = DeviceKey.generate()
    val pass = Grant.issue(server.deviceKey(), device.id, GrantScope.AnyRoomOfIssuer, issuedAt = now, notAfter = Grant.NO_EXPIRY)

    // It fetches a nonce, signs a proof for the URL it dials, and dials with both in the query.
    val proof = DeviceProof.sign(device, audience = "https://boards.example", resource = "/board", nonce = nonces.issue())
    val verdict = gate.verify(proof.wire, pass, resource = "/board", now = now)
    check(verdict is DeviceProofVerdict.Proven && verdict.key == device.id)
    check(verdict.pass == GrantVerdict.Valid) // only Valid means the server knows the device

    // The same proof again is a replay: a device fetches a fresh nonce for every dial.
    check(gate.verify(proof.wire, pass, resource = "/board", now = now) == DeviceProofVerdict.Replayed)

    // A device with no pass still proves its key, and is a newcomer: the app decides.
    val stranger = DeviceKey.generate()
    val knock = DeviceProof.sign(stranger, audience = "https://boards.example", resource = "/board", nonce = nonces.issue())
    val unknown = gate.verify(knock.wire, pass = null, resource = "/board", now = now)
    check(unknown is DeviceProofVerdict.Proven && unknown.pass == null)
}

/** @suppress — sample only */
internal suspend fun sampleCheckInception(name: String, wire: ByteArray): Boolean {
    // A persona's name, as it arrives from outside: a peer, a QR code, a saved file. Anything else is null.
    val persona = PersonaId.parse(name) ?: return false

    // Its first statement, as bytes from a peer: null on anything malformed.
    val inception = PersonaStatement.decode(wire) as? Inception ?: return false

    // The inception founds the persona its own hash names, and its first key must have signed it.
    // verifiedSigners() is empty when no signature by the proposer checks out.
    return inception.persona == persona && inception.firstKey in inception.verifiedSigners()
}

/** @suppress — sample only */
internal suspend fun sampleIncept() {
    // A new persona: its first key signs its first statement, the inception, and the hash of that
    // statement is the persona's name.
    val first = DeviceKey.generate()
    val sealing = PersonaSealingKey(DeviceKey.generate().id.compressedPoint())
    val inception = Inception.create(first.asStatementSigner(), sealing, recoveryKeys = emptyList())
    val persona: PersonaId = inception.persona
    check(persona.value.startsWith("persona:z"))

    // The inception travels as bytes. Anyone can read it back and check who signed it.
    val received = checkNotNull(PersonaStatement.decode(inception.wire))
    check(received is Inception && received.persona == persona)
    check(received.verifiedSigners() == setOf(first.id))

    // A name read from outside parses back to the same persona; anything else is refused.
    check(PersonaId.parse(persona.value) == persona)
    check(PersonaId.parse("persona:not-a-hash") == null)
}
