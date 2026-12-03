# Module kuilt-identity

**Let a room recognise a device when it comes back.**

A phone drops off the Wi-Fi in the middle of a game and rejoins a minute later. Without a key of
its own, the room would see a stranger. This module gives each device one key of its own, kept on that device, and a short
public name for it. When the device returns it proves it still holds the key, and the room can hand
back its seat without asking anyone to do anything.

This page is the reference. To learn it in order, read the guide's
[Recognising Devices](https://tractat-us.github.io/kuilt/guide/identity.html) section, which has a
how-to for each task. A security reviewer should start at its
[What identity protects](https://tractat-us.github.io/kuilt/guide/identity-security.html) page,
which names the test behind each claim.

## What is here

### The name

`DidKey` is the public name of one device's key, a string another device can store, compare, and
check a signature against. Read one from outside with `DidKey.parse`, which checks that it really
names a key.

### The key, and signing the app's own bytes

`DeviceKey` signs, and its `id` is the `DidKey` that checks those signatures. It has no accessor for
the private half, so a key that a hardware or browser store will not hand out is still a
`DeviceKey`. `DeviceKey.generate()` makes one in memory.

An app signs its own bytes with `signApp(context, message)`, and another device checks them with
`verifyApp(context, message, signature)` on the signer's `DidKey`. The context says what the
signature is for, such as `"chess/move"`, and one made for a move is refused as a resignation. The
key signs `app/<context>` in front of the message, a header no statement of kuilt's own can start
with, so an app that signs whatever a peer sends it can never be talked into signing a proof that
lets the peer in as this device. A `kuilt` or `kuilt/…` context is refused for the same reason. The
raw `sign` underneath is `@IdentityInternalApi`: kuilt's own statements use it, an app does not. A
key implemented outside kuilt, such as a Secure Enclave key, still implements `sign`, and marks its
override `@IdentityInternalApi` too. That keeps the gate on a caller holding the concrete type; an
`@OptIn` on the override would compile, and would let such a caller sign raw bytes unmarked.

### Where the key lives

A device is recognised only if it comes back with the same key, so the key has to outlive the app.
`DeviceKeyStore` is where it lives: the first `deviceKey()` call makes it and every call after
returns it, and beside it the store keeps the device's grants, the newest from each host for each
scope (one room, or any room it hosts), since one host can run many rooms. One exception: the pass a
room's host hands the device on the `Welcome` answering its own Hello replaces a held pass dated
more than five minutes after it, which the host would refuse as dated in the future. A renewal never
does, so a replayed or late copy cannot displace the pass held. The key is the secret, and how well
a store keeps it is what tells one store from another. `InMemoryDeviceKeyStore` keeps both in memory
and forgets them with the process, so a device using it is a new device every time the app starts.
That suits tests, and an app that has chosen not to be recognised.

On the desktop, `DeviceKeyStore.platform("my-app", directory)` keeps the key in a file under that
directory, so the app is the same device after a restart. Only this user can read the file. If the
file is damaged — cut short, edited, or holding two halves of different keys — the store moves it
aside, makes a new key and logs a warning: the app keeps working, as a new device, and never crashes
over it. A file it cannot read at all is different: that throws, because becoming a new device over
a passing fault would be worse. Give it a folder that stays on this computer, one that backups,
migration and roaming profiles do not copy to another: a copied key makes two computers one device.

On an iPhone or iPad, `DeviceKeyStore.platform("my-app")` keeps the key in the Keychain, set so it
never leaves this device: iCloud Keychain does not sync it and a backup does not restore it to
another phone.

On a Mac the same call keeps the key in a file in the app's Application Support folder instead,
which only this user can read. The trade is stated plainly: Time Machine and Migration Assistant
copy that folder to the next Mac, and the two Macs are then one device until one of them calls
`forget()` on its store.

On Android 8.0 and later, `DeviceKeyStore.platform("my-app", context)` keeps the key in the Android
Keystore, which signs with it and never hands it to the app, and the grants in the app's no-backup
folder, so neither moves to another phone with a backup. A key that no longer signs for its name, or
that the Keystore blames, is replaced with a warning. A failure the Keystore says will pass, such as
a busy chip or a locked phone, throws and keeps the key. Any other failure, a system error included
and every failure on a phone older than Android 13, throws and keeps the key until the Keystore has
been failing for an hour, and then the key is replaced.

In a browser, `DeviceKeyStore.platform("my-app")` makes a WebCrypto key the page can sign with but
never read out, and keeps it in the IndexedDB database `kuilt-identity-my-app` with the grants.
Every tab of the site is the same device; clearing the site's data makes the next visit a new one. A
damaged record is replaced with a warning, and a database that cannot answer right now throws and
keeps the key.

Every store, including one you write yourself, proves it keeps its promises by passing
`DeviceKeyStoreConformanceSuite` from `:kuilt-conformance`.

### The pass

A `Grant` is a host's signed promise that one device may come back: to one room, or to any room that
host runs, until a time the host picks, or for good. The device keeps it and shows it when it
returns, and `isSignedByIssuer` checks the host really signed it. It is not a secret, because it
names the device's key and is useless without it.

A pass can also name a person's persona rather than one device, a `GrantSubject.Persona`, so any of
that persona's devices can come back on it. A host acting as its persona issues one in the persona's
name, a `GrantAuthority.Persona`, signed by its own device key.

### The check, and revoking a pass

When a device shows a grant, `GrantTrust` decides whether it is good in this room now: issued and
signed by this host's own key, naming the device that proved it holds that key, for this room, not
revoked, not dated more than five minutes ahead of the host's clock, not run out. The answer is a
`GrantVerdict`, `Valid` or the first thing wrong.

A host that hosts as its persona checks as a `GrantHost.Persona`, with its own `PersonaCache`. It
trusts a pass any of its devices issued in the persona's name, but only while that device still
speaks for the persona in the cache: a sibling revoked since, or a retired persona, and the pass is
refused. A pass to a persona lets in a device presenting as a `GrantPresenter.PersonaKey` of that
persona, while the host's cache holds its key valid. The cache is read at every check, never a graph
the device brings, so a revocation that arrives after the device said hello still counts. A host
that hosts as its key checks as a `GrantHost.Key`, and a device presenting as itself is a
`GrantPresenter.Key`, which is how every pass was checked before personas.

A host that no longer wants a device back on an old pass revokes it in its `RevocationList`: every grant issued to that key before the cutoff stops
working, and a fresh one issued after works again. Revoking voids passes; it is not a ban. A revoked
device that knocks again is a newcomer, and the host decides it like any other, so an app that wants
a device kept out keeps its own blocked set, which it can undo. Revoking does not remove a device
that is in the room now.

A host keeps its revocations across a restart with `RevocationList.open(store)`, over a
`DurableStore` from `:kuilt-store` that the app supplies. Each `revoke` writes the whole list and
returns once the write is committed. `RevocationList.inMemory()` keeps nothing, so every restart
forgets every revocation.

A pass can name a persona instead of a key, and `revoke(GrantSubject.Persona(id), notBefore)` records
a cutoff for it, which `GrantTrust` reads for a pass to that persona. A key and a persona each have
their own cutoff. On a pass to a persona `GrantTrust` reads both, the persona's and the presenting
device key's, so revoking one of a guest's devices keeps that device out without voiding the pass
for the guest's others. A stored list that holds keys alone is written in the layout builds from before
personas read, so a host that never revokes a persona can roll back to one. The first persona it
revokes moves the list to a later layout, which such a build refuses to open rather than open empty.

The design names two ways to lose state, and they go in opposite directions: "losing the store
forgets every revocation (revoked friends return); losing the host key is the safe direction (every
grant becomes `UntrustedIssuer`)." A store that comes back empty looks exactly like a host that
never revoked anyone, so `open` cannot tell and opens an empty list. A store that comes back damaged
is different: `open` throws an `IllegalStateException` naming the store key, rather than quietly
starting from nothing, and leaves the bytes where they are.

### In a room

A room puts these together for you. In `:kuilt-session`, a host gives each device it lets in a pass,
renews it while the device stays connected, and lets a device whose seat is gone back in on a good
pass without asking the app. A device away up to the pass's term after its last contact always gets
back in: on the pass it holds or, when the link lost its last renewal, on the one the host signed,
which the host remembers until it restarts or 256 later departures push it out. A device whose pass
ran out, or was issued before its host revoked the device, is decided by the app's admission policy
like any newcomer.

### Proving the key to a server

A `DeviceProof` lets a device show a server it holds its key before any room has started, on a
request that carries nothing but a URL, such as a browser's WebSocket upgrade. The device fetches a
fresh nonce from the server and signs its own key, the origin and path it is dialling, and that
nonce; `isSignedBySubject` checks the signature under the key the proof names. The device takes the
origin from the URL it dials, never from the server, so a proof a hostile server relays to another
is made out to the wrong place. It is a kuilt statement, not an app signature, so it is never
mistaken for a room's own proof or a grant, nor they for it.

**The server's nonces.** `ProofNonces` hands them out and spends each once. A nonce carries its own
time and a MAC under a secret only this server process holds, so handing one out keeps no record and
a flood of requests for them costs nothing. Spending one keeps it in a capped set until it runs out,
a minute after it was issued, so the same proof presented twice is refused the second time. That
minute is timed on a clock that only runs forward, so setting the wall clock back or forward cannot
let a spent nonce in again. If the wall clock and that clock come to disagree by more than the
minute, as after a clock change or a long sleep, the server draws a new secret, and every nonce
outstanding is unknown: the device fetches another.

**The server's gate.** `DeviceProofGate` puts the two together in the one order that is safe: the
proof must read as one, be made out to an origin and path this server answers on, carry a fresh
nonce of its own and a good signature, and only then is the nonce spent, so nobody can burn a nonce
they saw in flight by sending garbage over it. The answer is a `DeviceProofVerdict`: the first thing
wrong, or `Proven`, the key the device holds. Proven is not known. Beside the key it carries the
verdict on the pass the device showed, and only a `Valid` pass means the server knows the device; a
revoked, expired or missing pass still proves the key, and the app treats that device as a newcomer.
The gate takes the server's own key store, so the key that issues passes and the key that trusts
them cannot differ.

**Proving a persona.** A device dialling as one of its personas signs a version 2 proof, which
names the persona beside the rest, so nobody on the way can move the proof into another persona.
The name alone proves nothing, since anyone can make a persona that lists a stranger's key. So
the gate judges it in a second step. At the upgrade, `verify` proves the key and records the
persona as `Proven.claimed`. When the device's first frame arrives, `judgePersona` answers
`PersonaVerdict.Proven` only when the server's `PersonaCache` graph of the persona, with the
statements in that frame merged in, holds the key valid now. Otherwise it answers `Unproven`, a
refusal, as for a revoked key, and a frame over 256 KiB is `TooLarge`. The gate reads the cache and
never writes it; caching a persona once the app admits it is the app's call.

### A persona: one face, on many devices

A persona is a face a person shows to rooms, such as "Sam at the chess club", that can stay the same
across their phone, tablet and laptop. It is named by a `PersonaId`, a string like `persona:z…`, and
described by signed statements, `PersonaStatement`s, which say which keys speak for it.

The first statement is the `Inception`. Its first key signs it, and the hash of its signed bytes is
the persona's name, so nobody can pick a name another persona already has. It also lists, blinded as
`Commitment`s, the keys that may recover the persona later (a passkey's commitment covers the site it
belongs to, its rpId, through `CommittedKey`), and carries 16 random bytes so that two personas from
one key differ. `PersonaId.parse` reads a name from
outside; `PersonaStatement.decode` reads a statement's bytes back, and `verifiedSigners` checks its
signatures.

Further down: a statement is its layout followed by a list of signatures, the proposer's first. A
statement with no good signature by its proposer is dropped whole, and a bad co-signature is dropped
alone. The proposer is judged by key, so a garbage copy of its signature beside a good one changes
nothing.
Its `StatementHash` covers the layout only, because ECDSA signatures are malleable and a hash over
them would give one statement many names. Each statement carries `CausalFields` instead of a time: a
device-signed statement has its signer's `Dot` (a `:kuilt-crdt` dot whose replica is the signing key,
`DidKey.replica`), the hash of the signer's previous statement, and a context naming, by hash, what it
had seen. A recovery-signed statement keeps no counter, so it carries the recovery key that signs it
and the context. Either way the layout names the proposer, so every copy of one statement has the same
proposer, and two recovery keys signing the same body make two statements. Signing goes through a
`StatementSigner`; `DeviceKey.asStatementSigner()` makes one that signs persona statements and
nothing else.

## What this protects against, and what it does not

The room exchange these keys are for is `:kuilt-session`'s admission: a host admits a joiner only
once it has signed a proof of its key (#3211). Its promise is the design's, quoted here in its own
words:

> - **Protected:** a bystander in the room — who knows every peer id, the room id and every key —
>   cannot resume as or return as another member. A bystander presenting a **connected** member's id
>   under its own key is refused `KeyConflict`, and that member keeps its seat. A captured proof
>   cannot be replayed.
> - **Not protected (Decided 32):** on a fabric with self-chosen peer ids, a bystander presenting a
>   **partitioned** member's id under its own key releases that seat and is admitted under the id
>   (Decided 18). When the member's link heals, its return meets a connected seat under another key
>   and is refused `KeyConflict`. Every member knows who is partitioned, so this needs no guessing.
>   An app must name a device by `Member.key`, never by its peer id: bystanders see
>   `Left(id, PartitionExpired)` then `Joined(id)` under a different key. A channel binding would
>   not close it, since the bystander binds its own link honestly. Only a change to rule 3, or peer
>   ids a peer cannot choose, would close it (Decided 33, options B and C, not chosen).
> - **Not protected:** an active relay sitting on the victim's own link over an unauthenticated
>   fabric. Peer ids are self-chosen on WebSocket and star fabrics, so such a relay can forward a
>   challenge and its answer. A channel binding would close this row, and only this row, on a fabric
>   whose joiner can read one: WebSocket to a TLS-terminating host from a non-browser client, Nearby,
>   and WebRTC. On `kuilt-nw` a relay that is a member holds the room key, so the PSK session binds
>   nothing against it. Multipeer, TCP and a browser's WebSocket have nothing to bind. The proof
>   layout reserves the field, empty, and the binding is deferred (Decided 33).
> - **The key binds the handshake, not later frames.** On a `Mesh`, a link that later takes a
>   member's peer id (#2387) sends frames under that member's `Member.key`. Deployments on
>   `HostedOverlay` should use a binding `LinkAdmission` until #2387 lands.

The partitioned-id gap is kept on purpose: the host cannot tell a bystander taking the id from a
device whose key store was cleared and whose peer id survived, and Decided 18 lets that device keep
working with no prompt. `:kuilt-conformance` pins it as a row,
`RoomConformanceSuite.aPartitionedIdTakenUnderAnotherKeyRefusesTheMembersReturn`, which goes red
if anyone closes the gap, so closing it is a design decision rather than a quiet change.

Every store answers to one more line of the design: "A credential many hold never resumes; one a
single device holds does." A key copied to a second device, by a synced keychain or a restored
backup, is a credential two hold, so a store keeps its key on the device that made it.

## Underneath

One P-256 key per device, signing with ECDSA over SHA-256. Its name is a `did:key`, which carries
the public key as a 33-byte compressed point. The signing primitives come from
[cryptography-kotlin](https://github.com/whyoleg/cryptography-kotlin), which wraps each platform's
own implementation: JCA on JVM and Android, CryptoKit on Apple, WebCrypto in the browser. SHA-256,
which names persona statements and blinds commitments, is KotlinCrypto's instead: pure Kotlin and
synchronous on every target, where WebCrypto's digest is a promise, so a statement hashes inside a
plain function and a persona test stays on virtual time. This module composes them and owns no
cryptographic math beyond decompressing a point, described below. It does not depend on
`:kuilt-seal`, so a consumer of one inherits nothing of the other. It depends on `:kuilt-store`,
where revocations and grants are kept, and on `:kuilt-crdt`, as `api`, for the `ReplicaId` and `Dot`
a persona statement's causal fields name.

The module expands the point before any provider sees it and hands every provider the 65-byte
uncompressed form, because Safari refuses compressed import. Safari's and WebKit's WebCrypto throw a `DataError` on a
33-byte `importKey("raw")`, while Chromium and Firefox accept it and the uncompressed form imports
in all four; every browser on iOS is WebKit. Doing it in common code fixes a second problem too: the
JDK decoder takes a square root without checking it, so on JVM and Android a `did:key` whose `x` has
no point on P-256 would decode into a key, while CryptoKit and WebCrypto refuse it. So
`DidKey.parse` and `DidKey.verify` check the lead byte and `x < p`, find the `y` whose parity the lead
byte names, and import `0x04 ‖ x ‖ y`. On the JVM, Android and wasmJs the module takes the root of
`x³ − 3x + b` itself. On Apple it asks CryptoKit for `y`, which is native and far faster, and uses it
only when `y² ≡ x³ − 3x + b` holds; otherwise it takes the root itself. Every refusal is decided in
common code, so every platform gets the same bytes and the same answer. Exporting a key in
compressed form stays the library's.

The desktop store writes its key as a JWK carrying `x`, `y` and `d`, created with POSIX mode `0600`
through a forced temporary file and an atomic rename. It reads the key back with a self-test: sign
with `d`, then verify under the name `x` and `y` give, through the same on-curve check every other
device applies. A pair whose halves belong to different keys fails it and is replaced like a truncated
file. A provider that fails while signing or verifying throws instead and keeps the file:
`DidKey.verify` would answer `false` for that fault, so the self-test does not use it. PKCS#8 is not
the format because the JDK provider writes it without the public half, and reading it back then
needs a public half only BouncyCastle can derive; BouncyCastle is not an option,
since two registered JCA providers stop this module's provider from starting. The grants sit beside
the key in a `FileChannelDurableStore`, as one strict record that is dropped whole if it cannot be
read.
