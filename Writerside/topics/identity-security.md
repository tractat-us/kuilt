# What identity protects

Before you trust a lock, you want to know what it keeps out, and what it does
not. This page is for whoever has to answer that. It lists each promise
identity makes, each thing it does not promise, and the test that would fail
if either one changed.

Three choices shape the rest. The design names them as things it must never
do:

> - **Any new user-visible step** on join or return.
> - **A bearer secret on disk.** A grant is useless without the device's private key.
> - **kuilt deciding who is trusted.**

So a returning device proves a key rather than showing a token, and your app's
admission policy decides who gets in. kuilt checks; it does not choose.

Every test named below is in `kuilt-identity/src/commonTest` unless another
module or source set is named. `RoomConformanceSuite` and
`DeviceKeyStoreConformanceSuite` are in `:kuilt-conformance`. The full design,
with every ruling, is
[the identity design record](https://github.com/tractat-us/kuilt/blob/main/docs/superpowers/specs/2026-11-12-identity-key-bound-admission-design.md).

## The promise, in the design's own words {id="protected"}

A room admits a joiner only once it has signed a proof of its key. Here is
what that buys, quoted from the design. Two bracketed phrases replace issue
numbers; nothing else is changed.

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
>   nothing against it. TCP and a browser's WebSocket have nothing to bind. The proof
>   layout reserves the field, empty, and the binding is deferred (Decided 33).
> - **The key binds the handshake, not later frames.** On a `Mesh`, a link that later takes a
>   member's peer id [on the mesh] sends frames under that member's `Member.key`. Deployments on
>   `HostedOverlay` should use a binding `LinkAdmission` [until mesh links are bound to keys].

To read the quote: *Decided N* is a numbered ruling in the design record.
*Rule 3* is the seat-table rule from Decided 18, that a new key may take the id
of a member who is partitioned. The two remedies not chosen are option B,
refusing a different key, retryably, while the member's seat is held, and
option C, letting the id's previous key win it back. Option B was declined
because a device whose key store was cleared would then wait out the hold.

The binding `LinkAdmission` for a hub is `LinkAdmission.keyed()`, described in
[Proving a device to a server](identity-server-proof.md#keyed-ids).

### What pins each promise {id="pins"}

- **A bystander cannot take a connected member's seat.**

  `RoomConformanceSuite`: `differentKeyOnLiveIdIsRefused`

- **A forged proof admits nobody.**

  `KeyAdmissionTest`: `forgedProofIsRejectedBadProof` (`:kuilt-session`)

- **A captured proof cannot be replayed.**

  `KeyAdmissionTest`: `proofReplayedUnderAnotherNonceIsDroppedNotRefused`,
  `duplicateProofIsDroppedSilently`

- **A proof made for another host, room or joiner is refused.**

  `KeyAdmissionTest`: `proofForAnotherHostIsRejected`,
  `proofForAnotherRoomIsRejected`, `proofNamingAnotherJoinerIsRejected`

- **A relay that cannot also take the host's id admits nobody.**

  `KeyAdmissionTest`: `relayedChallengeAdmitsNobody`

- **A pass from another host, room or key is ignored, and the device goes to
  the policy.**

  `RoomConformanceSuite`: `aPassTheHostDidNotSignIsIgnored`,
  `grantForAnotherRoomIsIgnored`, `grantForAnotherSubjectIsIgnored`

- **A partitioned member's id can be taken.** This is the gap.

  `RoomConformanceSuite`: `aDifferentKeyOnAPartitionedIdReleasesTheSeat`,
  `aPartitionedIdTakenUnderAnotherKeyRefusesTheMembersReturn`

- **On a keyed hub, another key cannot claim a device's id.**

  `KeyedPeerIdTest`: `keyedPeerIdSampleRuns` (`:kuilt-websocket`)
  · `KeyedHostedOverlayTest`, end to end

### What a member can believe about the others {id="host-word"}

On a star a member sees only its host, and learns from it who else is there. So
what your app shows of the other members is the host's word: their keys, their
personas, and `Member.actingFor`, the person an agent acts for. A host that lies
is believed. Nobody else is, even someone who can write the host's peer id on a
frame, because the host signs what it says and numbers it.

- **Nobody but the host can add a member, drop one, or show one as away.**

  `ForgedHostStatementTest`: `aNoticeNobodyButTheHostSignedIsNotTaken`,
  `aForgedListInAReconnectDropsNobodyAndNamesNobody` (`:kuilt-session`)

- **An old statement, shown again, changes nothing.** A member who left stays
  gone.

  `ForgedHostStatementTest`: `aReplayedEntryBringsBackNobodyWhoLeft`,
  `aReplayedDepartureDoesNotDropAMemberWhoCameBack` (`:kuilt-session`)

- **Nobody can say goodbye for another member.**

  `ForgedGoodbyeTest`: `aGoodbyeAnotherKeySignedDropsNobody` (`:kuilt-session`)

- **Every member sees whom an agent acts for.**

  `RoomDelegationTest`: `everyMembersRosterNamesWhomAnAgentActsFor`
  (`:kuilt-session`)

Three things stay unsigned. Someone who can write the host's peer id can still end
a join or a reconnect with a refusal, as dropping its frames would. They can send an
app message in any member's name. And they can keep a dead host looking alive. The
rules are in
[the host statements record](https://github.com/tractat-us/kuilt/blob/main/docs/architecture/host-statements.md).

### The gap is kept on purpose {id="gap"}

The partitioned-id gap is a deliberate choice, not an oversight. The host
cannot tell a bystander taking the id from the same device after its key store
was cleared while its peer id survived. The design lets that device keep
working with no prompt, so it leaves the gap open.

`RoomConformanceSuite.aPartitionedIdTakenUnderAnotherKeyRefusesTheMembersReturn`
pins the gap as it stands. It goes red if anyone closes it. The test's own
documentation says so, and says to amend the design rather than relax an
assertion. Closing the gap is therefore a design decision, never a quiet
change.

## What kuilt signs, and how each is kept apart {id="statements"}

One device key signs several kinds of statement. Each must be impossible to
pass off as another. They share one byte layout:

```
u16 tag length ‖ ASCII tag ‖ version byte ‖ (u16 field length ‖ field bytes) × fieldCount
```

Every `u16` is big-endian. A statement's wire form is that layout followed by
a 64-byte signature over it. Nothing is re-encoded between signing and
checking, and decoding is strict: any byte string the encoder could not have
produced is refused, so there is no slack an attacker could vary while a
signature stays valid.

| Statement | Tag | Signed by | Fields, in order |
|---|---|---|---|
| Challenge | `kuilt/challenge` v3 | The host | host key, room id, host peer id, joiner peer id, joiner nonce, host nonce, host persona, the room the joiner's Hello asked for, the kuilt versions the joiner said it speaks, the versions the host speaks |
| Admission proof | `kuilt/admit-proof` v1 or v2 | The joiner | room id, host key, host peer id, joiner peer id, device id (empty when absent), host nonce, channel binding (reserved, empty); at v2 then joiner persona, host persona |
| Grant, the pass | `kuilt/grant` v1 or v2 | The host, or a device key of its persona | issuer, subject, scope, issued at, not after, 16-byte grant id, parent; at v2 the parent says which delegation an agent was let in on, and is otherwise empty |
| Welcome | `kuilt/welcome` v3 | The host | room id, joiner key, host key, joiner persona, host persona, both nonces, the joiner's admission, its pass, who else is here, the host's name |
| Roster entry | `kuilt/roster-entry` v2 | The host | room id, host key, the member's peer id, key, persona and identity, its admission, the person it acts for |
| Notice | `kuilt/member-notice` v1 | The host | room id, host key, the member's admission and peer id, the notice's number, what happened |
| Goodbye | `kuilt/goodbye` v1 | The member that leaves | room id, host key, member key, its latest joiner nonce, its admission |
| Device proof | `kuilt/device-proof` v1 | The device | subject key, audience, resource, server nonce, channel binding (reserved, empty) |
| Presence | `kuilt/presence` v1 | The device that is present | scope, author key, counter, lease in milliseconds (0 when it has left), value (empty when it has left) |
| App signature | `app/<context>` v1 | The device, for your app | the message, as given |

The rows for a welcome, a roster entry, a notice and a goodbye sum up their
fields. An *admission* is the host's run id and a number that goes up by one with
each member it seats.

A pass from one key to another is written as `kuilt/grant` v1, with a bare
key as its issuer and its subject, so a build from before personas still reads
it. A pass that names a persona, as its subject or its issuer, is written as
v2. There each of the two fields opens with a byte saying which kind it is: a
key, or a persona named by its inception hash. A pass in a persona's name is
signed by one of that persona's device keys, and names that key beside the
persona. Both versions are read.

Three things keep them apart:

- **The tag.** Decoding checks it exactly, so no statement decodes as
  another. Every kuilt tag starts `kuilt/`, which the layout itself enforces.
- **The third byte.** An app signature opens with the same header shape for
  an `app/` tag. Its third byte is always `a`, and a kuilt statement's is
  always `k`, so no context and no message can make the two meet. A context
  of `kuilt` or `kuilt/…` is refused before anything is signed, and the raw
  `DeviceKey.sign` is gated by `@IdentityInternalApi`.
- **The fields bind the setting.** A challenge and a proof name the room,
  both peer ids and the host's key. A device proof names the origin and path
  it was made for. A proof for one room, host or server is refused by
  another.

The device proof is deliberately a kuilt statement rather than an app
signature, because an app context is one any app's own `signApp` call could
mint. It shares the layout, the key scheme and the pass check with the room's
exchange, and shares neither the statement nor the nonce.

Signatures are never used as identifiers, and every proof is single-use
through its nonce, so ECDSA signature malleability buys an attacker nothing.
A presence statement has no nonce, so a recording of one still verifies later.
It is a hint about who is around, and never admits anyone.

- **Each layout is exactly its documented bytes.**

  `ChallengeTest`, `AdmissionProofTest`, `DeviceProofTest`, `PresenceStatementTest`, `HostWelcomeV3Test`, `HostRosterEntryV2Test`, `MemberGoodbyeTest`: `layoutIsTheDocumentedBytes`
  · `HostMemberNoticeTest`: `everyKindIsTheDocumentedBytes`
  · `GrantTest`: `layoutIsTheDocumentedBytesForAKeyIssuingToAKey`,
  `layoutIsTheDocumentedBytesForAPersonaIssuingToAPersona`
  · `LayoutTest`: `encodesTheDocumentedBytes`

- **No statement decodes as another.**

  `ChallengeTest`, `AdmissionProofTest`: `decodeRejectsTheOtherStatementsTag`
  · `DeviceProofTest`: `noOtherStatementDecodesAsADeviceProofNorItAsThem`
  · `PresenceStatementTest`: `aSignatureFromAnotherStatementDoesNotVerifyHere`

- **The layout refuses a tag outside `kuilt/`.**

  `LayoutTest`: `encodeAndDecodeRefuseATagOutsideKuilts`

- **An app cannot be made to sign a kuilt statement.**

  `AppSignatureTest`: `aPeerCannotObtainASignedKuiltStatementThroughSignApp`
  · `DeviceProofTest`: `aPeerCannotObtainADeviceProofThroughSignApp`

- **A reserved field that is not empty does not decode.**

  `AdmissionProofTest`, `DeviceProofTest`: `nonEmptyChannelBindingDoesNotDecode`
  · `GrantTest`: `parentSlotMustBeEmpty`

- **Malformed input is refused without a throw.**

  `ChallengeTest`, `AdmissionProofTest`, `DeviceProofTest`, `PresenceStatementTest`: `decodeRefusesMalformedFieldsWithoutThrowing`
  · `GrantTest`: `decodeRefusesWhatIsNotAGrant`

## The cryptography {id="primitives"}

**Keys and signatures.** One P-256 key per device, signing with ECDSA over
SHA-256. A signature is the raw 64-byte `r ‖ s`. On Android the Keystore signs
and returns DER, which kuilt converts to that raw form, padding each half to 32
bytes.

**Names.** A key's public name is a `did:key`: the `p256-pub` multicodec
(`0x1200`, as the varint `0x80 0x24`) and the 33-byte compressed point,
base58btc-encoded with a `z` prefix. So every name starts `did:key:zDn`. One
key has exactly one name, so comparing names compares keys.

**Where the math comes from.** The primitives are
[cryptography-kotlin](https://github.com/whyoleg/cryptography-kotlin)'s, which
wraps each platform's own implementation: JCA on the JVM and Android, CryptoKit
on Apple platforms, WebCrypto in the browser. `:kuilt-identity` composes them
and owns no cryptographic math, with one exception.

**The exception: decompressing a point.** The module expands a name's point
before any provider sees it, and hands every provider the 65-byte uncompressed
form, for two reasons:

- Safari's and WebKit's WebCrypto refuse a compressed key with a `DataError`,
  and every browser on iOS is WebKit.
- The JDK's decoder takes a square root without checking it. On the JVM and
  Android, a `did:key` whose `x` has no point on P-256 would decode into a key,
  while CryptoKit and WebCrypto refuse it.

So `DidKey.parse` and `DidKey.verify` check the lead byte and that `x < p`,
find the `y` whose parity the lead byte names, and import `0x04 ‖ x ‖ y`. On
the JVM, Android and the browser, the module takes the root of `x³ − 3x + b`
itself. On Apple it asks CryptoKit for `y`, which is much faster, and uses it
only when `y² ≡ x³ − 3x + b`; otherwise it takes the root itself. Every refusal
is decided in common code, so every platform gets the same bytes and the same
answer.

**Nonces and randomness.** A server's nonce carries a MAC: the first 16 bytes
of HMAC-SHA-256 under a 32-byte secret drawn from the platform's
cryptographically secure random source when the server starts. The secret is
never stored. Grant ids are 16 random bytes from the same source.

- **Names match the published `did:key` P-256 vectors.**

  `DidKeyTest`: `w3cVectorsRoundTrip`, `matchesTheDraftExamples`

- **A name with no point on the curve is refused on every platform.**

  `DidKeyTest`: `offCurvePointIsRejectedByParseAndVerifiesNothing`
  · `P256CurveTest`: `decompressRefusesOffCurveAndOutOfRange`

- **Decompression agrees with the provider, and imports on every target.**

  `P256CurveTest`: `decompressAgreesWithTheProviderOnGeneratedKeys`,
  `decodeOnCurveImportsTheUncompressedFormOnEveryTarget`

- **Every platform expands and refuses exactly the same points.**

  `PointExpansionConformanceTest`: `everyPathAgreesWithTheTableOnThisTarget`

- **A `y` the platform offers is used only when it checks out.**

  `ExpandPointOfferTest`: `aYOffCurveFallsToTheRoot`,
  `theOtherParitysYFallsToTheRoot`, `anOfferAtOrAbovePFallsToTheRoot`,
  `anOfferForAnXWithNoPointIsRefused`

- **Signatures verify against published edge cases on every target.**

  `DeviceKeySignatureTest`: `wycheproofSignaturesVerifyOnEveryTarget`

- **HMAC-SHA-256 matches its reference vectors on every target.**

  `HmacProbeTest`: `hmacSha256MatchesRfc4231OnEveryTarget`

- **Android's DER-to-raw conversion keeps short `r` and `s`.**

  `AndroidKeystoreDeviceKeyStoreTest`: `derToRawIsLeftPaddedAndFixedWidth` (`androidUnitTest`)

## Clocks {id="clocks"}

### Passes read no clock

`Grant.issue` and `GrantTrust.verify` take times as epoch milliseconds you
pass in. Neither reads a clock. The check answers the first thing wrong, in a
fixed order: `UntrustedIssuer`, `BadSignature`, `WrongSubject`, `WrongScope`,
`Revoked`, `NotYetValid`, `Expired`, `DelegationNotShown`. The last is for a pass
given to an agent on its person's delegation, shown without a matching one.

- **A pass dated in the future** is `NotYetValid` when its `issuedAt` is more
  than `GrantTrust.CLOCK_SKEW_ALLOWANCE_MILLIS`, five minutes, past the host's
  clock. That allows for a host whose clock ran ahead and was set back.
- **A pass runs out** at `now >= notAfter`. A `Grant.NO_EXPIRY` pass never
  does.
- **A revocation cutoff** voids every pass with `issuedAt < notBefore`. A pass
  issued in the same millisecond as the cutoff stays good, so revoke at the
  clock plus one. One cutoff per key, and a later one always wins, so a
  replayed or reordered call cannot move it earlier.
- **A post-dated pass gives way.** The pass on the welcome that answers a
  device's own hello replaces a held pass dated more than the allowance after
  it, which the host would refuse. A renewal never does, so a replayed or late
  copy cannot displace the pass held.

- **The order of checks is fixed.**

  `GrantTrustTest`: `checkOrderIsFixed`, `everyDefectAtOnceReportsInTheFixedOrder`

- **The skew allowance ends exactly at five minutes.**

  `GrantTrustTest`: `skewAllowanceEndsExactlyAtTheAllowance`

- **Expiry starts exactly at `notAfter`.**

  `GrantTrustTest`: `expiryStartsExactlyAtNotAfter`

- **Only passes before the cutoff are revoked.**

  `GrantTrustTest`: `revokedOnlyBeforeCutoff` · `RevocationListTest`: `revokeIsMonotone`

- **A fresh pass replaces a post-dated one; a renewal never does.**

  `DeviceKeyStoreConformanceSuite`: `aFreshPassReplacesOneDatedBeyondTheAllowance`,
  `anOlderRenewalNeverDisplacesTheHeldPass`
  · `GrantIssueTest`: `aRenewalNeverDisplacesAPostDatedPassHeld` (`:kuilt-session`)

### A server's nonce has its own clock

A server's `ProofNonces` keeps time on a clock that only runs forward, counted
from when it started. A nonce is good for one minute on that clock, the
default `ttl`. Spending one keeps it in a capped set until its minute ends, so
the same proof twice is refused. Acceptance and retention end at the same
instant, so no wall-clock step, one way or there and back, reopens a spent
nonce.

- **The clock is read through a high-water mark.** A reading lower than the
  highest so far counts as the highest, so even a time source that steps back
  cannot make a swept nonce live again.
- **When the wall clock and that clock disagree by more than the `ttl`,** the
  server draws a new secret and starts an empty spent set. That covers a wall
  clock stepped either way, and a laptop or phone asleep longer than a minute,
  whose forward-only clock stops while it sleeps. Every outstanding nonce is
  then unknown, and the device fetches another. So a nonce is good for one
  `ttl` on the server's own clock and for under three `ttl`s of wall-clock
  time, however long the machine sleeps.
- **No lower bound is needed,** because no nonce is from the server's own
  future. That holds only because the time is the server's own. A nonce store
  shared between processes would have to restore it.
- **The spent set is capped** at 65 536 by default. Expired entries are swept
  when it is full. A set full of live entries answers `Overloaded`, failing
  closed, rather than forget a live one.
- **Two copies of one good proof** meet at one atomic insert, and one wins.

- **A spent nonce cannot be spent again.**

  `ProofNoncesTest`: `spentOnceThenReplayed`

- **Expiry falls at exactly the `ttl`.**

  `ProofNoncesTest`: `expiryFallsAtExactlyTheTtlOnTheTimeSource`

- **No movement of either clock reopens a spent nonce.**

  `ProofNoncesTest`: `aSpentNonceIsNeverReopenedHoweverEitherClockMoves`,
  `aWallClockSetForwardThenBackNeverReopensASpentNonce`,
  `aTimeSourceSetBackNeverReopensASweptNonce`

- **A disagreement longer than the `ttl` draws a new secret; a shorter one
  does not.**

  `ProofNoncesTest`: `aWallStepBackLongerThanTheTtlDrawsANewSecretAndAShorterOneDoesNot`,
  `aSleepTheTimeSourceDidNotCountDrawsANewSecret`,
  `aCheckThatStraddlesANewSecretCannotBeSpent`

- **A full set refuses, then frees space as entries expire.**

  `ProofNoncesTest`: `aFullSetAnswersOverloadedThenFreesSpaceAsItsEntriesExpire`,
  `aSweepFreesOnlyTheEntriesExpiredAtThatMillisecond`

- **Two concurrent spends have one winner.**

  `ProofNoncesConcurrentSpendTest`: `twoConcurrentSpendsOfOneNonceHaveOneWinner` (`jvmTest`)

- **A bad signature leaves the nonce spendable by its holder.**

  `DeviceProofGateTest`: `aBadSignatureIsRefusedAndLeavesTheNonceSpendableByItsHolder`

- **A wrong origin is refused before the nonce is touched.**

  `DeviceProofGateTest`: `aWrongAudienceIsRefusedBeforeTheNonceIsTouched`

- **The gate reads its wall clock only for the pass.**

  `DeviceProofGateTest`: `theGatesNowIsReadOnlyForThePass`

## Losing state {id="state-loss"}

The design names two ways a host can lose state, and they go in opposite
directions: "losing the store forgets every revocation (revoked friends
return); losing the host key is the safe direction (every grant becomes
`UntrustedIssuer`)."

- **The host's revocation store — unsafe.** Every revocation is forgotten,
  and voided passes work again. An empty store looks exactly like a host that
  never revoked anyone.

  `RevocationListPersistenceTest`: `aLostStoreForgetsEveryRevocation`

- **The host's revocation store, damaged — fails loudly.**
  `RevocationList.open` throws `IllegalStateException` naming the store key,
  and leaves the bytes where they are.

  `RevocationListPersistenceTest`: `corruptStoredListFailsLoudly`

- **The host rolls back to a build from before personas — safe.** A list that
  holds keys alone is stored as that build wrote it, so the older build opens
  it. Once a persona is revoked, the older build refuses the list, loudly, as
  above. A list holding a kind of entry this build can't read is refused the
  same way. Skipping that entry could let a revoked device back in.

  `RevocationListPersistenceTest`: `keyOnlyListIsWrittenAsV1`,
  `firstPersonaRevocationSwitchesToV2`, `anUnknownSubjectArmRefusesTheWholeList`

- **The host's key — safe.** Every pass it issued becomes `UntrustedIssuer`,
  and every device goes back through the policy.

  `RevocationListPersistenceTest`: `aLostHostKeyIsTheSafeDirection`
  · `ReturningAdmissionTest`: `newHostAfterLobbyReElectionTreatsGrantAsUntrusted` (`:kuilt-session`)

- **A host restart, key kept — partial.** `AnyRoomOfIssuer` passes keep
  working; a room pass works only under a stable room id.

  `ReturningAdmissionTest`: `anyRoomGrantSurvivesHostRestartRoomGrantNeedsStableRoomId`

- **The host's record of a lost renewal — partial.** Forgotten at a host
  restart, when its pass runs out, or after 256 later departures; the device
  then needs the pass it holds.

  `DepartedMembersTest`: `aRecordIsForgottenWhenItsPassRunsOutOrALaterDeparturePushesItOut` (`:kuilt-session`)

- **A device's key — safe.** The device is a new device. Its old passes name
  the old key and get it nothing.

  `DeviceKeyStoreConformanceSuite`: `aClearedKeyStartsAsANewDevice`

- **A device's key, damaged — safe.** Replaced with a warning: a new device,
  never a crash.

  `DeviceKeyStoreConformanceSuite`: `aCorruptKeyIsReplacedNotFatal`,
  `aKeyThatFailsItsSelfTestIsReplaced`

- **A device's key, unreadable for now — kept.** The store throws and keeps
  the key, so a passing fault does not make a stranger.

  `DeviceKeyStoreConformanceSuite`: `anUnreadableKeyIsRefusedNotReplaced`

- **A device's key, copied to another device — unsafe.** Two devices are one.
  Each store keeps its key off synced keychains and backups where the platform
  allows. The desktop JVM and Mac stores do not, as
  [Keeping the device key](identity-key-stores.md#travel) explains; that trade
  is documented, not prevented.

  `KeychainDeviceKeyStoreTest`: `keychainItemIsThisDeviceOnlyAndUnsynced`
  · `RealKeychainDeviceKeyStoreConformanceTest`: `theStoredItemIsThisDeviceOnlyAndUnsynced` (both `iosTest`)
  · `AndroidKeystoreDeviceKeyStoreTest`: `platformKeepsGrantsUnderTheNoBackupDirectory`

- **A server's nonces, at restart — safe.** Every outstanding nonce is
  unknown; the device fetches another.

  `ProofNoncesTest`: `anotherInstancesNonceIsUnknown`

The rule behind the copied-key case is the design's: "A credential many hold
never resumes; one a single device holds does."

## Floods {id="floods"}

A room's door is open to anyone who can reach it, so the checks are bounded.

- A server hands out nonces with no record, so asking for them costs a flood
  nothing but bandwidth. Spending is capped, and fails closed.
- A host checks at most four pass signatures for any one proof, since anyone
  sent a challenge can answer it.
  `ReturningAdmissionTest.atMostFourPassSignaturesAreCheckedPerProof` pins it.
- A flood of hellos from a bystander overwrites only its own pending
  challenge, and a co-joiner's challenge does not starve the real one.
  `KeyAdmissionTest.bystanderHelloFloodOverwritesOnlyItsOwnPending` and
  `.coJoinersChallengeDoesNotStarveTheRealOne` pin it.

## What is deferred, and what to watch {id="deferred"}

**Channel binding.** The admission proof and the device proof each reserve a
field for a value that ties the proof to one connection, such as a TLS
session. Nothing fills it, and decoding refuses a proof where it is not empty.
A binding would close the active-relay case above, and only that case, on
WebSocket to a TLS-terminating host from a non-browser client, Nearby and
WebRTC. A browser could never fill it. It would not touch the partitioned-id
gap, since the bystander binds its own link honestly. When it lands, it
changes the room's protocol version.

**A hub's attested principal is the link's, not the peer id's.** An
`AdmissionPolicy` sees `request.principal`, the principal the transport
attested for the link that held the joiner's peer id when the room read its
hello. A mux hub never gives a connected peer's id to a link authenticated as
someone else, but it can once that peer's link has ended, and a mesh hub can
sooner. If the key and the principal must agree, check both in your policy. On a
keyed mesh hub, `LinkAdmission.keyed()` closes this for hub links.

**One server process.** A server's nonces are its own process's. A shared
nonce store is not built. Behind a load balancer, route the nonce fetch and
the dial to the same instance.

## Where each promise is run {id="runs"}

- **The PR build, on every pull request.** Every common test on the JVM, the
  Android stores against a fake Keystore, and the browser store in headless
  Chrome.
- **The Apple nightly, daily.** The common tests on the iOS simulator and
  macOS. It also runs three more:
  - **Real Keychain.** `RealKeychainDeviceKeyStoreConformanceTest`, the whole
    key store suite against the iOS simulator's real Keychain, with a step that
    fails if it reported no results.
  - **WebKit.** The browser tests in WebKit, the engine that refuses
    compressed keys.
  - **Real Android Keystore.**
    `AndroidKeystoreDeviceKeyStoreDeviceConformanceTest` and the fault
    tests, against the Keystore of an Android 14 emulator. The job fails if
    the run reported the wrong number of tests, or skipped any.

To run the Android device suite on a device or emulator of your own:

```bash
./gradlew :kuilt-identity:connectedDebugAndroidTest
```

Two tests of the Android device suite need root, so they run on an emulator's
`google_apis` image and are skipped on a retail phone.

## Going deeper {id="deeper"}

- [The identity design record](https://github.com/tractat-us/kuilt/blob/main/docs/superpowers/specs/2026-11-12-identity-key-bound-admission-design.md),
  with every ruling and the designs set aside.
- The [`:kuilt-identity` module reference](https://tractat-us.github.io/kuilt/api/kuilt-identity/index.html),
  and the [`:kuilt-session`](https://tractat-us.github.io/kuilt/api/kuilt-session/index.html)
  and [`:kuilt-websocket`](https://tractat-us.github.io/kuilt/api/kuilt-websocket/index.html)
  references for the room and the Ktor glue.
