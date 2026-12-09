# Removing a lost device

Maya's phone is stolen on the train. At home she opens her laptop and removes
the phone from her persona. From then on, the phone cannot join a game as
Maya in any room that has heard. Her three names are still hers.

This page says what removing a device does, how the news reaches the rooms
that need it, and the places it cannot reach.

## Revoking the phone {id="revoke"}

Removing a device is called revoking it. A trusted device, here the laptop,
signs a statement saying *this key is no longer ours*, and keeps it with the
persona:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaWritesSamples.kt#samplePersonaWrites -->
```kotlin
// The laptop replaces the phone. Revoking the first key keeps the laptop's own chain, always,
// and the store keeps the revocation before it returns, as it keeps an endorsement. The answer
// names the hosts this device holds passes from: rejoin each as the persona to tell it.
val revoked = personas.revoke(phone.id, by = laptop, key = phone.key.id)
check(revoked is RevocationOutcome.Revoked && revoked.hostsToTell.isEmpty()) // no host has let this persona in yet
val after = checkNotNull(personas.graph(phone.id))
check(!after.isValid(phone.key.id) && after.isValid(laptop.id))
```

A recovery method can revoke too, with `revokeAsRecovery`, which is how a
persona that has lost its last trusted device gets rid of a thief. An
ordinary device cannot revoke anything.

## How the news travels {id="news"}

No server announces a revocation. The person's own devices carry it. Each
time one of Maya's devices joins a room, it shows the host the persona's news,
its revocations among them. The host keeps what it hears in a `PersonaCache`
and checks it at every admission after that, so a revoked phone that knocks
later is turned away.

The laptop knows which hosts to tell. Each pass it holds for Maya's persona
came from a host that let her in, and `revoke` lists those hosts in
`hostsToTell`. The app rejoins each one as Maya, and the news goes with her.
A host only the phone ever visited is missing from the list, since its pass
lives on the phone. That host lets the phone in until the phone's pass runs
out.

A device of hers that hears news from elsewhere can tell her about it. A
device none of hers added, or a key that signed two different things at once,
is worth a word:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/PersonaGraphSamples.kt#samplePersonaGraph -->
```kotlin
// News for the person: a device none of theirs added, or a key that signed two things at once.
val news = merge.endorsementsNotBy(myDevices).map { "a new device was added: ${it.key.value}" } +
    merge.newForks.map { "something odd happened on ${it.key.value}" }
```

A key that signed two things at once is usually an accident: two browser tabs
on one key, or a restored backup. kuilt keeps both statements and reports
them. It removes nothing, because removing would turn an honest accident into
a lost key.

## What it protects {id="protected"}

- **A stolen ordinary device can do nothing to the persona.** Once revoked, it
  cannot act as it in any room that has heard.
- **A thief can never keep a persona.** Once the owner revokes a stolen
  device, it never counts again, whatever it signed first. At worst the two
  cancel out, as the next section shows.
- **A recovery method made with the persona can always answer.** However a
  thief's statements arrive, the recovery method can revoke every key the thief
  holds and endorse a fresh device. A persona that has one can be retired only
  by it, so a thief cannot end the persona either.

## What it does not protect {id="not-protected"}

- **A room that has not heard is behind.** It still admits the revoked device
  until it hears of the revocation or the device's pass runs out. An offline
  room hears nothing, and neither does a host only the revoked device visited.
  The pass lifetime is the longest a revoked device stays welcome there, so
  short passes keep that window small.
- **A stolen trusted device can destroy a persona that has no recovery
  method.** Say Maya revokes a stolen trusted tablet on Monday. On Thursday
  the thief signs a revocation of her laptop, claiming to have seen nothing
  since the theft. No statement carries a time, so nothing can tell Thursday
  from Monday. The two revocations look like a tie, and both stand. The persona is left with no device: destroyed, but not kept,
  since the thief's device is revoked too.
- **A recovery method added later would protect less.** One made with the
  persona protects fully. Adding one later is not possible yet; when it is, it
  will protect only against devices stolen after it was added.
- **Nothing below kuilt.** A revoked device's IP address and network are
  outside what kuilt sees.

![Two timelines of the same theft. Without a witness, as built today: Maya's laptop revokes the stolen tablet on Monday, and on Thursday the thief signs a revocation of the laptop that claims to have seen only what came before the theft. With no clock the two look simultaneous, both stand, and no device is left: destroyed, not kept. A recovery method made with the persona can still answer. With a witness, which is planned: each statement gets a numbered receipt, the thief's arrives long after the laptop's, past the grace window, and counts against nobody, so the laptop stays valid.](personas-revocation-race.svg)

A **witness** would move that line. It is a server whose signed receipts put
a persona's statements in order, so a late forgery is seen as late and counts
against nobody. Witnesses are planned, and a persona that lists one is refused
today.

## Revoking, retiring and forgetting {id="three"}

Three ways to be done with something, and they are easy to mix up:

- **Revoking** removes one device from a persona. The persona carries on.
- **Retiring** ends the persona for everyone: once a host hears it, no key of
  the persona gets in again, and every pass it holds or gave out is void.
  [A name for one afternoon](identity-personas-throwaway.md#retire) shows it
  for a board that is being deleted.
- **Forgetting** erases a persona from this device alone, and tells no one.

The full reasoning, with every rule behind these promises, is in the
[personas design](https://github.com/tractat-us/kuilt/blob/main/docs/superpowers/specs/2026-12-01-personas-design.md#what-this-protects-against-and-what-it-does-not).
