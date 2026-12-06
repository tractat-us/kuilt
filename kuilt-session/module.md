# Module kuilt-session

**Keep a group of people together in one room, even when their connections drop.**

Four friends open the same game. One of them walks into a lift, and her phone loses the network for
a minute. When it comes back she is still in the game, in the same seat, and nobody had to press
anything. Later she closes the app by mistake and opens it again: she is back again. This module is
the room that makes that happen.

A `Room` knows who is in it, whether each of them can still be reached, and how a new arrival is
let in. One device hosts the room; the others join it. `SeamRoomFactory` builds a room over any of
kuilt's fabrics, from a `DeviceKeyStore` that holds this device's key, a provider of the app's own
id for the device, which every join sends, and the answer to who this device is in the room: itself,
or one of the person's personas (see Personas below). A device that only hosts, such as a server,
builds a `SeamHostRoomFactory`, which needs no device id and cannot join.

## A device that comes back

Every device proves its key when it says hello, and the host keeps a seat for each key. So a device
coming back is recognised by the key it proves, never by a name or a token it was handed:

- **Back while the host still holds its seat** (a minute, by default): it gets the same seat back,
  whether its link healed by itself or the app was closed and opened again. The app makes no call
  for a healed link, and only its ordinary `join` after a restart.
- **Back after the seat was let go, but inside its pass:** the host gave it a pass when it was let
  in, and renewed the pass while it stayed connected. A device away up to the pass's term after its
  last contact always gets back in on it, and up to one and a half times the term, depending on when
  it dropped (an hour by default: 60 to 90 minutes). A renewal the link lost changes nothing: the
  host lets the device back in on the last pass it signed it, until the host restarts or 256 later
  departures push that out. On that pass it is let back in as a new
  membership without the host's `AdmissionPolicy` being asked, and everyone in the room hears a
  `MembershipEvent.Joined` carrying a `ReturningMark`, so they know it is the same device.
- **Back after the pass ran out, or after its host revoked it:** the policy decides it like any
  newcomer.

A host revokes a lost device in the `RevocationList` its `HostAdmission` holds. Every pass issued to
the device before that moment stops working, so when the device next says hello the policy decides
it like a newcomer, unless it holds a pass issued after the revocation, which a later admission gave
it: that pass still works, and lets the device back without asking the policy. A seat the room still
holds for the device is let go only when that hello asks for the seat under its own peer id: at once
on a later pass, and otherwise only if the policy lets the device in; if the policy says no, the
seat stays held until its hold runs out. An app reopened after a kill normally says hello under a
new peer id, and then the old seat is never let go or taken over: it ends when its hold does,
whatever the policy says. Revoking removes nobody who is in the room now, though their pass stops
being renewed, and it is not a ban: to keep a device out, the policy refuses it.

`RoomConformanceSuite` in `:kuilt-conformance` checks each of these returns against a real room,
counting the calls the app made and the times the policy was asked.

## Personas

Sam joins her chess club's games as "Sam at the chess club", from whichever of her devices is to
hand, and her family's games as herself. A persona, from `:kuilt-identity`, is that face: one name a
person shows to rooms, the same on every device that holds it. A room is entered as exactly one
face, and stays that face for as long as it lasts.

So every room entry point asks, through a required `actAs: () -> ActAs`. There is no default: a
device with no personas passes `{ ActAs.Device }`, and a room never picks for the app.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#sampleActAs -->
```kotlin
val factory = SeamRoomFactory(
    loom = loom,
    scope = scope,
    clock = clock,
    deviceKeyStore = keyStore,
    // Required: a room never picks for the app. A device with no personas passes { ActAs.Device }.
    actAs = { playingAs()?.let { ActAs.Persona(it, personas) } ?: ActAs.Device },
    deviceId = deviceId,
)
return factory.join(tag, memberName = "Ada")
```

The factory reads the answer once at each `host`, `join`, `adopt` and `electLobby`, and the room
keeps it through every reconnect. Switching persona changes the next room, never one already
running, so nobody's seat is readmitted mid-game as someone else.

Everyone in the room sees who is who. `Member.persona` names the persona a member was admitted as,
so three of Sam's devices in one room are one person:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#samplePeopleInRoom -->
```kotlin
room.roster.value.groupBy { member -> member.persona ?: member.key }.values
```

A room for which nothing should be saved, such as a one-off whiteboard or a guest who wants no
history, acts as an `EphemeralPersona`, minted in memory for that room alone:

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

**Further down: what the host checks.** A room acting as a persona signs its admission with the
persona's key on this device, not the device's own, and shows the host, beside the signature, the
persona's statements that make that key one of the persona's now. The host admits it only when they
do, and reads its own `HostAdmission.personas` cache too, so a revocation or retirement it heard
earlier still counts. Otherwise the joiner is refused `RejectCode.PersonaUnproven`, or
`RejectCode.UnsupportedAlgorithm` for a statement signed in a way the host cannot check, or
`RejectCode.ProofTooLarge` past 256 KiB. The room sends the persona's own device id,
`StoredPersona.localDeviceId`, and never calls the factory's `deviceId` provider, so a host sees a
different device id under each persona. The peer id every `Hello` carries does not link them
either: a room acting as a persona presents one derived from the persona's key and the room it
dials (`SeamRoomFactory.derivedPeerId`), so each persona has its own in each room. Every fabric
presents it except Multipeer, which shows its own id whatever the room asks for (#4187). Over a
loom whose ids are keyed (`TransportCapability.keyedPeerIds`), a `KtorHubLinkLoom` the app built
with `keyedHub = true`, the derived id is the label of a `KeyedPeerId` under the persona's key, so
a keyed hub admits it with no id passed to `join`. That costs some of the unlinkability: on a mesh
hub every spoke sees every other spoke's id, so the persona's rooms on that hub share a visible
key. The room
it dials is its session name, peer key and room key, never a hub's address, so two hubs that name a
room alike give one persona the same id at both. A WebSocket host acting as a persona must tell its
clients that id, `KtorRoomHost.advertisedPeerId`, since a client signs the id it was told into its
proof. A peer id the
caller passes to `join` is sent as given, and reused under two personas it ties them together. A
host acting as `ActAs.Persona` proves it in the `Welcome` it signs, and the passes it hands out are
in the persona's name, so any of the persona's devices can host the next game and still let the
same guests back in.

## Underneath

The admission exchange is a signed challenge and proof. The host signs a challenge naming the room,
the joiner signs a proof under the key its hello named, and the host seats the joiner only on a
proof that checks. A pass is a `Grant` from `:kuilt-identity`, signed by the host's own key, or,
for a host acting as a persona, by any device that speaks for that persona when the pass is checked.
A host trusts no other issuer's. The host checks a presented pass's fields before its signature, and
checks at most a few signatures for any one proof, since anyone sent a challenge can answer it.
