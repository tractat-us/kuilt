# Personas — one person, many faces, every device

> **Status: the first phase is built.** A device can mint a persona, join and host rooms as it,
> add and remove its devices, retire it, and protect it with a passkey in the browser. Pairing by
> QR code, agent personas, more recovery methods and a private store are planned, and this page
> says so wherever one comes up.
>
> This page is the **walk**: read it top to bottom. Every rule, and the reasoning behind it, is in
> the [personas design](superpowers/specs/2026-12-01-personas-design.md). The calls, with
> compiled examples, are in the [session cookbook](agent-cookbook/session.md#device-identity--return).

## The one idea

Maya plays cards under three names. *Maya* is her everyday self. *Wild Card* is the name she uses
to try silly conventions. *M. Ortiz* is the name her club knows. She plays from her phone on the
train and her laptop at home, and whichever name she picks, both devices just know it. Nobody at
the table can tell that the three names are one person unless she says so.

Then her phone is stolen. She opens her laptop, removes the phone, and all three names are still
hers.

Each of those names is a **persona**: a face that a room sees. A person holds as many as they
like. Every device they own can be any of them, and the devices themselves stay out of sight.

![Three layers. On top, what rooms see: three personas, Maya, Wild Card and M. Ortiz, with no line between them. In the middle, the person's two devices, a phone and a laptop. At the bottom, the keys: each device makes one key for each persona, six in all, and a room sees only the key for the persona it was joined as. The device's own key sits apart and is never shown to a room that a persona joins.](images/personas/layers.svg)

Before personas, kuilt knew only devices: one key per phone, the same in every room. Maya would
have noticed two problems at once. Her phone and her laptop looked like two strangers. And her
three names all came from one phone, so any two rooms that compared notes could link them.

## Most of it was already here

A persona needs four things, and kuilt already had all four. Personas are what you get when you
point them at a person instead of a device.

| A persona needs… | …and kuilt already had |
|---|---|
| a secret that never leaves the device, and a public name for it | the device key: a `DeviceKey`, named by a `DidKey` |
| a way to say "I had seen this when I said that" | `:kuilt-crdt`'s causal bookkeeping: a `ReplicaId` per writer, a `Dot` per write |
| a set of facts that agrees everywhere, in whatever order it arrives | a grow-only set, the shape of `GSet` |
| a pass back into a room, and a host that checks it | a `Grant`, judged by `GrantTrust` |

Each row is reused, not copied. A persona's key on a device *is* a device key (`PersonaDeviceKey`
extends `DeviceKey`), so it signs the same way and lives in the same stores. Every signing key *is*
a replica: its `DidKey` names its `ReplicaId`, and each statement it signs takes its next `Dot`.
And a pass to a persona *is* a `Grant` whose subject is the persona (`GrantSubject.Persona`), so
Maya's laptop gets back in on the pass her phone was given.

## A persona is a handful of signed sentences

Here is the whole of it. A persona is a short list of signed sentences about keys that devices
already make.

- **Starting one** is a sentence signed by the first device's key: *this is a new persona, and I am
  its first device.* That is the `Inception`. The persona's name is the hash of that sentence, a
  `PersonaId` written `persona:z…`. No server hands it out, and nobody else can make a persona with that name.
- **Adding a device** is a sentence from a device already in: *this key is ours too.* That is an
  `Endorsement`.
- **Removing one** is *this key is no longer ours*, a `Revocation`.
- **Ending the persona** is a `Retirement`. No key speaks for it again, and every pass it holds or
  gave out is void.

That is the entire vocabulary. The person's devices keep every sentence. A room is shown only the
few that prove the joining key belongs, plus a little news. Whether a key speaks for the persona
is a pure function of the set of sentences, never of the order they arrived in and never of a
clock. So the set can travel any way at all: phone to laptop, through a room, out of order, twice.

Two small pieces of bookkeeping keep it honest.

**Numbers, for who had seen what.** Each sentence a key signs takes that key's next number, its
dot. It also lists the newest sentence it had seen from every other key, its context. A sentence's
authority is judged against what its signer had seen when it signed, not against what happened to
arrive first.

**Chains, for what was said.** Each sentence carries the hash of its signer's previous one, so each
key's sentences form a chain. And each entry in a context names the sentence it saw by hash, not
just by number, so it points at one exact history that nothing later can swap out.

![The persona graph as three lanes, one per key. The phone's lane starts with the inception at dot 1, whose hash is the persona's name, then endorses the laptop at dot 2. The laptop's lane starts at dot 1 with a revocation of the phone, its context pointing back at the phone's dot 2. A recovery key's lane holds one statement with no dot, only a context. Solid arrows chain each key's statements by hash; dashed arrows are contexts. A side panel shows a key that signed two statements at one dot: both are kept, and the person is told.](images/personas/graph-dots-chains.svg)

