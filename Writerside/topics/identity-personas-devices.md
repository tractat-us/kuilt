# The same name on every device

Maya buys a laptop. She wants her three names on it too, and she wants a game
she starts on the train to carry on at home under the same name. Nobody should
have to log in anywhere.

Her phone vouches for the laptop. The laptop makes a key of its own for the
persona, the phone signs a short statement saying *this key is ours too*, and
the laptop keeps it. No secret moves between them: the
laptop's key never leaves the laptop, and the phone's never leaves the phone.

## Adding a device {id="add"}

Here is the whole exchange. The laptop makes its key, the phone endorses it,
and the laptop takes the persona's statements and starts speaking for it with
`adopt`:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaDeviceSamples.kt#sampleAddADevice -->
```kotlin
// The phone holds the persona already.
val me = phone.mint(secureRandom)

// The laptop makes a key for it, and shows the phone the key and its sealing key: a QR code, say.
val laptop = PersonaStore.open(laptopDurable, laptopKeys, KeyScheme.P256)
val laptopKey = laptopKeys.newPersonaKey()

// The phone endorses that key, and sends the laptop every statement the persona has.
check(phone.endorse(me.id, by = me.key, key = laptopKey.id, sealingKey = laptopKey.sealingKey, rank = DeviceRank.Trusted) is PersonaWrite.Written)
val sent: List<ByteArray> = checkNotNull(phone.graph(me.id)).statements.map { it.wire }

// The laptop rebuilds the graph from the bytes, starting at the inception, and holds its key for
// the persona. adopt answers null while the endorsement has not arrived.
val received = sent.mapNotNull { PersonaStatement.decode(it) }
val start = checkNotNull(PersonaGraph.of(received.filterIsInstance<Inception>().single(), KeyScheme.P256))
val held = checkNotNull(laptop.adopt(laptopKey, start.merge(received, KeyScheme.P256).graph))

// One persona on two devices, each with a device id of its own to send as it.
check(held.id == me.id && held.localDeviceId != me.localDeviceId)
return held
```

The statements are plain bytes, signed by the device that wrote them. Any
channel that carries bytes will do. Nothing in them is secret: a statement
lets in nobody who does not hold the key it names.

Each device holds its own key for each persona. Maya's phone and laptop share
her three names but no key, so losing one device never hands over the other's.

## Trusted and ordinary devices {id="ranks"}

Not every device should be able to change who Maya is. Each device key comes
with a rank, a `DeviceRank`:

- **Trusted** devices may add and remove the persona's other devices. The phone
  Maya carries everywhere is a natural one. A persona's first device is always
  trusted.
- **Ordinary** devices act in rooms as the persona and change nothing about
  it. A tablet shared at her club is a natural one.

Maya picks the rank when she adds a device. A thief who takes an ordinary
device can play as Maya until she revokes it, and can do nothing else to the
persona. [Removing a lost device](identity-personas-revocation.md) says what a
stolen *trusted* device can do.

## What is coming: pairing {id="pairing"}

Today your app carries the new key's name from one device to the other
itself, and the statements back, over whatever channel it has. The sample
above names a QR code because that is where this is going.

Pairing is planned as a later step. Point the new phone at a code on the
laptop and everything is there, with no server. Or log in to a server, which
relays a hand-off it cannot open, and confirm with a code. Either way pairing
endorses a key; it never copies one.

## Getting a persona back {id="recovery"}

If every device a persona has is lost, the persona would be lost with them. A
**recovery method** guards against that. It is a key kept apart from the
devices, and it outranks all of them: it can remove a thief's device and
endorse a fresh one, and nothing can revoke it.

Today a persona gets its recovery methods when it is minted, and keeps them.
Two kinds exist. One is a key the person keeps somewhere else, such as one
derived from words they wrote down. The other is a passkey in the browser,
which [A name for one afternoon](identity-personas-throwaway.md#passkey)
walks through. Each method reaches the mint as a `RecoveryKeySource`, and the
store records it with the persona:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaWritesSamples.kt#samplePersonaWrites -->
```kotlin
// A persona starts with this device's key and a recovery method: one written-down key.
val personas = PersonaStore.open(durable, keys, KeyScheme.P256)
val phone = personas.mint(secureRandom, recovery = listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryKey) }))
```

A settings screen can list what protects a persona with
`PersonaStore.recoveryMethods`.

More is planned:

- **a recovery code** to write down, which can protect every persona a person
  holds without linking them;
- **passkeys and hardware keys** on phones and desktops, not only in the
  browser;
- **adding or replacing a recovery method later.** Until then, a persona
  minted with none carries on without one, and a lost passkey cannot be
  swapped for a new one.

## Under the hood {id="under"}

A persona is a short list of signed statements about keys. The first, the
`Inception`, is signed by the persona's first device, and its hash is the
persona's name, a `PersonaId` written `persona:z…`. Adding a device is an
`Endorsement`, and removing one is a `Revocation`. A device keeps the
statements it has for a persona in a `PersonaGraph`. Whether a key speaks for
the persona is the graph's answer, and two devices holding the same
statements always give the same answer, whatever order they arrived in.

The rules behind that answer, and why they need no clock, are in
[Personas, the long version](https://github.com/tractat-us/kuilt/blob/main/docs/personas.md).
