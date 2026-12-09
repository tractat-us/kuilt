# A name for one afternoon

Theo puts a whiteboard up for a planning session and sends out a link. People
open it and they are in, with no name to pick and nothing to install. When the
afternoon is over, nothing about them is left anywhere. Theo's board is
different: it is his, and he wants it to stay his until he deletes it.

So there are two kinds of short-lived persona here. Guests get one that lives
in memory and dies with the tab. Theo gets one that lives exactly as long as
his board, locked with a passkey.

## Guests who leave nothing behind {id="guests"}

A guest's persona is an `EphemeralPersona`. It is minted in memory, written
nowhere, and gone when the tab or the app closes. Two of them are strangers to
each other, so mint a fresh one for each room that should not be linked:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/EphemeralPersonaSamples.kt#sampleEphemeralPersona -->
```kotlin
// A throwaway identity for one room: a key in memory and nothing saved anywhere.
val guest = EphemeralPersona.mint(secureRandom)

// Each mint is a stranger to every other, so mint one per room that should not be linked.
val nextRoom = EphemeralPersona.mint(secureRandom)
check(guest.id != nextRoom.id)
return guest
```

The room acts as it through `ActAs.Ephemeral`:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#sampleEphemeralRoom -->
```kotlin
val factory = SeamRoomFactory(
    loom = loom,
    scope = scope,
    clock = clock,
    deviceKeyStore = keyStore,
    // Signs with the guest's in-memory key. The deviceId provider is never called.
    actAs = { ActAs.Ephemeral(guest) },
    deviceId = deviceId,
)
return factory.join(tag, memberName = "Guest")
```

The host admits it like any other persona, and sees no device id. The guest
keeps no pass the host hands it, since it has nowhere to keep one. A page
reload is a new stranger, and so is a second tab.

Two rooms with a fresh guest each share nothing the other players can see.
kuilt's tests check this on every build. They seat one device in two rooms,
then two devices, and compare every byte the other players received. Your
app's own messages are yours to check: `TwoWorldComparison` and `RecordingLoom`,
in `kuilt-conformance`, run the same comparison over them.

A throwaway persona can only speak. Nothing can add a device to it, pair it,
or recover it. A host running a one-off room can keep nothing either: build
its admission with `RevocationList.inMemory()` and `PersonaCache.inMemory(…)`,
and the room leaves nothing behind on the host either.

### A board on the local network {id="lan"}

The quickest way to share a whiteboard is to serve it from a laptop on the
office Wi-Fi, at an address like `http://192.168.1.20:8080`. Browsers treat a
page like that as insecure and keep their cryptography from it. Every key
kuilt makes in a browser comes from that cryptography, so on such a page
`EphemeralPersona.mint` throws `IllegalStateException`, and no persona of any
kind can be minted there.

Serve the board over `https` and guests can join. A native app on the same
network is not affected, since it does not depend on the browser. A page at
`http://localhost` counts as secure, which is handy for trying a board on one
computer.

## A board that lives as long as its owner's persona {id="scoped"}

Theo's board needs an owner that guests cannot impersonate, and that a thief
with his laptop cannot take over. So Theo holds a persona minted for this one
board, and the app retires it when the board is deleted. Nothing about it is
special in kuilt: it is an ordinary persona whose life the app ties to the
board.

What makes it safe is a recovery method made with it. A persona minted with
one can be ended only by that method, so a stolen laptop cannot delete Theo's
board, and cannot keep it either.

## Locking it with a passkey {id="passkey"}

In a browser, the recovery method can be a passkey: "protect this board with
Touch ID". The browser asks the person once, when the persona is minted.