The roles map onto types one for one. The store a device keeps is a `PersonaStore`. The sentences
it holds for one persona are that persona's `PersonaGraph`. Here a phone mints a persona with a
recovery method, adds a laptop, and the laptop then replaces the phone:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaWritesSamples.kt#samplePersonaWrites -->
```kotlin
// A persona starts with this device's key and a recovery method: one written-down key.
val personas = PersonaStore.open(durable, keys)
val phone = personas.mint(secureRandom, recovery = listOf(RecoveryKeySource { RecordedRecovery.P256(recoveryKey) }))

// The phone adds a laptop. The store signs through the key, which keeps it as its head first,
// reads this device's recovery index so it never endorses a passkey's key, and keeps the result.
val laptop = keys.newPersonaKey()
when (val write = personas.endorse(phone.id, by = phone.key, key = laptop.id, sealingKey = laptop.sealingKey, rank = DeviceRank.Trusted)) {
    is PersonaWrite.Written -> check(personas.graph(phone.id)?.isValid(laptop.id) == true)
    is PersonaWrite.Refused -> error(write.reason)
}

// The laptop replaces the phone. Revoking the first key keeps the laptop's own chain, always,
// and the store keeps the revocation before it returns, as it keeps an endorsement. The answer
// names the hosts this device holds passes from: rejoin each as the persona to tell it.
val revoked = personas.revoke(phone.id, by = laptop, key = phone.key.id)
check(revoked is RevocationOutcome.Revoked && revoked.hostsToTell.isEmpty()) // no host has let this persona in yet
val after = checkNotNull(personas.graph(phone.id))
check(!after.isValid(phone.key.id) && after.isValid(laptop.id))
```

Joining a room as a persona is one choice, made by the app each time it makes a room. A room is
entered as exactly one face and keeps it for as long as it lasts. The choice is `ActAs`, and it
has no default, because who a device appears as is the app's decision:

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

`ActAs` has a third answer, `ActAs.Ephemeral`, for a whiteboard set up for one afternoon. Its
persona is minted in memory, written nowhere, and gone when the tab closes. The host admits it like
any other persona.

The room hands the result back as plain vocabulary. Each `Member` carries the persona it joined as,
so the people in a room are one group per persona, however many of their devices came:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/ActAsSamples.kt#samplePeopleInRoom -->
```kotlin
public fun samplePeopleInRoom(room: Room): Collection<List<Member>> =
    room.roster.value.groupBy { member -> member.persona ?: member.key }.values
```

Grouping by key would split Maya in two the day her laptop replaced her phone. Grouping by persona
does not. A server that is not a room makes the same check before it trusts a connection, through
`DeviceProofGate`.

So what does an app write? A mint, and one choice per room. There is no account server, no sign-up
and no prompt.

## The one place it leaks: no clock

No sentence in a persona's history has a timestamp, and no server puts them in order. That is what
lets them travel any way at all, and it keeps two personas from being linked by a shared moment. It
has one price.

First, not every device can do everything. Each persona key has a rank, a `DeviceRank`. A
**trusted** device may add and remove devices. An **ordinary** one can only act in rooms. So a
stolen ordinary phone can do nothing to the persona.

A stolen *trusted* device is different. Say Maya's tablet was trusted, and it is stolen. On Monday
she revokes it from her laptop. On Thursday the thief signs *the laptop is no longer ours*. The laptop is her only other trusted
device, and the thief's sentence lists only what the tablet had seen before it was stolen. With no
clock, nothing in the graph can tell Thursday from Monday. The two revocations look like two devices that disagreed at
the same moment. Each removes the other, and both stand.

So the persona is left with no valid device. The thief has **destroyed** it, but cannot **keep**
it, since the tablet is revoked too. That is the boundary. Without a recovery method, a stolen
trusted device can destroy a persona but never keep it.

