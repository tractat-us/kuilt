# One person, many names

Maya plays cards under three names. *Maya* is her everyday self. *Wild Card*
tries silly ideas. *M. Ortiz* is the name her club knows. She plays on her
phone on the train and her laptop at home. Both devices know all three
names, and nobody at the table can tell they are one person.

Theo puts up a whiteboard for an afternoon and sends out a link. Guests open
it and they are in. Nothing about them is saved, and when the board goes, so
do they. Theo's own name on the board is locked with Touch ID, so a stolen
laptop cannot take the board from him. Later, his agent will work on the
board beside him as *Theo's agent*: his, but not him. That part is still to
come.

Each of those names is a **persona**: a face that a room sees. A person can
hold as many as they like. Every device they own can wear any of them, and the
devices stay out of sight. There is no account, no sign-up and no server that
hands names out.

![Three layers. On top, what rooms see: three personas, Maya, Wild Card and M. Ortiz, with no line between them. In the middle, the person's two devices, a phone and a laptop. At the bottom, the keys: each device makes one key for each persona, six in all, and a room sees only the key for the persona it was joined as. The device's own key sits apart and is never shown to a room that a persona joins.](personas-layers.svg)

## What your app writes {id="code"}

Two things: a persona, made once, and a choice each time it makes a room.

Making one is called minting. The first time Maya's app runs, it mints a
persona on her phone. There is nothing to fill in and nobody to ask:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaStoreSamples.kt#samplePersonaStore -->
```kotlin
// One store per device: which persona each key is for, and each persona's graph.
val personas = PersonaStore.open(durable, keys)

// An identity with no sign-up: a new persona, its first key made on this device.
val me = personas.mint(secureRandom)
```

`PersonaStore` is where a device keeps its personas: one store per device,
opened at launch over a `DurableStore` and the device's `DeviceKeyStore`. Each
persona it holds is a `StoredPersona`, named by a `PersonaId`.

Then, for each room, the app says who to be. The room factory asks through
`actAs`, and there is no default, because which face a device shows is the
app's choice:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#sampleActAs -->
```kotlin
val factory = SeamRoomFactory(
    loom = loom,
    scope = scope,
    clock = clock,
    deviceKeyStore = keyStore,
    // Required: a room never picks for the app. A device with no personas passes { ActAs.Device }.
    // The provider may suspend: playingAs can read the app's setting from an async store.
    actAs = { playingAs()?.let { ActAs.Persona(it, personas) } ?: ActAs.Device },
    deviceId = deviceId,
)
return factory.join(tag, memberName = "Ada")
```

A room is one face for as long as it lasts. The factory reads `actAs` at each
join and host, so switching names changes the next room, never one already
running.

## Who is in the room {id="who"}

Every member of a room sees the persona each other member joined as,
`Member.persona`. So when Maya brings her phone and her laptop to one game,
the app can show one Maya, not two:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#samplePeopleInRoom -->
```kotlin
public fun samplePeopleInRoom(room: Room): Collection<List<Member>> =
    room.roster.value.groupBy { member -> member.persona ?: member.key }.values
```

Group by persona, not by key. Each of Maya's devices has its own key for each
of her names, and a key can be replaced, as when her laptop takes over from a
lost phone. The persona stays the same through all of it.

A member who joined as its device has no persona, so it falls back to its key,
as every member did before personas.

When a persona hosts, the passes it hands out are in the persona's name. Any
of Maya's devices can host the next game as *M. Ortiz* and still let the same
guests back in.

## Nobody can join the dots {id="unlinkable"}

Maya's three names come from one phone, so it matters what that phone shows a
room. Under each name it shows something different:

- **its own key for that persona**, never the device's key, and never a key
  another persona uses;
- **a device id kept for that persona**, `StoredPersona.localDeviceId`, which
  the room sends in place of the app's own;
- **a peer id worked out from that persona's key and that room**, the same on
  every visit and different everywhere else. The one exception is a link to a
  server the app declares per hub: there a kept persona shows one id in all its
  rooms on that server, which already sees them all.

So two rooms comparing notes see two strangers. A host that admits Maya as
*Wild Card* learns nothing that names *M. Ortiz*.

A conformance test, `twoPersonasOnOneDeviceSendNothingInCommon`, holds kuilt
to that. One device joins one room as one persona and a second room as
another. An unrelated device, which also acts as a persona of its own, joins
both rooms. Each of them sends the same app message, and the test records
every byte each one puts on the wire. Any stretch of bytes the two personas
share that the unrelated device did not also send is a thread a stranger could
pull, and it fails the test.

A second test, `twoPersonasOnOneDeviceSendNothingInCommonAcrossReconnect`,
then drops each device's connection and lets it come back. Coming back is when
a persona shows its host the passes it holds, and the device keeps every
persona's passes in one store. The test checks that the bytes stay apart on the
way back in too.

## Where to go next {id="next"}

- [The same name on every device](identity-personas-devices.md): adding a
  laptop, trusted and ordinary devices, and what is coming for pairing and
  recovery.
- [Removing a lost device](identity-personas-revocation.md): what revoking a
  stolen phone does, how the news travels, and what it cannot stop.
- [A name for one afternoon](identity-personas-throwaway.md): guests who leave
  nothing behind, a board that lives as long as its persona, and locking it
  with a passkey.
- [Personas, the long version](https://github.com/tractat-us/kuilt/blob/main/docs/personas.md):
  the walk from one idea down to the signed statements a persona is made of,
  with the one place it leaks and what is planned next.

## The honest limits {id="limits"}

- **Only what kuilt sends is kept apart.** A persona hides nothing about an IP
  address, a network's advertised name, Bluetooth ids or timing. Those need a
  different transport.
- **Your app can link what kuilt keeps apart.** An id of the app's own, sent
  under two personas in its own messages, tokens or logs, ties them together.
  Use `localDeviceId` where the app needs a device id. A peer id the app
  passes to `join` is sent as given, so the same one under two personas links
  them too.
- **One name kept for many rooms is one name in all of them.** Every room
  *Wild Card* joins sees the same persona, the same key and the same device
  id, so two of those rooms can tell they met one player. That is how a game
  greets a returning friend, and a new peer id in each room does not hide it.
  A table that must not be linked to any other takes a
  [name for one afternoon](identity-personas-throwaway.md) of its own. Who
  can link what is decided in the
  [anonymous-play record](https://github.com/tractat-us/kuilt/blob/main/docs/architecture/personas.md).
- **A device's own name is still there.** A device with no persona joins as
  itself, with one key in every room, exactly as before. That is
  `ActAs.Device`.