First ask whether a passkey can work where the board is served. A passkey
belongs to a site, named by its domain, called its rpId. kuilt counts a
passkey's signature only when it came from the page `https://<rpId>`. So
`BrowserPasskeys.availability` answers with a `PasskeyAvailability`, and every
answer but one says what to change:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PasskeySamples.kt#samplePasskeyOffer -->
```kotlin
internal fun samplePasskeyOffer(availability: PasskeyAvailability): String? = when (availability) {
    // Offer "protect this board with a passkey" here, and only here.
    PasskeyAvailability.Available -> null
    // Every other answer is about where the board is served, so asking again changes nothing.
    PasskeyAvailability.RpIdIsAnIpAddress -> "Serve the board under a domain name to protect it with a passkey."
    PasskeyAvailability.RpIdIsLocalhost -> "A board on this computer alone cannot hold a passkey."
    is PasskeyAvailability.PageOriginIsNotTheRpId -> "Open the board at its own address, not ${availability.pageOrigin}."
    PasskeyAvailability.InsecureContext -> "Open the board over https to protect it with a passkey."
    PasskeyAvailability.Unsupported -> "This browser has no passkeys."
}
```

A board served on a LAN address can never hold one. A passkey's site must be
a domain name, never an IP address, and that is the browser's rule, not
kuilt's. A board on `localhost` cannot hold one either. Only a board served
over `https` under its own domain can.

When the answer is `Available`, pass `BrowserPasskeys.recoveryKeySource` to
the mint. The browser makes the passkey, and the store records it with the
persona:

<!-- verbatim from kuilt-identity/src/wasmJsTest/kotlin/us/tractat/kuilt/identity/BrowserPasskeysSamples.kt#sampleProtectABoardWithAPasskey -->
```kotlin
// The rpId is the board's own domain, kept for persona signing alone: never for ordinary logins.
val rpId = "board.example"
// Offer a passkey only where its signatures will count: not on an IP or localhost, and only from https://board.example.
if (BrowserPasskeys.availability(rpId) != PasskeyAvailability.Available) return null

// The mint makes the passkey (the browser asks the person), commits to it under its rpId, and
// records the rpId and the credential id with the persona, so nothing is left to record by hand.
val board = personas.mint(secureRandom, listOf(BrowserPasskeys.recoveryKeySource(rpId, userName = "Ada's board")))

// Later, deleting the board: the passkey, rebuilt from the record, retires the persona.
val passkey = BrowserPasskey(personas.recoveryMethods(board.id).filterIsInstance<RecordedRecovery.Passkey>().single())
return personas.retireAsRecovery(board.id, by = passkey)
```

`BrowserPasskeys` runs in the browser only, and a real passkey needs a
person's touch, so this sample is compiled with the browser tests rather than
run.

**Keep the rpId for persona signing alone.** Never use it for ordinary logins
too. A login and a persona statement are the same touch, over a challenge the
page picks. A site that also logs people in under that rpId could ask for a
"login" and collect a signature on a statement it wrote, and nothing that
checks the signature can tell the two apart. Give persona passkeys a domain of
their own.

## Deleting the board {id="retire"}

Deleting the board retires its persona. That works on the device alone, with
no host to reach, and only the recovery method can do it:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaStoreSamples.kt#sampleRetirePersona -->
```kotlin
// A board's owner holds a persona protected by a recovery method from the start.
val board = personas.mint(secureRandom, listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryKey.key) }))

// Deleting the board retires its persona: on this device alone, with no host reachable. Only the
// recovery method can, so a stolen device cannot.
check(personas.retire(board.id, by = board.key) is RetirementOutcome.Refused)
val retired = personas.retireAsRecovery(board.id, by = recoveryKey) as RetirementOutcome.Retired

// What next: show the tombstone to each host that let the persona in (joining as it carries it),
// and offer to remove the recovery methods nothing else needs.
check(retired.recoveryMethodsToOffer == listOf(recoveryKey.key))

// Forgetting a retired persona keeps its tombstone, to show a host that has not heard.
personas.forget(board.id)
check(personas.tombstone(board.id)?.isRetired == true)
return retired
```

The answer, a `RetirementOutcome`, says what to do next. Show the retirement
to each host that let the persona in, since a host that has not heard still
honours its passes. Then offer to remove the recovery methods nothing else
needs: once the board is gone, Theo may want his passkey gone too.

## Forgetting {id="forget"}

Forgetting is quieter than retiring, and local. `forget` erases one persona's
keys, passes and device id from this device and tells no one.
`forgetPersonas` erases every persona and keeps the device. `forgetAll`
erases the device's own key too, for an app's "delete my account". Pass it
the personas to keep, such as a guest's profile, and they stay with their
keys and passes.