![Two timelines of the same theft. Without a witness, as built today: Maya's laptop revokes the stolen tablet on Monday, and on Thursday the thief signs a revocation of the laptop that claims to have seen only what came before the theft. With no clock the two look simultaneous, both stand, and no device is left: destroyed, not kept. A recovery method made with the persona can still answer. With a witness, which is planned: each statement gets a numbered receipt, the thief's arrives long after the laptop's, past the grace window, and counts against nobody, so the laptop stays valid.](images/personas/revocation-race.svg)

Two things move the boundary.

- **A recovery method made with the persona** outranks every device, and nothing can revoke it. So
  whatever a thief signs, the owner can still answer: the recovery method revokes the thief's key
  and endorses a fresh device. A persona that has one can be retired only by it, so a thief cannot
  retire it either. Today a recovery method is a key kept somewhere else or, in the browser, a
  passkey (`BrowserPasskeys`).
- **A witness**, a server whose signed receipts put a persona's sentences in order, would let a late
  forgery be seen as late, so that it counts against nobody. Witnesses are planned. This version
  refuses a persona that lists one.

One more thing looks like an attack and usually is not: one key signing two different sentences
under the same number. Two browser tabs open on one key do that, and so does restoring a backup.
kuilt keeps both sentences as evidence and reports them, so the app can tell the person, the same
signal as a device they never added. It removes nothing, because removing would turn an honest
accident into a lost key:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaGraphSamples.kt#samplePersonaGraph -->
```kotlin
// News for the person: a device none of theirs added, or a key that signed two things at once.
val news = merge.endorsementsNotBy(myDevices).map { "a new device was added: ${it.key.value}" } +
    merge.newForks.map { "something odd happened on ${it.key.value}" }
```

More limits, said plainly:

- **A room that has not heard is behind.** It still admits a revoked device until it hears of the
  revocation or the device's pass runs out. Each time one of the person's devices joins a room, it
  shows the host the news it carries, so revocations travel with the person. `revoke` names the
  hosts the revoking device holds passes from, for the app to rejoin and tell. A host only the
  revoked device visited is not among them, and the pass lifetime is the only bound there, so
  short passes bound the gap.
- **Two personas can't be linked at kuilt's layer. One persona's rooms can.** A persona hides
  nothing about an IP address, a network's advertised name, Bluetooth identifiers or timing. Between
  two personas, the id a device uses on the connection is no giveaway: each persona works out its
  own for each room from its key, so two personas on one phone show a host two strangers, on every
  fabric. One persona kept across rooms is the opposite case, and on purpose. Every room it joins
  names the same three things to all its members: the persona, its key on that device, and its
  device id, `localDeviceId`. That is how a game greets a returning friend, and a different peer
  id in each room hides none of it. A table that must not be linked to any other needs a fresh
  throwaway persona of its own, `ActAs.Ephemeral`. An app that hands rooms an id of its own links
  every persona it hands that id to. Who can link what, and from which value, is settled in the
  [anonymous-play decision record](architecture/personas.md).
- **A keyed hub sees one key per persona.** Some hubs admit a link only under the key it proved.
  An app that says its hub is one of those (`KtorHubLinkLoom(keyedHub = true)`) has each room put
  its per-room id after the persona's key on this device, `<key>/kp-…`. On a mesh hub every spoke
  sees every other spoke's id, so anyone on that hub can see that two rooms there are one persona,
  even someone in neither room. The default is off. Then a stranger on the hub sees unrelated ids,
  but anyone sitting in two of the rooms still sees one persona on both rosters.
- **A hub can be told to see one id per persona.** An app that names its hub on the hub link
  (`KtorClientLoom(derivedIds = DerivedIdScope.PerHub(url))`, or the same on `KtorHubLinkLoom`) has
  every room it joins there as one persona present one id, the persona's for that hub, so one
  socket carries them all. That id is one more thing tying the persona's rooms on that hub
  together, for anyone in two of them, on top of the roster's persona, key and device id. Another
  hub gets another id, another persona another id, and a throwaway persona stays per room.
- **Recovery methods are fixed when the persona is minted.** Adding or replacing one later takes a
  sentence this version does not have yet, the amendment, which is planned alongside witnesses.
  Until then a lost passkey cannot be replaced, and the persona carries on without recovery.

## Where it goes next

Everything above is built, except what it marks as planned. Past it, the plan keeps going:

- **Pairing by QR code.** Point a new phone at a code on the laptop and everything is there, with no
  server; or log in to a server that relays a hand-off it cannot open. Today the app carries a new
  key's name from one device to the other itself.
- **Agent personas.** *Maya's agent* is a separate persona that she vouches for once. It shows as
  hers but separate, and it can do only what she allowed.
- **More recovery methods.** A recovery code to write down, which protects every persona without
  linking them; passkeys and hardware keys on phones and desktops; witnesses; and amendments, to
  change any of them later.
- **An identity card and a private store.** A persona could show a public card it signed, such as a
  name or a convention card, and keep data that only the person's own devices can read. Every
  device's key for a persona already comes with a sealing key for that day (`PersonaSealingKey`).

Those are dessert. The main course is a mint, and one choice per room.
